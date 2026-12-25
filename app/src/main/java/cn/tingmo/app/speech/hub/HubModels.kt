package cn.tingmo.app

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * The model catalogue is usable even if the LAN server has no instances. The runtime server is
 * never allowed to introduce arbitrary path/transport fields.
 */
internal enum class HubRef {
    NONE,
    OPTIONAL,
    REQUIRED,
}

internal class HubField(
    val hint: String,
    val initial: Any? = null,
    private val normalize: (Any) -> Any?,
) {
    fun parse(key: String, value: Any) = requireNotNull(normalize(value)) { "$key 需要填写$hint" }
}

private fun integer(min: Int, max: Int, initial: Int) =
    HubField("整数 $min–$max", initial) { value ->
        (value as? Number)?.toDouble()?.takeIf { it >= min && it <= max && it % 1 == 0.0 }?.toInt()
    }

private fun decimal(min: Double, max: Double, initial: Double) =
    HubField("数值 $min–$max", initial) { value ->
        (value as? Number)?.toDouble()?.takeIf { it in min..max }
    }

private fun flag(initial: Boolean) = HubField("true 或 false", initial) { it as? Boolean }

private fun choice(values: List<String>, initial: String? = null) =
    HubField(values.joinToString(" / "), initial) {
        (it as? String)?.takeIf(values::contains)
    }

private fun words(max: Int) =
    HubField("文本，至多 $max 字") {
        (it as? String)?.trim()?.takeIf { value ->
            value.isNotBlank() && value.length <= max && value.none(Char::isISOControl)
        }
    }

private val vector =
    HubField("8 项 0–1 数值数组，依次为喜、怒、哀、惧、反感、低落、惊讶、自然") { value ->
        if (value !is JSONArray || value.length() != 8) null
        else
            JSONArray().also { array ->
                repeat(8) {
                    val n = (value.opt(it) as? Number)?.toDouble()
                    require(n != null && n in 0.0..1.0) { "emotion_vector 需填写 8 个 0–1 数值" }
                    array.put(n)
                }
            }
    }

class HubModel
internal constructor(
    val id: String,
    val label: String,
    val hint: String,
    val task: String = "tts",
    val output: String = "audio",
    private val reference: HubRef = HubRef.NONE,
    val needsTranscript: Boolean = false,
    val acceptsTranscript: Boolean = needsTranscript,
    val allowsPrompt: Boolean = false,
    val hasSeed: Boolean = false,
    val voices: List<String> = emptyList(),
    val defaultVoice: String = voices.firstOrNull().orEmpty(),
    val languages: List<String> = emptyList(),
    val defaultLanguage: String = languages.firstOrNull().orEmpty(),
    val defaultGuidance: Double = 1.0,
    val maxGuidance: Double = 0.0,
    private val fields: Map<String, HubField> = emptyMap(),
) {
    val tts
        get() = task == "tts" || task == "vdes"

    val acceptsEmotionRef
        get() = id == "index_tts2" || id == "index_tts2_5"

    val needsRef
        get() = reference == HubRef.REQUIRED

    val acceptsRef
        get() = reference != HubRef.NONE

    val canPin
        get() = tts && acceptsRef && !needsRef && allowsPrompt

    val hasGuidance
        get() = maxGuidance > 0

    val japaneseCaption
        get() = id == "irodori_tts"

    val presetStyle
        get() = allowsPrompt && voices.isNotEmpty()

    val defaultNarration
        get() =
            when {
                japaneseCaption -> "落ち着いた温かみのある語り口で、言葉を明瞭に、自然な間を取りながら読み上げる。"
                presetStyle -> "语速适中，吐字清晰，叙述从容，句尾留出自然的停顿。"
                else -> HubSettings.DEFAULT_NARRATION
            }

    val sample
        get() =
            when (id) {
                "irodori_tts" -> "朝の川辺に、やわらかな霧が広がっています。"
                "supertonic" -> "In the early morning, a light mist hangs over the river."
                else -> BREEZE_SAMPLE
            }

    // A language override is convenient for novels whose language detection is
    // disabled. The request mapper relocates it to the correct top-level key.
    private val editable =
        if (tts && languages.size > 1) fields + ("language" to choice(languages)) else fields
    val extraKeys = editable.keys.toList()
    val extraHint =
        editable.entries.joinToString("\n") { (key, field) ->
            key + " · " + field.hint + (field.initial?.let { "（默认 $it）" } ?: "")
        }

    fun validateExtra(extra: String): JSONObject {
        if (extra.isBlank()) return JSONObject()
        val source = extra.trim()
        val obj =
            try {
                // Bound depth before parsing. The only permitted array is an Index
                // emotion vector. No paths, objects, credentials or URLs are options.
                require(
                    source.length <= 1200 &&
                        source.startsWith('{') &&
                        source.endsWith('}') &&
                        source.count { it == '{' } == 1 &&
                        source.count { it == '[' } <= 1
                )
                val tokener = JSONTokener(source)
                val value = tokener.nextValue() as JSONObject
                require(tokener.nextClean().code == 0)
                value
            } catch (_: Exception) {
                error("附加参数请填写单层 JSON 对象，最多 1200 字")
            }
        val result = JSONObject()
        for (key in obj.keys().asSequence().sorted()) {
            val field = requireNotNull(editable[key]) { "$label 不支持附加参数 " + key.take(48) }
            result.put(key, field.parse(key, obj.get(key)))
        }
        require(!result.has("emotion_vector") || !result.has("emotion_text")) { "情绪向量和情绪文本只能选一种" }
        return result
    }

    fun options(extra: String): JSONObject {
        val overrides = validateExtra(extra)
        val result = JSONObject()
        // Keep Breeze's existing sparse options for compatibility with saved jobs.
        if (id != BREEZE_MODEL)
            fields.forEach { (name, field) -> field.initial?.let { result.put(name, it) } }
        for (key in overrides.keys()) result.put(key, overrides.get(key))
        return result
    }
}

