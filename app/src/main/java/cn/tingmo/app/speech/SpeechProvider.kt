package cn.tingmo.app

import org.json.JSONArray
import org.json.JSONObject

/** The transport owns credentials and destinations. A template can only change JSON data. */
data class SpeechRequest(
    val body: JSONObject,
    val characters: Int,
    val cacheKey: String,
    val pauses: List<Pair<Int, Int>> = emptyList(),
    val reference: String = "",
    val hubModel: String = "",
    // Only materialize the large Base64 WAV while sending, never once per queued line.
    val withSample: ((String) -> JSONObject)? = null,
)

interface SpeechProvider {
    fun charge(
        characters: Int,
        model: String = "",
        design: Boolean = false,
        prices: PriceBook = PriceBook.defaults,
        origin: UsageOrigin = UsageOrigin.LOCAL,
    ): Charge

    val defaultTemplate: String

    fun preview(raw: String): String

    fun input(c: Cue, cfg: Options): String

    fun render(cue: Cue, voice: String, options: Options): SpeechRequest

    val maxParallel: Int
        get() = 1

    val designer: VoiceDesigner?
        get() = null

    val pcm: StreamingSpeech?
        get() = null

    suspend fun synthesize(
        api: Cloud,
        request: SpeechRequest,
        options: Options,
        gate: RequestGate? = null,
    ): ByteArray

    suspend fun voices(api: Cloud, options: Options): List<Voice>
}

interface StreamingSpeech {
    val alwaysPcm: Boolean
        get() = false

    fun canMerge(first: SpeechRequest, next: SpeechRequest) = true

    suspend fun receive(
        api: Cloud,
        request: SpeechRequest,
        options: Options,
        gate: RequestGate,
        progress: (String) -> Unit,
    ): Pcm = stream(api, request, options, gate) { progress("接收音频") }

    fun text(request: SpeechRequest): String

    fun weight(request: SpeechRequest): Int =
        text(request).replace(Regex("""\[pause [0-9.]+s\]"""), "").count { it.isLetterOrDigit() }

    fun streaming(base: SpeechRequest, texts: List<String>): SpeechRequest

    suspend fun stream(
        api: Cloud,
        request: SpeechRequest,
        options: Options,
        gate: RequestGate,
        onFirst: () -> Unit,
    ): Pcm
}

fun interface VoiceDesigner {
    suspend fun create(api: Cloud, cfg: Options, description: String, sample: String): Voice
}

object MossSpeech : SpeechProvider, StreamingSpeech {
    override fun charge(
        characters: Int,
        model: String,
        design: Boolean,
        prices: PriceBook,
        origin: UsageOrigin,
    ) =
        (if (design) prices.design else prices.speech).charge(
            Meter(
                ServiceKind.TTS,
                "MOSS",
                if (design) DESIGN_MODEL else model.ifBlank { MODEL },
                "字符",
            ),
            characters.toLong(),
            origin,
        )

    override val designer = VoiceDesigner { api, cfg, description, sample ->
        checkNotNull(api.design(cfg.moss, description, sample, true, cfg.ttsTimeoutSeconds).voice) { "音色保存结果待核对" }
    }
    override val maxParallel = 4
    override val pcm
        get() = this

    override fun text(request: SpeechRequest) = request.body.getString("input")

    override suspend fun stream(
        api: Cloud,
        request: SpeechRequest,
        options: Options,
        gate: RequestGate,
        onFirst: () -> Unit,
    ) = api.stream(request.body, options.moss, gate, options.ttsTimeoutSeconds, onFirst)

    const val DEFAULT =
        """{
  "model": "moss-tts-2.0-pro-preview",
  "voice_id": "{{voice_id}}",
  "input": "{{input}}",
  "language": "{{language}}",
  "stream": false,
  "response_format": "mp3",
  "delivery_method": "audio"
}"""
    // Android's ICU rejects bare closing braces even when the JVM accepts them.
    private val slots = Regex("""\{\{([a-z_]+)\}\}""")
    private val reserved =
        setOf(
            "authorization",
            "key",
            "api_key",
            "token",
            "headers",
            "endpoint",
            "url",
            "webhook_url",
            "voice_url",
            "voice_data",
            "file_id",
            "stream_format",
            "expected_duration_sec",
        )

    private fun pause(ticks: Int) = "[pause ${ticks/10}.${ticks%10}s]"

    override val defaultTemplate
        get() = DEFAULT

