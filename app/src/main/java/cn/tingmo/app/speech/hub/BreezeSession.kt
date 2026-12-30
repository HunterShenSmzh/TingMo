package cn.tingmo.app

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*
import org.json.JSONObject

internal const val BREEZE_SAMPLE = "清晨，河边的石桥上还有一层薄雾，几只小鸟从远处飞了过来。"

internal class HubReferences(context: Context) {
    private val dir = File(context.noBackupFilesDir, "breeze")
    private val verified = mutableMapOf<String, Pair<Long, Long>>()

    private fun file(key: String): AtomicFile {
        require(key.matches(Regex("[a-f0-9]{64}")))
        return AtomicFile(File(dir, key + ".wav"))
    }

    fun read(key: String): ByteArray? =
        file(key).let { if (it.baseFile.isFile) it.readFully() else null }

    fun checkedSample(key: String): ByteArray {
        val bytes = checkNotNull(read(key)) { "参考音缺失，请重新选择" }
        val pcm = hubPcm(bytes)
        pcm.checkSample()
        fingerprint(key)?.let { check(fingerprint(pcm) == it) { "参考音损坏，请重新选择" } }
        return bytes
    }

    // A book can span thousands of chapters. Do not decode every unchanged file
    // on each chapter boundary. Upload always checks the actual bytes again.
    fun available(key: String): Boolean {
        val source = file(key).baseFile
        if (!source.isFile) return false
        val stamp = source.length() to source.lastModified()
        if (verified[key] == stamp) return true
        if (runCatching { checkedSample(key) }.isFailure) return false
        verified[key] = stamp
        return true
    }

    private fun store(key: String, data: ByteArray) {
        dir.mkdirs()
        val target = file(key)
        val out = target.startWrite()
        try {
            out.write(data)
            target.finishWrite(out)
        } catch (e: Exception) {
            target.failWrite(out)
            throw e
        }
    }

    private val info = context.getSharedPreferences("breeze-reference", 0)

    fun add(address: String, bytes: ByteArray, words: String): String {
        val wav = hubPcm(bytes)
        require(wav.ms in 2000..20000 && words.trim().length <= 400) { "参考音需为 2–20 秒，原文至多 400 字" }
        wav.checkSample()
        val hash =
            android.util.Base64.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(bytes),
                android.util.Base64.NO_WRAP,
            )
        val key = (hubEndpoint(address).toString() + hash + words.trim()).digest()
        store(key, wav.wav())
        check(
            info
                .edit()
                .putString(key, words.trim())
                .putString("endpoint-" + key, hubEndpoint(address).toString())
                .putString("pcm-" + key, fingerprint(wav))
                .commit()
        )
        return key
    }

    fun server(address: String, id: String, words: String): String {
        require(id.isNotBlank() && id.length <= 128 && words.trim().length <= 400)
        val endpoint = hubEndpoint(address).toString()
        val key = ("library|" + endpoint + "|" + id + "|" + words.trim()).digest()
        check(
            info
                .edit()
                .putString(key, words.trim())
                .putString("endpoint-" + key, endpoint)
                .putString("voice-" + key, id)
                .commit()
        )
        return key
    }

    fun serverId(key: String) = info.getString("voice-" + key, null)

    fun fingerprint(pcm: Pcm): String =
        android.util.Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(pcm.bytes),
            android.util.Base64.NO_WRAP,
        )

    fun fingerprint(key: String) = info.getString("pcm-" + key, null)

    fun source(key: String) =
        serverId(key)?.let { "library:$it" } ?: info.getString("source-" + key, null).orEmpty()

    fun narrator(key: String): String? = info.getString("solo-" + key, null)

    fun rememberNarrator(key: String, ref: String) {
        check(info.edit().putString("solo-" + key, ref).commit()) { "无法保存自动旁白" }
    }

    fun pendingDesigner(key: String): HubInstance? {
        val saved = info.getString("designer-$key", null) ?: return null
        val model = saved.substringBefore('|')
        if (model !in helperModels) return null
        return HubInstance(saved.substringAfter('|'), "", "", model)
    }

    fun rememberDesigner(key: String, source: HubInstance?) {
        val value = source?.let { it.modelId + "|" + it.id }
        check(info.edit().putString("designer-$key", value).commit()) { "无法保存制样进度" }
    }

    fun transcript(address: String, key: String): String {
        check(info.getString("endpoint-" + key, null) == hubEndpoint(address).toString()) {
            "参考音与当前服务器不匹配，请重新选择参考音"
        }
        return checkNotNull(info.getString(key, null)) { "参考音已失效，请重新选择" }
    }

    fun saveDesigned(key: String, pcm: Pcm) = store(key, pcm.wav())

    fun localItems(): List<ShelfVoice> = info.all.keys.filter { it.startsWith("pcm-") }.mapNotNull {
        val key = it.removePrefix("pcm-")
        if (!file(key).baseFile.isFile) return@mapNotNull null
        val words = info.getString(key, "").orEmpty()
        ShelfVoice("本机 Hub", key, words.take(18).ifBlank { "本机参考音" } + " · " + key.take(5), words)
    }

    fun generated(id: String): String? = info.getString("generated-" + id, null)
        ?.takeIf { file(it).baseFile.isFile }

    fun keepGenerated(id: String, address: String, audio: ByteArray, words: String, source: String): String {
        val ref = add(address, audio, words)
        check(info.edit().putString("generated-" + id, ref).putString("source-" + ref, source).commit())
        return ref
    }
}

