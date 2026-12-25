package cn.tingmo.app

import org.json.JSONObject

/**
 * Produces the Hub's task.request only. Credentials, destination, instance and uploaded paths never
 * come from the model's user-editable options.
 */
object HubRequests {
    private const val VIBE_PREFIX = "Speaker 1: "
    private val iso =
        mapOf(
            "chinese" to "zh",
            "english" to "en",
            "japanese" to "ja",
            "korean" to "ko",
            "french" to "fr",
            "german" to "de",
            "italian" to "it",
            "portuguese" to "pt",
            "russian" to "ru",
            "spanish" to "es",
            "arabic" to "ar",
        )

    internal fun languageCode(value: String, choices: List<String>, fallback: String): String {
        val raw = value.lowercase()
        val code = iso[raw] ?: raw
        return choices.firstOrNull { it.equals(raw, true) || (iso[it] ?: it) == code } ?: fallback
    }

    private fun encodedText(model: HubModel, text: String): String {
        require(model.tts) { "该模型不支持朗读" }
        require(text.isNotBlank()) { "请输入朗读文本" }
        // VibeVoice parses each line as a new speaker. A book take belongs to
        // exactly one role, regardless of line breaks in the source.
        return if (model.id == "vibevoice") VIBE_PREFIX + text.replace('\r', ' ').replace('\n', ' ')
        else text
    }

    fun plainText(model: HubModel, body: JSONObject): String {
        val text = body.getString("text")
        return if (model.id == "vibevoice") text.removePrefix(VIBE_PREFIX) else text
    }

    fun replaceText(model: HubModel, body: JSONObject, text: String): JSONObject =
        JSONObject(body.toString()).put("text", encodedText(model, text))

    fun speech(
        model: HubModel,
        text: String,
        direction: String,
        seed: Int,
        guidance: Double,
        extra: String,
        speaker: String,
        language: String,
        mood: Int = 0,
    ): JSONObject {
        val body = JSONObject().put("text", encodedText(model, text))
        val options = model.options(extra)
        if (model.languages.isNotEmpty()) {
            val override = options.remove("language") as? String
            body.put(
                "language",
                override ?: languageCode(language, model.languages, model.defaultLanguage),
            )
        }
        if (model.hasSeed) {
            require(seed >= 0) { "种子不能是负数" }
            if (model.id == "qwen3_tts_voicedesign") body.put("seed", seed)
            else options.put("seed", seed)
        }
        if (model.hasGuidance) {
            require(guidance in 0.0..model.maxGuidance) { "贴合强度需在 0–${model.maxGuidance} 之间" }
            options.put("guidance_scale", guidance)
        }
        if (model.voices.isNotEmpty()) {
            val preset = speaker.trim().ifEmpty { model.defaultVoice }
            require(preset in model.voices) { "请选择 ${model.label} 的内置音色" }
            body.put(if (model.id == "supertonic") "voice_id" else "speaker", preset)
        }
        when (model.id) {
            BREEZE_MODEL -> {
                // Preserve the original ordering used in the Breeze cache key.
                val legacy =
                    JSONObject()
                        .put("instruction", direction)
                        .put("seed", seed)
                        .put("guidance_scale", guidance)
                for (k in options.keys()) legacy.put(k, options.get(k))
                return body.put("options", legacy)
            }
            "irodori_tts" -> if (direction.isNotBlank()) options.put("caption", direction.trim())
            "omnivoice",
            "qwen3_tts_customvoice",
            "qwen3_tts_voicedesign" -> {
                require(model.id != "qwen3_tts_voicedesign" || direction.isNotBlank()) { "请填写音色描述" }
                if (direction.isNotBlank()) body.put("instruct", direction.trim())
            }
            "index_tts2",
            "index_tts2_5" -> {
                if (model.id == "index_tts2_5" && !options.has("lang")) {
                    options.put(
                        "lang",
                        languageCode(
                            language,
                            listOf("auto", "zh", "en", "ja", "es", "ar"),
                            "auto",
                        ),
                    )
                }
                when {
                    options.has("emotion_vector") -> options.put("use_random_emotion", false)
                    options.has("emotion_text") -> options.put("use_emotion_text", true)
                    mood in 1..moods.lastIndex ->
                        options.put("use_emotion_text", true).put("emotion_text", moods[mood])
                }
            }
            "vevo2" -> body.put("task_route", "zero_shot_tts")
        }
        return body.put("options", options)
    }

    /**
     * Only use a path obtained from /audio/upload or /voices on this Hub. Return a detached copy so
     * task/cache data never acquires a server-side filename.
     */
    fun attach(model: HubModel, body: JSONObject, path: String, transcript: String): JSONObject {
        require(model.tts && model.acceptsRef) { "该模型不支持参考音" }
        val normalized = path.replace('\\', '/')
        val windowsDrive =
            normalized.length >= 3 && normalized[0].isLetter() && normalized.startsWith(":/", 1)
        val localPart = if (windowsDrive) normalized.drop(2) else normalized
        require(
            path.isNotBlank() &&
                path == path.trim() &&
                path.length <= 2048 &&
                path.none(Char::isISOControl) &&
                !localPart.startsWith("//") &&
                ':' !in localPart &&
                ".." !in localPart.split('/')
        ) {
            "Hub 返回的参考音路径无效"
        }
        val copy = JSONObject(body.toString())
        if (model.id == "vibevoice") {
            require(',' !in path) { "VibeVoice 的单人参考音路径不能包含逗号" }
            copy.getJSONObject("options").put("voice_samples", path)
        } else copy.put("voice_ref", path)
        val words = transcript.trim()
        require(!model.needsTranscript || words.isNotBlank()) { "请填写参考音逐字原文" }
        if (model.acceptsTranscript && words.isNotEmpty()) copy.put("reference_text", words)
        return copy
    }
}
