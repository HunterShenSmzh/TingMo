package cn.tingmo.app

import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal const val MIMO_ENDPOINT = "https://api.xiaomimimo.com/v1/chat/completions"
internal val mimoTextModels = linkedMapOf(
    "mimo-v2.6-flash" to Triple("1", "0.02", "2"),
    "mimo-v2.6-pro" to Triple("3", "0.025", "6"),
    "mimo-v2.6-pro-ultraspeed" to Triple("30", "0.25", "60"),
)

enum class MiMoMode(val id: String, val label: String) {
    PRESET("mimo-v2.5-tts", "预置音色"),
    DESIGN("mimo-v2.5-tts-voicedesign", "声音设计"),
    CLONE("mimo-v2.5-tts-voiceclone", "参考音克隆"),
}

// The default voice is an alias of one of these voices, not an extra speaker.
private data class MiMoPreset(val gender: String, val language: String)

private val mimoPresets = mapOf(
    "冰糖" to MiMoPreset("female", "Chinese"),
    "苏打" to MiMoPreset("male", "Chinese"),
    "茉莉" to MiMoPreset("female", "Chinese"),
    "白桦" to MiMoPreset("male", "Chinese"),
    "Mia" to MiMoPreset("female", "English"),
    "Milo" to MiMoPreset("male", "English"),
    "Chloe" to MiMoPreset("female", "English"),
    "Dean" to MiMoPreset("male", "English"),
)
internal val mimoVoices = mimoPresets.keys.toList()
internal val mimoScopes by lazy {
    MiMoMode.entries.associate { MiMoSettings(mode = it).profile.scope to "小米 MiMo · ${it.label}" }
}

data class MiMoSettings(
    val key: String = "",
    val mode: MiMoMode = MiMoMode.PRESET,
    val voice: String = "冰糖",
    val direction: String = "",
    val textModel: String = "mimo-v2.6-flash",
) {
    internal val chat get(): ChatEndpoint {
        val (input, cached, output) = mimoTextModels.getValue(textModel)
        return ChatEndpoint(ApiAccess(MIMO_ENDPOINT, key), textModel, modernLimit = true,
            input = input, cached = cached, output = output)
    }

    internal fun validate(requireKey: Boolean = false) {
        require(textModel in mimoTextModels) { "请重新选择 MiMo 文字模型" }
        require(!requireKey || key.isNotBlank()) { "请先填写小米 MiMo API Key" }
        require(key.length <= 4096 && key.all { it.code in 33..126 }) { "请只填写 MiMo API Key，不含 Bearer 和空格" }
        require(voice in mimoVoices) { "请选择 MiMo 预置音色" }
        require(direction.length <= 1200) { "MiMo 风格说明最多 1200 字" }
    }

    internal val profile: CustomTts by lazy {
        val audio = when (mode) {
            MiMoMode.PRESET -> """{"format":"wav","voice":"{{voice}}"}"""
            MiMoMode.DESIGN -> """{"format":"wav","optimize_text_preview":false}"""
            MiMoMode.CLONE -> """{"format":"wav","voice":"data:audio/wav;base64,{{reference_audio}}"}"""
        }
        val user = if (mode == MiMoMode.DESIGN) "{{prompt}}" else "{{prompt}} {{mood}}"
        CustomTts(
            access = ApiAccess(MIMO_ENDPOINT, key),
            model = mode.id,
            voice = if (mode == MiMoMode.PRESET) voice else "",
            voicePool = if (mode == MiMoMode.PRESET) mimoVoices.joinToString("\n") else "",
            prompt = direction.ifBlank {
                if (mode == MiMoMode.DESIGN) "有声书旁白，温润沉稳，发音清晰，语速适中。" else "自然朗读，吐字清楚。"
            },
            template = """{"model":"{{model}}","messages":[{"role":"user","content":"$user"},{"role":"assistant","content":"{{input}}"}],"audio":$audio,"stream":false}""",
            response = "choices.0.message.audio.data",
            price = "0",
        )
    }

    internal fun encode() = JSONObject().put("mode", mode.name).put("voice", voice).put("direction", direction)
        .put("textModel", textModel)
    override fun toString() = "MiMoSettings(mode=$mode, configured=${key.isNotBlank()})"

    companion object {
        internal fun decode(data: JSONObject, key: String) = MiMoSettings(
            key, MiMoMode.valueOf(data.getString("mode")), data.getString("voice"), data.optString("direction"),
            data.optString("textModel", "mimo-v2.6-flash")
        ).also { it.validate() }
    }
}

/** MiMo uses fixed Chat Completions templates. No private voice is registered with the provider. */
object MiMoSpeech : SpeechProvider by CustomSpeech {
    override fun render(cue: Cue, voice: String, options: Options): SpeechRequest {
        val request = CustomSpeech.render(cue, voice, options)
        val payload = request.body
        val audio = payload.getJSONObject("audio")
        if (options.mimo.mode == MiMoMode.PRESET) {
            require(audio.optString("voice") in mimoVoices) { "请为角色选择可用的 MiMo 预置音色" }
        }
        if (options.mimo.mode == MiMoMode.DESIGN) {
            require(payload.getJSONArray("messages").getJSONObject(0).getString("content").isNotBlank()) {
                "MiMo 声音设计需要非空的音色描述"
            }
        }
        return request
    }
}