/**
 * One serial session per production queue. Task tickets survive cancellation and process death.
 * Neither the server's file path nor the user's local URI is ever persisted in a book.
 */
class HubSession
internal constructor(
    private val context: Context,
    private val settings: HubSettings,
    private val hub: AudioCppHub = AudioCppHub(settings.address),
    timeoutSeconds: Int = 0,
) {
    private val tickets = context.getSharedPreferences("breeze-tickets", 0)
    private val references = HubReferences(context)
    private val uploaded = mutableMapOf<String, Pair<String, String>>()
    private var instance: HubInstance? = null
    private var options = Options(provider = HubSpeech, hub = settings, ttsTimeoutSeconds = timeoutSeconds)
    private var cloud: Cloud? = null
    internal var onDesign: (Charge) -> Unit = {}
    internal fun configureSources(api: Cloud, cfg: Options) {
        options = cfg
        cloud = api
        auto.configure(api, cfg)
    }
    private fun designKey(body: JSONObject) = "auto-design|" + body.toString().digest()

    internal val auto = HubAutoVoices(context, settings, hub, references,
        pending = { source, body -> tickets.contains(token(designKey(body), source.modelId, source.id)) },
    ) { source, body, report ->
        // A design must have its own instance, ticket and history, even on the same Hub.
        val config = HubSettings(address = settings.address, instance = source.id, modelId = source.modelId)
        val designer = HubSession(context, config, hub, options.ttsTimeoutSeconds)
        designer.instance = source
        val cost = HubSpeech.charge(body.getString("text").characters(), source.modelId, true, prices = options.prices)
        options.copy(sampleReceipt = onDesign).meterSample(cost) {
            designer.request(body, designKey(body), report)
        }
    }

    private fun token(key: String, model: String = settings.modelId, id: String = settings.instance) =
        (hub.origin.toString() + "|" + model + "|" + id + "|" + key)
            .digest()

    private suspend fun selected() =
        instance ?: auto.selected().also { instance = it }

    internal suspend fun request(body: JSONObject, key: String, report: (String) -> Unit): Pcm {
        val token = token(key)
        // Only a definitive failure can switch instances. A resumed request may not
        // have its reference path attached, so it only polls the saved task.
        val resumed = tickets.contains(token)
        val tried = mutableSetOf<String>()
        while (true) {
            try {
                return postAndAwait(body, token, report)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val failed = e is HubTaskEnded ||
                    (e is ServiceError && e.code in setOf(404, 409, 429) && !tickets.contains(token))
                if (resumed || !failed || settings.instance.isNotBlank()) throw e
                tried += instance?.id ?: throw e
                instance = auto.alternatives().firstOrNull { it.id !in tried } ?: throw e
                report("切换至同模型的备用实例")
            }
        }
    }

    private suspend fun postAndAwait(body: JSONObject, token: String, report: (String) -> Unit): Pcm {
        val old = tickets.getString(token, null)
        val id =
            old
                ?: run {
                    val selected = selected()
                    currentCoroutineContext().ensureActive()
                    // Once a non-idempotent POST has started, keep the ticket even if the reader
                    // pauses.
                    withContext(NonCancellable) {
                        val task = hub.submit(selected, body)
                        check(tickets.edit().putString(token, task).commit()) { "无法保存 Hub 任务进度" }
                        task
                    }
                }
        currentCoroutineContext().ensureActive()
        try {
            val wave = hub.awaitAudio(id, settings.modelId, options.ttsTimeoutSeconds, report)
            tickets.edit().remove(token).apply()
            return wave
        } catch (e: Exception) {
            if (
                e is HubTaskEnded ||
                    e is ServiceError && e.code == 404 ||
                    e is IllegalArgumentException
            ) {
                tickets.edit().remove(token).apply()
                if (e is ServiceError) throw HubTaskEnded("Hub 任务或音频已被清理，继续制作可重新生成")
            }
            throw e
        }
    }

    private suspend fun reference(raw: String, report: (String) -> Unit): Pair<String, String> {
        val voice = HubVoice.decode(raw)
        val cache = voice.ref.ifBlank { raw }
        uploaded[cache]?.let {
            return it
        }
        val model = settings.model
        val words: String
        val bytes: ByteArray
        val shelf = VoiceShelf(context)
        if (voice.ref.isNotBlank() && shelf.selected(options.referenceDestination, voice.ref)) {
            words = checkNotNull(shelf.entry(voice.ref)).words
            require(!model.needsTranscript || words.isNotBlank()) { "该模型需要逐字原文" }
            report("正在准备本机音色")
            bytes = shelf.resolve(voice.ref, options, checkNotNull(cloud))
        } else if (voice.ref.isNotBlank()) {
            words = references.transcript(settings.address, voice.ref)
            require(!model.needsTranscript || words.isNotBlank()) { "请重新选取参考音，并填写逐字原文" }
            references.serverId(voice.ref)?.let { id ->
                val v = auto.library().singleOrNull { it.id == id } ?: error("Hub 音色库已变更，请重新选声")
                return (v.path to words).also { uploaded[cache] = it }
            }
            bytes = references.checkedSample(voice.ref)
        } else {
            check(model.canPin)
            words = if (voice.sampleLanguage.isBlank()) model.sample else stockVoiceSample(voice.sampleLanguage)
            val body =
                HubRequests.speech(
                    model,
                    words,
                    voice.prompt,
                    voice.seed,
                    settings.guidance,
                    settings.extra,
                    voice.speaker,
                    voice.sampleLanguage.ifEmpty { model.defaultLanguage.ifEmpty { "Chinese" } },
                )
            val key = token("design|" + raw + "|" + body)
            bytes =
                references.read(key)?.takeIf { runCatching { hubPcm(it).checkSample() }.isSuccess }
                    ?: run {
                        report("生成专属样音")
                        val cost = HubSpeech.charge(words.characters(), settings.modelId, design = true, prices = options.prices)
                        val sample = options.copy(sampleReceipt = onDesign).meterSample(cost) {
                            request(body, key) { report("设计音色 · " + it) }
                        }
                        sample.checkSample()
                        references.saveDesigned(key, sample)
                        shelf.remember(ShelfVoice("本机 Hub", key, model.label + " · " + key.take(6), words))
                        sample.wav()
                    }
        }
        currentCoroutineContext().ensureActive()
        report("同步参考音")
        return (hub.upload(bytes) to words).also { uploaded[cache] = it }
    }

    internal suspend fun speak(req: SpeechRequest, report: (String) -> Unit = {}): Pcm {
        require(req.hubModel == settings.modelId) { "合成模型已切换，请重新开始" }
        var body = req.body
        if (req.reference.isNotBlank() && !tickets.contains(token(req.cacheKey))) {
            selected()
            val (path, words) = reference(req.reference, report)
            body = HubRequests.attach(settings.model, body, path, words)
            if (settings.emotionRef.isNotEmpty()) {
                settings.validateEmotion(body.getJSONObject("options"))
                val emotion = settings.solo().copy(ref = settings.emotionRef, pin = false)
                val sample = reference(emotion.encode(), report)
                body.put("audio", sample.first)
            }
        }
        val wave = request(body, req.cacheKey, report)
        return wave.withPauses(HubRequests.plainText(settings.model, body).length, req.pauses)
    }
}

