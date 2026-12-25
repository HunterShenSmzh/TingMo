package cn.tingmo.app

import org.json.JSONArray
import org.json.JSONObject

internal val customScopePattern = Regex("custom:[0-9a-f]{64}")
internal const val RICH_TEMPLATE =
    """{
  "model": "{{model}}",
  "text": "{{input}}",
  "voice": "{{voice}}",
  "speaker": "{{role}}",
  "instructions": "{{prompt}}，用{{mood}}的语气朗读",
  "language": "{{lang}}",
  "speed": "{{speed}}",
  "pitch": "{{pitch}}",
  "pauses": "{{pauses}}",
  "readings": "{{readings}}"
}"""

data class CustomTts(
    val access: ApiAccess = ApiAccess(),
    val model: String = "",
    val voice: String = "",
    val prompt: String = "",
    val template: String = ENGINE_TEMPLATE,
    val response: String = "",
    val speed: Double = 1.0,
    val pitch: Double = 1.0,
    val price: String = "",
    val describe: Boolean = false,
) {
    val scope = "custom:" + (access.url.trim() + "|" + model).digest()
    val label
        get() = model.ifBlank { "自定义语音" }

    internal fun solo() = CustomVoice(voice, prompt)

    fun costLabel(chars: Int) =
        rateValue(price)?.let { "预计 " + (chars * it / 10000).yuan() } ?: "未设单价"

    fun validate() {
        apiEndpoint(access.url)
        access.fields()
        require(
            (model.isEmpty() || model.isNotBlank()) &&
                model.length <= 160 &&
                "://" !in model &&
                model.none(Char::isISOControl)
        ) {
            "模型 ID 最多 160 字"
        }
        require(price.isBlank() || rateValue(price) != null) { "请核对语音单价" }
        require(
            response.isEmpty() ||
                response.length <= 256 &&
                    response.split('.').all { it.matches(Regex("[A-Za-z0-9_-]+")) }
        ) {
            "请使用 data.0.audio 这样的字段路径"
        }
        require(speed.isFinite() && pitch.isFinite()) { "请检查语速和音调" }
        previewBody()
    }

    fun previewBody() =
        CustomSpeech.render(
                Cue(
                    1,
                    "「你好，重庆！」",
                    "小雨",
                    1,
                    3,
                    hints = LineHints(listOf(4 to 2), listOf("重庆" to "chong2 qing4")),
                ),
                CustomVoice(voice, prompt.ifBlank { "轻快自然" }, "活泼", "adult", "female").encode(),
                Options(provider = CustomSpeech, custom = this),
            )
            .body

    fun encode() =
        access
            .encode()
            .put("model", model)
            .put("voice", voice)
            .put("prompt", prompt)
            .put("template", template)
            .put("response", response)
            .put("speed", speed)
            .put("pitch", pitch)
            .put("price", price)
            .put("describe", describe)

    companion object {
        fun decode(o: JSONObject, access: ApiAccess) =
            CustomTts(
                access,
                o.optString("model"),
                o.optString("voice"),
                o.optString("prompt"),
                o.optString("template", ENGINE_TEMPLATE),
                o.optString("response"),
                o.optDouble("speed", 1.0),
                o.optDouble("pitch", 1.0),
                o.optString("price"),
                o.optBoolean("describe"),
            )
    }
}

internal data class CustomVoice(
    val id: String,
    val prompt: String,
    val style: String = "",
    val age: String = "unknown",
    val gender: String = "neutral",
) {
    init {
        require(
            id.length <= 512 &&
                prompt.length <= 2000 &&
                style.length <= 2000 &&
                age in ages &&
                gender in genders
        ) {
            "请检查自定义角色音色和描述"
        }
    }

    fun encode() =
        JSONObject()
            .put("id", id)
            .put("prompt", prompt)
            .put("style", style)
            .put("age", age)
            .put("gender", gender)
            .toString()

    companion object {
        fun decode(raw: String) =
            parseEngineObject(raw, 1).run {
                CustomVoice(
                    getString("id"),
                    getString("prompt"),
                    getString("style"),
                    getString("age"),
                    getString("gender"),
                )
            }

        fun forActor(a: Actor, cfg: CustomTts, brief: String? = null): CustomVoice {
            a.hubBinding(cfg.scope)
                .takeIf { it.isNotBlank() }
                ?.let {
                    return decode(it)
                }
            val prompt =
                if (a.name == NARRATOR) cfg.prompt else brief ?: cfg.prompt.ifBlank { a.style }
            return CustomVoice(cfg.voice, prompt, a.style, a.age, a.gender)
        }
    }
}

internal suspend fun customCast(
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
    val missing = cast.filter { it.name in needs && it.hubBinding(cfg.voiceScope).isBlank() }
    val briefs = mutableMapOf<String, String>()
    if (cfg.custom.describe && "{{prompt}}" in cfg.custom.template) {
        for (batch in
            missing.filter { it.name != NARRATOR && it.rank <= 2 }.chunked(VoiceDirector.BATCH)) {
            check(cfg.llmReady) { "请先配置 ${cfg.llmName}，或关闭自动拟写" }
            report("${cfg.llmName} 拟写音色 · ${batch.size} 人")
            briefs +=
                api.describe(batch.map { VoiceDirector.context(it, lines) }, cast, cfg) {
                    db.spend(ch.book, it)
                }
        }
    }
    val fresh = missing.map { a ->
        a.withHubBinding(
            cfg.voiceScope,
            CustomVoice.forActor(a, cfg.custom, briefs[a.name]).encode(),
        )
    }
    if (fresh.isNotEmpty()) db.actors(ch.book, fresh)
    return (cast + fresh).associate { it.name to it.copy(voice = it.hubBinding(cfg.voiceScope)) }
}