object HubModels {
    private val qwenLanguages =
        listOf(
            "Auto",
            "chinese",
            "english",
            "japanese",
            "korean",
            "french",
            "german",
            "italian",
            "portuguese",
            "russian",
            "spanish",
        )
    private val qwenSampling =
        mapOf(
            "temperature" to decimal(.1, 2.0, .9),
            "top_k" to integer(0, 200, 50),
            "top_p" to decimal(0.0, 1.0, 1.0),
            "repetition_penalty" to decimal(1.0, 2.0, 1.05),
            "text_chunk_size" to integer(1, 65536, 8192),
            "max_tokens" to integer(1, 65536, 8192),
        )
    private val indexOptions =
        mapOf(
            "emotion_alpha" to decimal(0.0, 1.0, 1.0),
            "temperature" to decimal(.1, 2.0, .8),
            "top_p" to decimal(0.0, 1.0, .8),
            "top_k" to integer(0, 100, 30),
            "repetition_penalty" to decimal(1.0, 20.0, 10.0),
            "max_tokens" to integer(50, 8192, 1500),
            "interval_silence_ms" to integer(0, 5000, 200),
            "emotion_vector" to vector,
            "emotion_text" to words(300),
        )

    private fun mossOptions(tokens: Int) =
        mapOf(
            "temperature" to decimal(.1, 3.0, 1.7),
            "top_p" to decimal(0.0, 1.0, .8),
            "top_k" to integer(0, 200, 25),
            "max_tokens" to integer(50, 8192, tokens),
        )

    private fun steps(count: Int) = "num_inference_steps" to integer(1, 100, count)

