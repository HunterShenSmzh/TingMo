package cn.tingmo.app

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

internal fun MiMoSettings.pickVoice(a: Actor, language: String, available: List<String>): String? {
    if (a.name == NARRATOR && voice in available) return voice
    val preferred = if (language == "English") "English" else "Chinese"
    return available.filter { it in mimoPresets }.maxByOrNull { id ->
        val preset = mimoPresets.getValue(id)
        (if (preset.gender == a.gender) 4 else 0) + (if (preset.language == preferred) 2 else 0) +
            (if (id != voice) 1 else 0)
    }
}