    override fun input(c: Cue, cfg: Options): String {
        val spoken = c.speech.ifBlank { c.text }.spokenText()
        val raw = spoken.text
        val chinese = c.lang == "Chinese"
        val manual = if (chinese) cfg.pronunciations() else emptyList()
        val generated =
            if (chinese && c.speech.isBlank())
                c.hints.readings.sortedByDescending { it.first.length }
            else emptyList()
        val pauses =
            if (c.speech.isBlank())
                c.hints.pauses.associate { spoken.boundary(it.first) to it.second }
            else emptyMap()
        var i = 0
        var text = buildString {
            while (i < raw.length) {
                val hit =
                    manual.firstOrNull { raw.startsWith(it.first, i) }
                        ?: generated.firstOrNull { raw.startsWith(it.first, i) }
                if (hit != null) {
                    append(" " + hit.second + " ")
                    i += hit.first.length
                } else append(raw[i++])
                pauses[i]?.let { if (it in 1..9) append('\u0001').append(it).append('\u0002') }
            }
        }
        if (chinese)
            text =
                text
                    .replace(Regex("""<([^<>\n]{1,80})>""")) { "〈" + it.groupValues[1] + "〉" }
                    .replace(Regex(" +(?=[，。！？；、：,.!?;:])"), "")
                    .replace(Regex(" {2,}"), " ")
                    .trim()
        text = text.replace(Regex("\u0001([1-9])\u0002")) { pause(it.groupValues[1].toInt()) }
        require(text.isNotBlank()) { "第 ${c.id} 句没有可读文字" }
        return if (c.pause > 0) text + pause(c.pause) else text
    }

    private fun template(raw: String, params: Map<String, String>): JSONObject {
        require(raw.length <= 6000) { "模板最多 6000 字符" }
        var depth = 0
        var quoted = false
        var escape = false
        for (c in raw) {
            if (escape) {
                escape = false
                continue
            }
            if (quoted && c == '\\') escape = true
            if (c == '"') quoted = !quoted
            if (!quoted && c in "[{") depth++
            if (!quoted && c in "]}") depth--
            require(depth in 0..10) { "请检查 JSON 层级和括号" }
        }
        require(!quoted && depth == 0 && raw.trim().startsWith("{") && raw.trim().endsWith("}")) {
            "请填写完整的 JSON 对象"
        }
        val base =
            try {
                val tokenizer = org.json.JSONTokener(raw)
                val obj = tokenizer.nextValue() as JSONObject
                require(tokenizer.nextClean() == '\u0000')
                obj
            } catch (_: Exception) {
                throw IllegalArgumentException("请求体格式有误，请检查引号、逗号和括号")
            }
        require(
            base.optString("input") == "{{input}}" && base.optString("voice_id") == "{{voice_id}}"
        ) {
            "请保留 input 和 voice_id 的完整占位符"
        }
        require(base.optString("model") in setOf(MODEL, "$MODEL-2026-12-15")) {
            "当前适配器仅支持 MOSS 2.0 Pro Preview 及其 12 月快照"
        }
        require(
            base.optString("response_format") == "mp3" &&
                (!base.has("delivery_method") || base.optString("delivery_method") == "audio") &&
                listOf("stream", "async").all { !base.has(it) || base.opt(it) == false }
        ) {
            "当前播放器需要同步、非流式 MP3 音频"
        }
        fun expand(value: Any): Any =
            when (value) {
                is JSONObject ->
                    JSONObject().apply {
                        for (key in value.keys()) {
                            require(key.lowercase() !in reserved && "{{" !in key) {
                                "模板中不可配置鉴权、地址或不兼容字段"
                            }
                            put(key, expand(value.get(key)))
                        }
                    }
                is JSONArray ->
                    JSONArray().apply {
                        for (i in 0 until value.length()) put(expand(value.get(i)))
                    }
                is String -> {
                    require("{{" !in value.replace(slots, "")) { "占位符格式有误" }
                    slots.replace(value) {
                        params[it.groupValues[1]]
                            ?: throw IllegalArgumentException("未知占位符 ${it.value}")
                    }
                }
                else -> value
            }
        return expand(base) as JSONObject
    }

    override fun render(cue: Cue, voice: String, options: Options): SpeechRequest {
        require(voice.isNotBlank()) { "${cue.role} 还没有选择音色" }
        val line = input(cue, options)
        val language = if (cue.lang == "Spanish") "Spanish (Spain)" else cue.lang
        val params =
            mapOf(
                "input" to line,
                "voice_id" to voice,
                "language" to language,
                "role" to cue.role,
                "mood" to moods[cue.mood],
            )
        val json = template(options.template.ifBlank { DEFAULT }, params)
        return SpeechRequest(json, line.codePointCount(0, line.length), json.toString().digest())
    }

    override fun streaming(base: SpeechRequest, texts: List<String>): SpeechRequest {
        val body = JSONObject(base.body.toString())
        val input = buildString {
            texts.forEachIndexed { i, s ->
                append(s)
                if (i < texts.lastIndex && !s.endsWith("s]")) append("[pause 0.3s]")
            }
        }
        body.remove("sample_rate")
        body.remove("delivery_method")
        body.remove("async")
        body
            .put("response_format", "pcm")
            .put("stream", true)
            .put("stream_format", "sse")
            .put("input", input)
        return SpeechRequest(body, input.codePointCount(0, input.length), body.toString().digest())
    }

    override fun preview(raw: String) =
        render(Cue(1, "“我们走吧。”", "林夏", 8, 3), "示例音色", Options(template = raw)).body.toString(2)

    override suspend fun voices(api: Cloud, options: Options) = api.voices(options.moss)

    override suspend fun synthesize(
        api: Cloud,
        request: SpeechRequest,
        options: Options,
        gate: RequestGate?,
    ) = api.audio(request.body, options.moss, gate, options.ttsTimeoutSeconds)
}
