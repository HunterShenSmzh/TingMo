package cn.tingmo.app

import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

internal val SILENT_CLIP = "filtered-silent-v1".digest()

data class Take(
    val cues: List<Cue>,
    val request: SpeechRequest,
    val stream: Boolean,
    val hashes: List<String>,
    val weights: List<Int>,
)

object Takes {
    private const val MAX_TEXT = 170
    private const val MAX_SENTENCES = 3

    private fun clipPrefix(key: String, weights: List<Int>) =
        "wav1|" + key + "|" + weights.joinToString(",") + "|"

    internal fun clipKeys(key: String, weights: List<Int>): List<String> {
        val prefix = clipPrefix(key, weights)
        return weights.indices.map { (prefix + it).digest() }
    }

    // A preview, pause, size limit or translation batch can split a visual phrase.
    // Only accept a complete old recording, including every position and weight.
    internal fun truncatedHubTakes(group: List<Cue>, voices: Map<String, String>, cfg: Options) = buildList<List<Cue>> {
        val requests = group.map { HubSpeech.render(it, voices.getValue(it.role), cfg) }
        val weights = requests.map { HubSpeech.weight(it).coerceAtLeast(1) }
        val sizes = requests.map { HubSpeech.text(it).length }
        var start = 0
        while (start < group.lastIndex) {
            val key = requests[start].cacheKey
            var length = sizes[start]
            for (end in start + 1..group.lastIndex) {
                length += sizes[end]
                if (length > MAX_TEXT) break
                val prefix = clipPrefix(key, weights.subList(start, end + 1))
                if ((prefix + 0).digest() != group[start].clip) continue
                val part = group.subList(start, end + 1)
                if (part.indices.any { (prefix + it).digest() != part[it].clip }) continue
                val joined = plan(part, voices, cfg).singleOrNull() ?: continue
                if (joined.request.cacheKey == key) continue
                add(part)
                start = end
                break
            }
            start++
        }
    }

    fun plan(cues: List<Cue>, voices: Map<String, String>, cfg: Options): List<Take> {
        val takes = mutableListOf<Take>()
        val provider = cfg.provider
        val pcm = provider.pcm
        val requests = cues.map { provider.render(it.withoutSoundTracks(), voices.getValue(it.role), cfg) }
        var i = 0
        while (i < cues.size) {
            val first = cues[i]
            val base = requests[i]
            fun compatible(at: Int): Boolean {
                if (at == i) return true
                val c = cues[at]
                return cfg.merge &&
                    pcm != null &&
                    base.pauses.isEmpty() &&
                    c.id == first.id + at - i &&
                    c.role == first.role &&
                    c.lang == first.lang &&
                    c.mood == first.mood &&
                    requests[at].pauses.isEmpty() &&
                    pcm.canMerge(base, requests[at])
            }

            // Pack whole phrases before counting short sentences. Never spend the remaining
            // space of a previous take on just the prefix of a phrase that fits in a fresh one.
            val sentences = mutableListOf<String>()
            var n = i
            while (n < cues.size && sentences.size < MAX_SENTENCES && compatible(n)) {
                val phrase = StringBuilder(pcm?.text(requests[n]).orEmpty())
                var end = n + 1
                while (
                    end < cues.size && compatible(end) && Pacing.continues(cues[end - 1], cues[end])
                ) {
                    val next = checkNotNull(pcm).text(requests[end])
                    if (phrase.length + next.length > MAX_TEXT) break
                    phrase.append(next)
                    end++
                }
                if (n > i && sentences.sumOf { it.length + 12 } + phrase.length > MAX_TEXT) break
                sentences += phrase.toString()
                n = end
            }
            val group = cues.subList(i, n)
            val singlePcm = pcm?.alwaysPcm == true || (cfg.streaming && !cfg.usesFish)
            if (pcm == null || !singlePcm && group.size == 1)
                takes += Take(group, base, false, listOf(base.cacheKey), emptyList())
            else {
                val req = pcm.streaming(base, sentences)
                // Keep the user's original clip IDs, including for continuous narration.
                val weights =
                    requests.subList(i, n).map { request ->
                        pcm.weight(request).coerceAtLeast(1)
                    }
                val hashes = clipKeys(req.cacheKey, weights)
                takes += Take(group, req, true, hashes, weights)
            }
            i = n
        }
        return takes
    }
}

