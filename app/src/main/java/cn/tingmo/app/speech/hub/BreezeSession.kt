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

    private fun file(key: String): AtomicFile {
        require(key.matches(Regex("[a-f0-9]{64}")))
        return AtomicFile(File(dir, key + ".wav"))
    }

    fun read(key: String): ByteArray? =
        file(key).let { if (it.baseFile.isFile) it.readFully() else null }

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

    fun transcript(address: String, key: String): String {
        check(info.getString("endpoint-" + key, null) == hubEndpoint(address).toString()) {
            "参考音与当前服务器不匹配，请重新选择参考音"
        }
        return checkNotNull(info.getString(key, null)) { "参考音已失效，请重新选择" }
    }

    fun saveDesigned(key: String, pcm: Pcm) = store(key, pcm.wav())
}

/**
 * One serial session per production queue. Task tickets survive cancellation and process death.
 * Neither the server's file path nor the user's local URI is ever persisted in a book.
 */
class HubSession
internal constructor(
    context: Context,
    private val settings: HubSettings,
    private val hub: AudioCppHub = AudioCppHub(settings.address),
) {
    private val tickets = context.getSharedPreferences("breeze-tickets", 0)
    private val references = HubReferences(context)
    private val uploaded = mutableMapOf<String, Pair<String, String>>()
    private var instance: HubInstance? = null
    internal var onDesign: (Charge) -> Unit = {}

    private fun token(key: String) =
        (hub.origin.toString() + "|" + settings.modelId + "|" + settings.instance + "|" + key)
            .digest()

    private suspend fun selected() =
        instance ?: hub.ready(settings.instance, settings.modelId).also { instance = it }

    private suspend fun request(body: JSONObject, key: String, report: (String) -> Unit): Pcm {
        val token = token(key)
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
            val wave = hub.awaitAudio(id, settings.modelId, report)
            tickets.edit().remove(token).apply()
            return wave
        } catch (e: Exception) {
            if (
                e is HubTaskEnded ||
                    e is ServiceError && e.code == 404 ||
                    e is IllegalArgumentException
            ) {
                tickets.edit().remove(token).apply()
                if (e is ServiceError) error("Hub 任务或音频已被清理，继续制作可重新生成")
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
        if (voice.ref.isNotBlank()) {
            words = references.transcript(settings.address, voice.ref)
            require(!model.needsTranscript || words.isNotBlank()) { "请重新选取参考音，并填写逐字原文" }
            references.serverId(voice.ref)?.let { id ->
                val v = hub.voices().singleOrNull { it.id == id } ?: error("Hub 音色库已变更，请重新选声")
                return (v.path to words).also { uploaded[cache] = it }
            }
            bytes = checkNotNull(references.read(voice.ref)) { "参考音缺失，请重新选择" }
        } else {
            check(model.canPin)
            words = model.sample
            val body =
                HubRequests.speech(
                    model,
                    words,
                    voice.prompt,
                    voice.seed,
                    settings.guidance,
                    settings.extra,
                    voice.speaker,
                    model.defaultLanguage.ifEmpty { "Chinese" },
                )
            val key = token("design|" + raw + "|" + body)
            bytes =
                references.read(key)
                    ?: run {
                        report("生成专属样音")
                        val sample = request(body, key) { report("设计音色 · " + it) }
                        require(sample.ms in 1500..30000) { "设计样音时长异常，请调整描述后重试" }
                        references.saveDesigned(key, sample)
                        onDesign(
                            HubSpeech.charge(words.characters(), settings.modelId, design = true)
                        )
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
    val needs =
        lines
            .filter { it.clip.isBlank() || it.size == 0L || db.file(it.clip).length() != it.size }
            .map { it.role }
            .toSet()
    val model = cfg.hub.model
    val missing = cast.filter { it.name in needs && it.hubBinding(model.id).isBlank() }
    for (actor in cast.filter { it.name in needs }) {
        HubVoice.forActor(actor, cfg.hub).validateFor(model, actor.name)
    }
    val briefs = mutableMapOf<String, String>()
    if (model.allowsPrompt && cfg.hub.describe) {
        val people = missing.filter {
            it.name != NARRATOR &&
                it.rank <= 2 &&
                (it.brief.isBlank() || model.japaneseCaption || model.presetStyle)
        }
        for (batch in people.chunked(VoiceDirector.BATCH)) {
            check(cfg.llmReady) { "请先配置 ${cfg.llmName}，或关闭自动拟写" }
            report("${cfg.llmName} 拟写音色 · ${batch.size} 人")
            briefs +=
                api.describe(batch.map { VoiceDirector.context(it, lines) }, cast, cfg) {
                    db.spend(ch.book, it)
                }
        }
    }
    val fresh = missing.map { a ->
        val voice = HubVoice.forActor(a, cfg.hub, briefs[a.name])
        a.withHubBinding(model.id, voice.encode())
    }
    if (fresh.isNotEmpty()) db.actors(ch.book, fresh)
    return (cast + fresh).associate { it.name to it.copy(voice = it.hubBinding(model.id)) }
}
