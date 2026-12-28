package cn.tingmo.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject

/** The transport supplies uploaded paths. Edited options are model-specific. */
data class HubSettings(
    val address: String = "",
    val instance: String = "",
    val narration: String = DEFAULT_NARRATION,
    val seed: Int = 0,
    val guidance: Double = 1.0,
    val extra: String = "",
    val pin: Boolean = true,
    val describe: Boolean = false,
    val reference: String = "",
    val modelId: String = BREEZE_MODEL,
    val speaker: String = "",
    val profiles: String = "",
    val emotionRef: String = "",
) {
    val model
        get() = HubModels.get(modelId)

    internal fun validate() {
        hubEndpoint(address)
        require(model.tts && instance.length <= 128 && instance.none(Char::isISOControl)) {
            "请检查模型或实例名称"
        }
        require(
            (!model.allowsPrompt || narration.isNotBlank()) &&
                narration.length <= 600 &&
                seed >= 0 &&
                (!model.hasGuidance || guidance in 0.0..model.maxGuidance)
        ) {
            "请检查声音描述、种子和引导强度"
        }
        require(reference.isEmpty() || reference.matches(Regex("[a-f0-9]{64}")))
        require(speaker.isEmpty() || speaker in model.voices) { "请选择当前模型的预设音色" }
        validateEmotion(model.validateExtra(extra))
    }

    internal fun validateEmotion(opts: JSONObject) {
        if (emotionRef.isBlank()) return
        require(model.acceptsEmotionRef && emotionRef.matches(Regex("[a-f0-9]{64}"))) { "情绪参考音无效" }
        require(!opts.has("emotion_text") && !opts.has("emotion_vector")) { "情绪参考音与情绪文本、向量只能选一种" }
    }

    internal fun options(direction: String, voiceSeed: Int) =
        HubRequests.speech(
                model,
                model.sample,
                direction,
                voiceSeed,
                guidance,
                extra,
                speaker,
                "Chinese",
            )
            .optJSONObject("options") ?: JSONObject()

    internal fun solo() =
        HubVoice(
            narration.trim().ifEmpty { model.defaultNarration },
            seed,
            pin && model.canPin,
            reference,
            speaker.ifEmpty { model.defaultVoice },
        )

    companion object {
        const val DEFAULT_NARRATION = "标准普通话，沉稳温润的成年男声，叙事自然，吐字清晰，语速适中。"
    }
}