internal fun Library.cachedClip(id: Int, hash: String): Library.Saved? {
    val (ms, size) = cached(hash) ?: return cachedPart(id, hash)
    return if (ms > 0 && size > 0 && recording(hash).size == size) Library.Saved(id, hash, ms, size)
    else null
}

class AudioQueue(
    private val db: Library,
    private val api: Cloud,
    private val metadata: (File) -> Long,
    private val gate: RequestGate,
) {
    private fun write(id: Int, hash: String, data: ByteArray, pcm: Pcm? = null): Library.Saved {
        val parent = db.file(hash).parentFile!!
        val target = File(parent, hash + if (pcm == null) ".mp3" else ".wav")
        val tmp = File.createTempFile("clip-", ".part", parent)
        try {
            tmp.outputStream().use {
                it.write(data)
                it.fd.sync()
            }
            val ms = pcm?.ms ?: metadata(tmp)
            require(ms > 0) { "第 $id 句音频无法解码，请重试" }
            // Temporary and final files share a directory. Never replace a recording
            // another writer may already have published for this key.
            Files.move(tmp.toPath(), target.toPath())
            AudioEdges.analyze(target, pcm)
            return Library.Saved(id, hash, ms, target.length())
        } finally {
            tmp.delete()
        }
    }

    fun silence(
        ch: Chapter,
        cues: List<Cue>,
        revision: CueRevision? = null,
        replacing: Map<Int, String> = emptyMap(),
    ) {
        val hash = SILENT_CLIP
        val pcm = Pcm(24000, ByteArray(3840), 0)
        db.file(hash).parentFile!!.mkdirs()
        val silent = db.cachedClip(0, hash) ?: run {
            val file = db.file(hash)
            if (file.isFile && file.length() == pcm.bytes.size + 44L && file.readBytes().contentEquals(pcm.wav()))
                Library.Saved(0, hash, pcm.ms, file.length())
            else write(0, if (file.exists()) UUID.randomUUID().toString().digest() else hash, pcm.wav(), pcm)
        }
        db.commitClips(
            ch.id,
            cues.map { silent.copy(id = it.id, renderKey = hash) },
            revision = revision,
            replacing = replacing,
        )
    }

    suspend fun run(
        ch: Chapter,
        lines: List<Cue>,
        roles: Map<String, Actor>,
        cfg: Options,
        revision: CueRevision? = null,
        replacing: Map<Int, String> = emptyMap(),
        report: (String, Int) -> Unit,
    ) = coroutineScope {
        val todo = lines.filterNot(db::hasClip)
        if (todo.isEmpty()) return@coroutineScope
        cfg.checkSpokenLanguages(todo.map { it.lang })
        val done = AtomicInteger(lines.size - todo.size)
        val folder = db.file("0".repeat(64)).parentFile!!
        folder.mkdirs()
        val takes =
            Takes.plan(todo, roles.mapValues { it.value.voice }, cfg).map { t ->
                if (revision == null) t
                else t.copy(hashes = t.hashes.map { (it + UUID.randomUUID()).digest() })
            }
        val requests = takes.groupBy { it.hashes }.values.toList()
        val next = AtomicInteger()
        val failure = AtomicReference<Exception?>()
        val status = Any()
        // Completion of another in-flight clip must not hide the current retry notice.
        fun progress(label: String) {
            synchronized(status) { report(gate.waitingLabel ?: label, done.get()) }
        }
        val workers =
            minOf(
                requests.size,
                cfg.parallelism.coerceIn(1, cfg.provider.maxParallel.coerceIn(1, 4)),
            )
        suspend fun render(batch: List<Take>) {
            val t = batch.first()
            val job = currentCoroutineContext()
            fun commit(files: List<Library.Saved>, receipt: Charge?) {
                val items = batch.flatMap { group ->
                    files.mapIndexed { index, file ->
                        val cue = group.cues[index]
                        file.copy(
                            id = cue.id,
                            renderKey =
                                cfg.provider
                                    .render(cue, roles.getValue(cue.role).voice, cfg)
                                    .cacheKey
                                    .digest(),
                        )
                    }
                }
                if (revision != null || replacing.isNotEmpty()) job.ensureActive()
                db.commitClips(ch.id, items, receipt, revision, replacing)
                done.addAndGet(items.size)
            }
            // A shared WAV must not be unlinked between a cache hit and the new reference.
            val old = synchronized(db.recordingLock) {
                val hits = t.cues.mapIndexedNotNull { idx, c -> db.cachedClip(c.id, t.hashes[idx]) }
                if (hits.size == t.cues.size) commit(hits, null)
                hits
            }
            if (old.size == t.cues.size) {
                progress("已保存音频")
                return
            }
            // A regenerated take may split at different positions even when the
            // request and weights match. Use a new set of keys for the entire take
            // if any part would collide, including a clip held only by undo.
            val output = if (old.isNotEmpty() || t.hashes.any { db.file(it).exists() || db.cached(it) != null }) {
                val version = UUID.randomUUID().toString()
                t.hashes.map { (it + version).digest() }
            } else t.hashes
            var receipt: Charge? = null
            suspend fun send(): List<Library.Saved> {
                check(folder.usableSpace > 48L * 1024 * 1024) { "存储空间不足，请清理缓存" }
                currentCoroutineContext().ensureActive()
                val model = t.request.hubModel.ifEmpty { t.request.body.optString("model") }
                val estimate = cfg.speechCharge(t.request.characters, model)
                check((cfg.allowance?.cap ?: 0.0) == 0.0 || !estimate.incomplete) {
                    "使用预算时，请先填写语音单价，免费填 0"
                }
                val hold = cfg.allowance?.reserve(estimate.high)
                receipt = estimate
                val saved =
                    try {
                        if (t.stream) {
                            val wave =
                                checkNotNull(cfg.provider.pcm).receive(api, t.request, cfg, gate) {
                                    progress(it + " · 第 ${t.cues.first().id} 句")
                                }
                            if (wave.charged >= 0)
                                receipt =
                                    cfg.provider
                                        .charge(
                                            wave.charged,
                                            model,
                                            prices = cfg.prices,
                                            origin = UsageOrigin.API,
                                        )
                                        .copy(sentAt = estimate.sentAt)
                            wave
                                .split(t.weights) { i ->
                                    Pacing.continues(t.cues[i], t.cues[i + 1])
                                }
                                .mapIndexed { i, part ->
                                    write(t.cues[i].id, output[i], part.wav(), part)
                                }
                        } else {
                            val data = cfg.provider.synthesize(api, t.request, cfg, gate)
                            val pcm =
                                if (cfg.usesCustom && data.decodeToString(0, 4) == "RIFF")
                                    hubPcm(data)
                                else null
                            listOf(
                                write(t.cues.first().id, output.first(), pcm?.wav() ?: data, pcm)
                            )
                        }
                    } catch (e: Exception) {
                        if (hold != null && e.notSubmitted()) cfg.allowance?.settle(hold, 0.0)
                        throw e
                    }
                if (hold != null) cfg.allowance?.settle(hold, checkNotNull(receipt).high)
                return saved
            }
            val files =
                when {
                    cfg.provider === MossSpeech ->
                        gate.speech(t.location(ch), cfg.parallelism, failure, ::progress, ::send)
                            ?: return
                    else -> {
                        progress("合成 · " + t.cues.first().role)
                        gate.await(local = cfg.usesHub)
                        if (failure.get() != null) return
                        send()
                    }
                }
            commit(files, receipt)
            progress("已保存音频")
        }
        List(workers) {
                launch {
                    while (isActive && failure.get() == null) {
                        val batch = requests.getOrNull(next.getAndIncrement()) ?: break
                        try {
                            render(batch)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failure.compareAndSet(null, e)
                        }
                    }
                }
            }
            .joinAll()
        failure.get()?.let { throw it }
        Unit
    }
}