    val speech =
        listOf(
            HubModel(
                BREEZE_MODEL,
                "BreezeTTS 2",
                "按文字描述选声。克隆音色需参考音和逐字原文。",
                reference = HubRef.OPTIONAL,
                needsTranscript = true,
                allowsPrompt = true,
                hasSeed = true,
                maxGuidance = 10.0,
                fields =
                    mapOf(
                        "text_chunk_size" to integer(1, 65536, 600),
                        "text_chunk_mode" to
                            choice(
                                listOf("default", "tag_aware", "japanese", "endline"),
                                "default",
                            ),
                        "max_tokens" to integer(1, 65536, 1500),
                        "temperature" to decimal(0.0, 10.0, .9),
                        "depth_temperature" to decimal(0.0, 10.0, .9),
                        "top_k" to integer(0, Int.MAX_VALUE, 50),
                        "top_p" to decimal(0.0, 1.0, 1.0),
                    ),
            ),
            HubModel(
                "index_tts2",
                "Index TTS 2",
                "需要参考音。可通过情绪文本或向量调节表达。",
                reference = HubRef.REQUIRED,
                hasSeed = true,
                languages = listOf("auto", "zh", "en"),
                fields = indexOptions,
            ),
            HubModel(
                "index_tts2_5",
                "Index TTS 2.5",
                "需要参考音。支持情绪、语速和多语种选项。",
                reference = HubRef.REQUIRED,
                hasSeed = true,
                fields =
                    indexOptions +
                        mapOf(
                            "duration_factor" to decimal(.5, 2.0, 1.0),
                            "lang" to choice(listOf("auto", "zh", "en", "ja", "es", "ar")),
                        ),
            ),
            HubModel(
                "miotts",
                "MioTTS",
                "需要参考音，无需填写原文。",
                reference = HubRef.REQUIRED,
                fields =
                    mapOf(
                        "max_tokens" to integer(50, 4096, 700),
                        "temperature" to decimal(.1, 2.0, .8),
                        "top_k" to integer(0, 200, 50),
                        "top_p" to decimal(0.0, 1.0, 1.0),
                    ),
            ),
            HubModel(
                "irodori_tts",
                "Irodori TTS",
                "仅日语。支持声音描述和可选参考音。",
                reference = HubRef.OPTIONAL,
                allowsPrompt = true,
                languages = listOf("ja"),
                fields = mapOf("num_inference_steps" to integer(1, 200, 40)),
            ),
            HubModel(
                "moss_tts_local",
                "MOSS TTS Local",
                "可选参考音及原文。使用本地 Hub，无需 MOSS 密钥。",
                reference = HubRef.OPTIONAL,
                acceptsTranscript = true,
                fields = mossOptions(4096),
            ),
            HubModel(
                "moss_tts_nano",
                "MOSS TTS Nano",
                "可选参考音及原文。长句可提高 max_tokens。",
                reference = HubRef.OPTIONAL,
                acceptsTranscript = true,
                fields = mossOptions(300),
            ),
            HubModel(
                "omnivoice",
                "OmniVoice",
                "支持声音指令。克隆音色需参考音和逐字原文。",
                reference = HubRef.OPTIONAL,
                needsTranscript = true,
                allowsPrompt = true,
                defaultGuidance = 2.0,
                maxGuidance = 20.0,
                fields = mapOf(steps(32), "speed" to decimal(.5, 2.0, 1.0)),
            ),
            HubModel(
                "vibevoice",
                "VibeVoice 1.5B",
                "每段使用一个说话人，未选参考音时用模型默认声音。",
                reference = HubRef.OPTIONAL,
                hasSeed = true,
                defaultGuidance = 1.3,
                maxGuidance = 5.0,
                fields =
                    mapOf(
                        steps(10),
                        "max_length_times" to decimal(.1, 10.0, 2.0),
                        "temperature" to decimal(.05, 2.0, 1.0),
                        "top_p" to decimal(.05, 1.0, 1.0),
                        "do_sample" to flag(false),
                    ),
            ),
            HubModel(
                "qwen3_tts_base",
                "Qwen3 TTS Base",
                "需要参考音，建议选取约 3 秒的清晰录音。",
                reference = HubRef.REQUIRED,
                acceptsTranscript = true,
                languages = qwenLanguages,
                fields = qwenSampling,
            ),
            HubModel(
                "qwen3_tts_customvoice",
                "Qwen3 TTS CustomVoice",
                "可选内置音色，并用指令调整说话风格。",
                allowsPrompt = true,
                languages = qwenLanguages,
                fields = qwenSampling,
                voices =
                    listOf(
                        "Aiden",
                        "Dylan",
                        "Eric",
                        "Ono_anna",
                        "Ryan",
                        "Serena",
                        "Sohee",
                        "Uncle_fu",
                        "Vivian",
                    ),
                defaultVoice = "Vivian",
            ),
            HubModel(
                "qwen3_tts_voicedesign",
                "Qwen3 TTS VoiceDesign",
                "根据声音描述合成，需填写描述。",
                task = "vdes",
                allowsPrompt = true,
                hasSeed = true,
                languages = qwenLanguages,
                fields = qwenSampling + ("do_sample" to flag(true)),
            ),
            HubModel(
                "supertonic",
                "Supertonic",
                "提供 10 个内置音色。支持英、韩、西、葡、法语。",
                voices = listOf("M1", "M2", "M3", "M4", "M5", "F1", "F2", "F3", "F4", "F5"),
                languages = listOf("en", "ko", "es", "pt", "fr"),
                fields = mapOf(steps(8), "speaking_rate" to decimal(.5, 2.0, 1.05)),
            ),
            HubModel("vevo2", "Vevo 2", "朗读使用零样本语音合成，需要参考音。", reference = HubRef.REQUIRED),
            HubModel(
                "voxcpm2",
                "VoxCPM2",
                "支持参考音，可附逐字原文。",
                reference = HubRef.OPTIONAL,
                acceptsTranscript = true,
                defaultGuidance = 2.0,
                maxGuidance = 20.0,
                fields =
                    mapOf(
                        "temperature" to decimal(.1, 2.0, 1.0),
                        "max_tokens" to integer(50, 8192, 4096),
                        steps(10),
                        "retry_badcase" to flag(true),
                    ),
            ),
        )