internal data class HubVoice(
    val prompt: String,
    val seed: Int,
    val pin: Boolean,
    val ref: String = "",
    val speaker: String = "",
    // Empty for a manual binding, including those saved by earlier versions.
    val sourceId: String = "",
    val sampleLanguage: String = "",
) {
    init {
        require(prompt.isNotBlank() && prompt.length <= 1000 && seed >= 0) { "请检查 Hub 音色描述" }
        require(ref.isEmpty() || ref.matches(Regex("[a-f0-9]{64}"))) { "参考音编号无效" }
        require(sourceId.length <= 256 && "://" !in sourceId && sourceId.none(Char::isISOControl))
        require(sampleLanguage.isBlank() || sampleLanguage in languages)
    }

    fun withSampleLanguage(model: HubModel, language: String) =
        if (pin && ref.isEmpty() && !model.japaneseCaption && language in languages && language != "Chinese")
            copy(sampleLanguage = language) else this

    fun encode(): String =
        JSONObject()
            .put("prompt", prompt)
            .put("seed", seed)
            .put("pin", pin)
            .put("ref", ref)
            .apply { if (speaker.isNotEmpty()) put("speaker", speaker) }
            .apply { if (sourceId.isNotEmpty()) put("sourceId", sourceId) }
            .apply { if (sampleLanguage.isNotEmpty()) put("sampleLanguage", sampleLanguage) }
            .toString()

    companion object {
        fun decode(raw: String): HubVoice {
            val o = JSONObject(raw)
            return HubVoice(
                o.getString("prompt"),
                o.getInt("seed"),
                o.getBoolean("pin"),
                o.optString("ref"),
                o.optString("speaker"),
                o.optString("sourceId"),
                o.optString("sampleLanguage"),
            )
        }

        fun forActor(
            a: Actor, settings: HubSettings, suggestion: String? = null, used: Set<String> = emptySet(),
        ): HubVoice {
            a.hubBinding(settings.modelId)
                .takeIf { it.isNotBlank() }
                ?.let {
                    return decode(it)
                }
            if (a.name == NARRATOR) return settings.solo()
            val model = settings.model
            val choices = model.voices
            val assigned =
                if (choices.isEmpty()) ""
                else {
                    val fitting =
                        choices
                            .filter { v ->
                                when (model.id) {
                                    "supertonic" ->
                                        v.startsWith(if (a.gender == "female") "F" else "M", true)
                                    "qwen3_tts_customvoice" ->
                                        (v.lowercase() in
                                            setOf("vivian", "serena", "ono_anna", "sohee")) ==
                                            (a.gender == "female")
                                    else -> true
                                }
                            }
                            .ifEmpty { choices }
                    val available = fitting.filterNot { it in used }
                        .ifEmpty { choices.filterNot { it in used } }.ifEmpty { fitting }
                    available[(a.name.hashCode() and Int.MAX_VALUE) % available.size]
                }
            // Existing MOSS profiles often prescribe a language or a gender. Keep
            // them out of Japanese captions and preset speakers' style directions.
            val prompt =
                suggestion
                    ?: when {
                        model.japaneseCaption -> {
                            val gender =
                                when (a.gender) {
                                    "female" -> "女性"
                                    "male" -> "男性"
                                    else -> ""
                                }
                            val age =
                                when (a.age) {
                                    "child" -> "幼い"
                                    "juvenile" -> "若い"
                                    "elder" -> "年配の"
                                    else -> ""
                                }
                            val profile =
                                if (gender.isEmpty()) (if (age.isEmpty()) "" else age + "声。")
                                else age + gender + "の声。"
                            profile + "会話らしい口調で、抑揚と息継ぎを自然に。"
                        }
                        model.presetStyle -> "口语自然，语速适中，随语境调整轻重音和停连。"
                        else -> a.brief.ifBlank { a.designPrompt() }
                    }
            return HubVoice(
                prompt,
                (settings.seed xor a.name.hashCode()) and Int.MAX_VALUE,
                model.canPin && settings.pin && a.rank <= 2,
                speaker = assigned,
            )
        }
    }
}

// Engines without seed support receive identical requests for roles with the same
// profile. Keep the original direction whenever possible and vary only new collisions.
internal fun HubModel.distinctDirection(
    direction: String, seed: Int, used: (String) -> Boolean,
): String {
    if (hasSeed || !allowsPrompt || presetStyle || !used(direction)) return direction
    val tone = if (japaneseCaption) listOf("明るい", "柔らかい", "落ち着いた", "透明感のある", "深みのある", "少しかすれた")
        else listOf("明亮", "柔和", "沉稳", "清澈", "醇厚", "微哑")
    val pitch = if (japaneseCaption) listOf("少し高め", "中音域", "少し低め")
        else listOf("音调略高", "中等音调", "音调略低")
    val count = tone.size * pitch.size
    repeat(count) { n ->
        val index = (seed % count + n) % count
        val color = tone[index % tone.size]
        val note = pitch[index / tone.size]
        val extra = if (japaneseCaption) "${color}声で、$note。" else "音色$color，$note。"
        val candidate = direction.take(970) + " " + extra
        if (!used(candidate)) return candidate
    }
    return direction
}

internal object HubSpeech : SpeechProvider, StreamingSpeech {
    private val japaneseDelivery =
        listOf(
            "穏やかに",
            "喜びを込めて",
            "怒りを込めて",
            "悲しげに",
            "怯えた様子で",
            "驚いた調子で",
            "ささやくように",
            "緊張した様子で",
            "優しく",
            "問いかけるように",
        )
    override val pcm
        get() = this

    override val alwaysPcm = true