internal suspend fun hubCast(
    db: Library,
    api: Cloud,
    ch: Chapter,
    lines: List<Cue>,
    cfg: Options,
    report: (String) -> Unit,
): Map<String, Actor> {
    val cast = db.cast(ch.book)
    val unspoken = lines.filterNot(db::hasClip).groupBy { it.role }
    val model = cfg.hub.model
    val auto = cfg.hubSession?.also { it.configureSources(api, cfg) }?.auto
    val previous = cast.associate { it.name to it.hubBinding(model.id) }
    val sid = db.seriesId(ch.book)
    val people = sid?.let { db.seriesPeople(it) }.orEmpty()
    val local = db.localVoices(ch.book)
    val represented = cast.filterNot { it.name in local }.mapNotNullTo(hashSetOf()) {
        people.match(it)?.actor?.name
    }
    val used = mutableSetOf(cfg.hub.solo().speaker)
    val prompts = mutableSetOf<String>()
    val refs = mutableSetOf(cfg.hub.reference)
    val sources = mutableSetOf<String>()
    fun reserve(v: HubVoice) {
        prompts += v.prompt
        if (v.speaker.isNotEmpty()) used += v.speaker
        if (v.ref.isNotEmpty()) refs += v.ref
        if (v.sourceId.isNotEmpty()) sources += v.sourceId
    }
    // Speakers present only in other volumes also own their timbres. Respect every
    // manual choice before deciding which automatic bindings need replacement.
    for ((actor) in people) {
        if (actor.name !in represented)
            actor.hubBinding(model.id).takeIf(String::isNotBlank)?.let { reserve(HubVoice.decode(it)) }
    }
    val bound = previous.filterValues { it.isNotBlank() }.mapValues { HubVoice.decode(it.value) }
    bound.values.filter { it.sourceId.isBlank() }.forEach(::reserve)
    val missing = mutableListOf<Actor>()
    for (actor in cast.sortedWith(voiceOrder)) {
        val voice = bound[actor.name]
        val needed = actor.name in unspoken
        if (voice == null) {
            if (needed) missing += actor
        } else if (voice.sourceId.isNotEmpty()) {
            if (needed && voice.ref.isNotBlank()) {
                val allocator = checkNotNull(auto)
                if (voice.sourceId in sources || allocator.conflicts(voice.ref, refs) ||
                    !allocator.available(voice.ref)) {
                    missing += actor.withHubBinding(model.id, "")
                    continue
                }
            }
            reserve(voice)
        }
    }
    val briefs = db.externalVoiceBriefs(api, ch, cfg, missing, cast, lines, report)
    val fresh = mutableMapOf<String, String>()
    try {
        for ((index, a) in missing.withIndex()) {
            currentCoroutineContext().ensureActive()
            val language = unspoken.getValue(a.name).first().lang
            val candidate = HubVoice.forActor(a, cfg.hub, briefs[a.name], used)
                .withSampleLanguage(model, language)
            val base = if (a.name == NARRATOR || candidate.ref.isNotBlank()) candidate
                else candidate.copy(prompt = model.distinctDirection(candidate.prompt, candidate.seed, prompts::contains))
            if (a.name != NARRATOR && base.speaker.isNotBlank() && base.speaker in used)
                report("预设音色已全部使用，${a.name} 将复用 ${base.speaker}")
            val voice = if (cfg.autoHubReference && base.ref.isBlank()) {
                checkNotNull(auto).assign(a, base, refs, language, sources,
                    unassigned = missing.subList(index + 1, missing.size), report = report)
            } else base
            voice.validateFor(model, a.name)
            reserve(voice)
            fresh[a.name] = voice.encode()
        }
    } finally {
        // Preserve completed assignments on pause or source failure. A manual edit
        // during a network request always wins, including an independent volume.
        if (fresh.isNotEmpty()) db.write {
            val updates = db.cast(ch.book).mapNotNull { a ->
                val encoded = fresh[a.name] ?: return@mapNotNull null
                val old = previous[a.name]
                if (a.hubBinding(model.id) != old) return@mapNotNull null
                if (!old.isNullOrEmpty() && sid != null && sid == db.seriesId(ch.book) &&
                    a.name !in db.localVoices(ch.book)) {
                    val owner = db.seriesPeople(sid).match(a)?.actor
                    if (owner != null && owner.hubBinding(model.id) == old) {
                        db.bindSeriesVoice(sid, owner.name, model.id, encoded, includeIndependent = false, manual = false)
                        return@mapNotNull null
                    }
                }
                a.withHubBinding(model.id, encoded)
            }
            if (updates.isNotEmpty()) db.actors(ch.book, updates)
        }
    }
    return db.cast(ch.book).associate { it.name to it.copy(voice = it.hubBinding(model.id)) }
}