// Only an explicit length stop permits sending smaller pieces. Never retry a rejection,
// an ambiguous network failure or a malformed response as if it were a long sentence.
internal suspend fun mimoAudio(
    payload: JSONObject,
    gate: RequestGate?,
    send: suspend (JSONObject) -> ByteArray,
): ByteArray {
    val messages = payload.getJSONArray("messages")
    val source = messages.getJSONObject(1).getString("content")
    suspend fun render(text: String, depth: Int): ByteArray {
        currentCoroutineContext().ensureActive()
        val body = if (depth == 0) payload else {
            gate?.await()
            // The reference can be large. Reuse the immutable audio object and style.
            JSONObject().apply {
                for (key in payload.keys()) if (key != "messages") put(key, payload.get(key))
                put("messages", JSONArray().put(messages.getJSONObject(0))
                    .put(JSONObject().put("role", "assistant").put("content", text)))
            }
        }
        val bytes = send(body)
        val result = try {
            parseEngineObject(bytes.decodeToString(), 24)
        } catch (_: Exception) {
            error("MiMo 返回格式异常，未保存本句音频")
        }
        val failure = result.optJSONObject("error")
        if (failure != null) {
            // Do not display server text. It may echo credentials or book contents.
            val code = failure.optString("code").ifEmpty { failure.optString("type") }
            error(when (code.lowercase()) {
                "401", "403", "invalid_api_key", "authentication_error" -> "MiMo 鉴权失败，请检查密钥和模型权限"
                "429", "insufficient_quota", "rate_limit_exceeded" -> "MiMo 已限流或额度不足"
                "content_filter" -> "MiMo 内容审核未通过，请检查本句和音色描述"
                else -> "MiMo 服务返回错误，未保存本句音频"
            })
        }
        val choice = result.optJSONArray("choices")?.optJSONObject(0)
            ?: error("MiMo 未返回合成结果，请检查模型权限和服务状态")
        when (choice.optString("finish_reason", "stop").trim().lowercase()) {
            "stop" -> Unit
            "length" -> {
                val split = if (depth < 3) mimoBoundary(text) else null
                if (split == null) error("MiMo 达到生成长度上限，未保存残缺音频，请缩短本句后重试")
                val left = hubPcm(render(text.substring(0, split), depth + 1))
                val right = hubPcm(render(text.substring(split), depth + 1))
                require(left.bytes.size + right.bytes.size <= 8 * 1024 * 1024 - 44) {
                    "MiMo 单句音频超过 8 MB，请缩短本句"
                }
                return Pcm(left.rate, left.bytes + right.bytes, -1).wav()
            }
            "content_filter" -> error("MiMo 内容审核未通过，请检查本句和音色描述")
            else -> error("MiMo 提前结束合成，未保存本句音频")
        }
        val encoded = choice.optJSONObject("message")?.optJSONObject("audio")?.optString("data")
        require(!encoded.isNullOrBlank()) { "MiMo 未返回音频数据，请检查本句和音色设置" }
        return try {
            val wav = Base64.getDecoder().decode(encoded.substringAfter(";base64,").replace("\n", "").replace("\r", ""))
            require(wav.size in 12..8 * 1024 * 1024)
            validateHubWave(wav)
            wav
        } catch (_: IllegalArgumentException) {
            error("MiMo 返回的 WAV 音频无效，未保存本句音频")
        }
    }
    return render(source, 0)
}

private fun mimoBoundary(text: String): Int? {
    if (text.length < 16) return null
    val middle = text.length / 2
    val margin = text.length / 4
    val start = maxOf(margin, text.indexOfFirst(Char::isLetterOrDigit) + 1)
    val end = minOf(text.length - margin, text.indexOfLast(Char::isLetterOrDigit))
    return (start..end).asSequence()
        .filter { !text[it].isLowSurrogate() && text[it] !in "，。！？；：、,.!?;:」』”" }
        .minByOrNull { i ->
            val cost = when (text[i - 1]) {
                in "。！？；.!?;" -> 0
                in "，、：,: \n" -> 1
                else -> 2
            }
            cost * text.length + kotlin.math.abs(middle - i)
        }
}

internal fun MiMoSettings.pickVoice(a: Actor, language: String, available: List<String>): String? {
    if (a.name == NARRATOR && voice in available) return voice
    val preferred = if (language == "English") "English" else "Chinese"
    return available.filter { it in mimoPresets }.maxByOrNull { id ->
        val preset = mimoPresets.getValue(id)
        (if (preset.gender == a.gender) 4 else 0) + (if (preset.language == preferred) 2 else 0) +
            (if (id != voice) 1 else 0)
    }
}