    override fun canMerge(first: SpeechRequest, next: SpeechRequest): Boolean {
        fun withoutText(r: SpeechRequest) =
            JSONObject(r.body.toString()).apply { remove("text") }.toString()
        return first.hubModel == next.hubModel &&
            first.reference == next.reference &&
            withoutText(first) == withoutText(next)
    }

    override suspend fun receive(
        api: Cloud,
        request: SpeechRequest,
        options: Options,
        gate: RequestGate,
        progress: (String) -> Unit,
    ) = checkNotNull(options.hubSession).speak(request, progress)

    override val defaultTemplate = "{}"

    override fun preview(raw: String) =
        HubSettings(extra = raw).options(HubSettings.DEFAULT_NARRATION, 0).toString(2)

    override fun charge(
        characters: Int,
        model: String,
        design: Boolean,
        prices: PriceBook,
        origin: UsageOrigin,
    ) =
        UnitPrice(prices.rates["hub." + model.ifBlank { BREEZE_MODEL }] ?: 0.0, 10000)
            .charge(
                Meter(
                    ServiceKind.TTS,
                    "audio.cpp Hub",
                    (if (model.isBlank() || model == BREEZE_MODEL) "BreezeTTS 2"
                    else HubModels.get(model).label) + if (design) " · 设计" else "",
                    "字符",
                ),
                characters.toLong(),
                origin,
            )

    // The Hub takes plain text. Keep instructions and pronunciation hints out of the spoken words.
    private fun words(c: Cue): SpokenText {
        val spoken = c.speech.ifBlank { c.text }.spokenText()
        require(spoken.text.isNotBlank()) { "第 ${c.id} 句没有可读文字" }
        return spoken
    }

    override fun input(c: Cue, cfg: Options) = words(c).text

    override fun render(cue: Cue, voice: String, options: Options): SpeechRequest {
        val cfg = options.hub
        val v = if (voice == "compare") cfg.solo() else HubVoice.decode(voice)
        v.validateFor(cfg.model, cue.role)
        val spoken = words(cue)
        val text = spoken.text
        val readings =
            if (cfg.model.allowsPrompt && !cfg.model.japaneseCaption && cue.lang == "Chinese")
                (options.pronunciations() +
                        (if (cue.speech.isBlank()) cue.hints.readings else emptyList()))
                    .distinctBy { it.first }
                    .filter { it.first in text }
                    .take(10)
            else emptyList()
        val direction = buildString {
            append(v.prompt)
            if (cfg.model.japaneseCaption) {
                if (cue.mood != 0) append(" " + japaneseDelivery[cue.mood] + "。")
            } else {
                append(if (cue.lang == "English") " 用英语自然朗读。" else " ")
                if (cue.mood != 0) append("用" + moods[cue.mood] + "的语气自然表达。")
            }
            if (readings.isNotEmpty())
                append(readings.joinToString("，", "读音提示，", "。") { it.first + "读作" + it.second })
        }
            .trim()
        val body =
            HubRequests.speech(
                cfg.model,
                text,
                direction,
                v.seed,
                cfg.guidance,
                cfg.extra,
                v.speaker.ifEmpty { cfg.model.defaultVoice },
                cue.lang,
                if (cfg.emotionRef.isEmpty()) cue.mood else 0,
            )
        if (cue.hints.rate != 100 && options.supportsLineRate) {
            val params = body.getJSONObject("options")
            val field = if (cfg.modelId == "index_tts2_5") "duration_factor" else "speed"
            val ratio = cue.hints.rate / 100.0
            val rate = params.optDouble(field, 1.0)
            params.put(
                field,
                (if (field == "speed") rate * ratio else rate / ratio).coerceIn(.5, 2.0),
            )
        }
        if (cfg.emotionRef.isNotEmpty()) cfg.validateEmotion(body.getJSONObject("options"))
        val pauses = buildList {
            if (cue.speech.isBlank())
                cue.hints.pauses
                    .sortedBy { it.first }
                    .distinctBy { it.first }
                    .forEach { (raw, ticks) ->
                        val pos = spoken.boundary(raw)
                        if (pos in 1 until text.length && ticks in 1..9) add(pos to ticks)
                    }
            if (cue.pause > 0) add(text.length to cue.pause.coerceAtMost(30))
        }
        val ref = if (v.pin && cfg.model.canPin || v.ref.isNotBlank()) v.encode() else ""
        return SpeechRequest(
            body,
            text.characters(),
            ("audioHub3|" +
                    cfg.modelId +
                    "|" +
                    cfg.address +
                    "|" +
                    cfg.instance +
                    "|" +
                    body +
                    "|" +
                    ref +
                    "|" +
                    cfg.emotionRef +
                    "|" +
                    pauses)
                .digest(),
            pauses,
            ref,
            cfg.modelId,
        )
    }