    val all =
        speech +
            listOf(
                HubModel("citrinet_asr", "Citrinet ASR", "将音频转写为文字。", "asr", "text"),
                HubModel(
                    "higgs_audio_stt",
                    "Higgs Audio STT",
                    "支持自动识别和指定语种。",
                    "asr",
                    "text",
                    languages = listOf("auto", "en", "zh", "ja", "ko"),
                    defaultLanguage = "en",
                    fields = mapOf("max_new_tokens" to integer(16, 8192, 1024)),
                ),
                HubModel(
                    "hviske_asr",
                    "Hviske ASR",
                    "用于丹麦语录音。",
                    "asr",
                    "text",
                    languages = listOf("da"),
                    fields =
                        mapOf(
                            "temperature" to decimal(0.0, 2.0, 1.0),
                            "top_p" to decimal(0.0, 1.0, 1.0),
                            "top_k" to integer(0, 200, 50),
                            "num_beams" to integer(1, 8, 1),
                        ),
                ),
                HubModel(
                    "nemotron_asr",
                    "Nemotron ASR",
                    "可自动识别或指定英语、丹麦语。",
                    "asr",
                    "text",
                    languages = listOf("auto", "en-US", "da-DK"),
                    fields = mapOf("max_tokens" to integer(16, 8192, 1024)),
                ),
                HubModel(
                    "qwen3_asr",
                    "Qwen3 ASR",
                    "音频转写，可补充上下文。",
                    "asr",
                    "text",
                    languages = listOf("auto", "zh", "en", "ja", "ko", "yue"),
                    fields = mapOf("max_new_tokens" to integer(16, 4096, 512)),
                ),
                HubModel(
                    "vibevoice_asr",
                    "VibeVoice ASR",
                    "长音频转写与说话人分段。",
                    "asr",
                    "text",
                    fields = mapOf("max_new_tokens" to integer(1024, 65536, 32768)),
                ),
                HubModel(
                    "qwen3_forced_aligner",
                    "Qwen3 强制对齐",
                    "根据音频和逐字原文计算时间戳。",
                    "align",
                    "json",
                    languages = listOf("zh", "en", "ja", "ko", "yue"),
                ),
                HubModel("htdemucs", "HTDemucs", "从输入音频分离多条音轨。", "sep", "stems"),
                HubModel("mel_band_roformer", "Mel-Band RoFormer", "从输入音频分离人声与伴奏。", "sep", "stems"),
                HubModel(
                    "miocodec",
                    "MioCodec",
                    "按参考音转换录音音色。",
                    "vc",
                    "audio",
                    reference = HubRef.REQUIRED,
                ),
                HubModel(
                    "stable_audio",
                    "Stable Audio",
                    "根据提示词生成音频。",
                    "gen",
                    "audio",
                    fields =
                        mapOf(
                            "duration_seconds" to integer(1, 190, 120),
                            steps(8),
                            "guidance_scale" to decimal(0.0, 20.0, 1.0),
                            "negative_prompt" to words(600),
                        ),
                ),
            )
    private val byId = all.associateBy(HubModel::id)

    fun get(id: String): HubModel = requireNotNull(byId[id]) { "听墨暂不支持该 Hub 模型" }
}