internal fun Options.speechCharge(chars: Int, model: String = ""): Charge {
    if (!usesCustom) return provider.charge(chars, model, prices = prices)
    val rate = rateValue(custom.price)
    return CustomSpeech.charge(chars, custom.label)
        .copy(
            low = chars * (rate ?: 0.0) / 10000,
            high = chars * (rate ?: 0.0) / 10000,
            origin = if (rate == null) UsageOrigin.UNPRICED else UsageOrigin.LOCAL,
        )
}

object CustomSpeech : SpeechProvider {
    override val defaultTemplate = ENGINE_TEMPLATE

    override fun preview(raw: String) = CustomTts(template = raw).previewBody().toString(2)

    override suspend fun voices(api: Cloud, options: Options) = emptyList<Voice>()

    override fun charge(
        characters: Int,
        model: String,
        design: Boolean,
        prices: PriceBook,
        origin: UsageOrigin,
    ) =
        Charge(
            Meter(ServiceKind.TTS, "自定义 TTS", model.ifBlank { "自定义语音" }, "字符"),
            characters.toLong(),
            0.0,
            origin = UsageOrigin.UNPRICED,
        )

    override fun input(c: Cue, cfg: Options) = c.speech.ifBlank { c.text }.spokenText().text

    override fun render(cue: Cue, voice: String, options: Options): SpeechRequest {
        val cfg = options.custom
        val v = if (voice == "compare") cfg.solo() else CustomVoice.decode(voice)
        val spoken = cue.speech.ifBlank { cue.text }.spokenText()
        val text = spoken.text
        require(text.isNotBlank()) { "第 ${cue.id} 句没有可读文字" }
        val readings = JSONArray()
        if (cue.lang == "Chinese")
            (Script.dictionary(options.dict) +
                    (if (cue.speech.isBlank()) cue.hints.readings else emptyList()))
                .distinctBy { it.first }
                .filter { it.first in text }
                .forEach { (word, pinyin) ->
                    readings.put(JSONObject().put("word", word).put("pinyin", pinyin))
                }
        val pauses = JSONArray()
        if (cue.speech.isEmpty())
            cue.hints.pauses
                .sortedBy { it.first }
                .distinctBy { it.first }
                .forEach { (at, ticks) ->
                    val pos = spoken.boundary(at)
                    if (pos in 1 until text.length && ticks in 1..9)
                        pauses.put(JSONObject().put("offset", pos).put("ms", ticks * 100))
                }
        val language =
            listOf("zh", "en", "ja", "ko", "fr", "de", "es", "ru")
                .getOrNull(languages.indexOf(cue.lang)) ?: cue.lang
        val mood = moods.getOrElse(cue.mood) { moods.first() }
        val body =
            expandSpeechTemplate(
                cfg.template,
                mapOf(
                    "model" to cfg.model,
                    "voice" to v.id,
                    "voice_id" to v.id,
                    "input" to text,
                    "text" to text,
                    "speaker" to cue.role,
                    "role" to cue.role,
                    "mood" to mood,
                    "emotion" to mood,
                    "mood_id" to cue.mood,
                    "style" to v.style,
                    "gender" to v.gender,
                    "age" to v.age,
                    "prompt" to v.prompt,
                    "language" to cue.lang,
                    "lang" to language,
                    "pitch" to cfg.pitch,
                    "speed" to cfg.speed,
                    "pause_ms" to cue.pause * 100,
                    "pauses" to pauses,
                    "readings" to readings,
                    "cue_id" to cue.id,
                    "is_narrator" to (cue.role == NARRATOR),
                ),
            )
        val hash =
            ("custom1|" + cfg.scope + "|" + cfg.access.headers + "|" + cfg.response + "|" + body)
                .digest()
        return SpeechRequest(body, text.characters(), hash)
    }

    override suspend fun synthesize(
        api: Cloud,
        request: SpeechRequest,
        options: Options,
        gate: RequestGate?,
    ): ByteArray {
        val cfg = options.custom
        val response =
            CompatibleHttp.post(
                cfg.access,
                apiEndpoint(cfg.access.url),
                request.body,
                "自定义 TTS",
                max = 12 * 1024 * 1024,
            )
        val bytes = engineAudio(response.bytes, cfg.response)
        val magic = bytes.decodeToString(0, 4)
        val mp3 =
            magic.startsWith("ID3") ||
                (bytes[0].toInt() and 255) == 255 && (bytes[1].toInt() and 230) == 226
        require(mp3 || magic == "RIFF") { "自定义 TTS 仅支持 MP3 或 WAV" }
        if (magic == "RIFF")
            try {
                validateHubWave(bytes)
            } catch (_: IllegalArgumentException) {
                error("自定义 TTS 返回了无效 WAV，请使用未压缩 PCM 或浮点格式")
            }
        return bytes
    }
}