    override fun text(request: SpeechRequest) =
        HubRequests.plainText(HubModels.get(request.hubModel), request.body)

    override fun streaming(base: SpeechRequest, texts: List<String>): SpeechRequest {
        // One spoken phrase can include several script rows (e.g. a quoted term).
        if (texts.size == 1 && texts.single() == text(base)) return base
        val text = texts.joinToString(" ")
        val body = HubRequests.replaceText(HubModels.get(base.hubModel), base.body, text)
        return base.copy(
            body = body,
            characters = text.characters(),
            cacheKey = (base.cacheKey + "|" + text).digest(),
        )
    }

    override suspend fun stream(
        api: Cloud,
        request: SpeechRequest,
        options: Options,
        gate: RequestGate,
        onFirst: () -> Unit,
    ): Pcm = checkNotNull(options.hubSession).speak(request) { onFirst() }

    override suspend fun synthesize(
        api: Cloud,
        request: SpeechRequest,
        options: Options,
        gate: RequestGate?,
    ) = checkNotNull(options.hubSession).speak(request).wav()

    override suspend fun voices(api: Cloud, options: Options) = emptyList<Voice>()
}

internal fun breezePcm(data: ByteArray): Pcm {
    fun valid(ok: Boolean) = require(ok) { "Hub 音频不完整或格式不符，需要 24 kHz 单声道 PCM16 WAV" }
    val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    fun tag(at: Int) = data.decodeToString(at, at + 4)
    valid(data.size >= 44 && tag(0) == "RIFF" && tag(8) == "WAVE" && b.getInt(4) == data.size - 8)
    var pos = 12
    var format = false
    var pcm: ByteArray? = null
    while (pos <= data.size - 8) {
        val field = tag(pos)
        val size = b.getInt(pos + 4)
        pos += 8
        valid(size in 0..data.size - pos)
        when (field) {
            "fmt " -> {
                valid(
                    !format &&
                        size >= 16 &&
                        b.getShort(pos).toInt() == 1 &&
                        b.getShort(pos + 2).toInt() == 1 &&
                        b.getInt(pos + 4) == 24000 &&
                        b.getInt(pos + 8) == 48000 &&
                        b.getShort(pos + 12).toInt() == 2 &&
                        b.getShort(pos + 14).toInt() == 16
                )
                format = true
            }
            "data" -> {
                valid(pcm == null && size >= 9600 && size % 2 == 0)
                pcm = data.copyOfRange(pos, pos + size)
            }
        }
        pos += size + (size and 1)
    }
    valid(format && pcm != null && pos == data.size)
    return Pcm(24000, checkNotNull(pcm), -1)
}

/** Insert authored silence at the nearest quiet boundary, never change the narrator's words. */
internal fun Pcm.withPauses(length: Int, pauses: List<Pair<Int, Int>>): Pcm {
    if (pauses.isEmpty()) return this
    val marks = listOf(0) + pauses.map { it.first }.filter { it < length } + length
    val pieces = split(marks.zipWithNext { a, b -> b - a })
    val result = ByteArray(bytes.size + pauses.sumOf { it.second } * (rate / 5))
    var at = 0
    pieces.forEachIndexed { i, part ->
        part.bytes.copyInto(result, at)
        at += part.bytes.size + (pauses.getOrNull(i)?.second ?: 0) * (rate / 5)
    }
    return Pcm(rate, result, charged)
}
