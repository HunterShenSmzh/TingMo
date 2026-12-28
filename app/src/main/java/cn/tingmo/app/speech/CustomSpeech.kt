package cn.tingmo.app

import org.json.JSONArray
import org.json.JSONObject

internal val customScopePattern = Regex("custom:[0-9a-f]{64}")
internal const val REFERENCE_TEMPLATE =
    """{
  "model": "{{model}}",
  "input": "{{input}}",
  "reference_audio": "{{reference_audio}}",
  "reference_text": "{{reference_text}}",
  "language": "{{lang}}"
}"""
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
    val voicePool: String = "",
) {
    val requiresAudio get() = "{{reference_audio}}" in template
    internal val hasVoiceId get() = "{{voice}}" in template || "{{voice_id}}" in template
    internal val dynamicVoice get() =
        listOf("prompt", "role", "speaker", "style", "age", "gender").any { "{{$it}}" in template }
    internal val availableIds get() = (listOf(voice.trim()) + voicePool.voiceIds()).filter { it.isNotEmpty() }.distinct()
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
        require(voicePool.length <= 16000 && availableIds.all { id ->
            id.length <= 512 && id.none(Char::isISOControl)
        }) { "音色 ID 每行一个，每项至多 512 字符" }
        require(!requiresAudio || template.indexOf("{{reference_audio}}") == template.lastIndexOf("{{reference_audio}}")) {
            "参考音只需插入一次"
        }
        require(requiresAudio || "{{reference_text}}" !in template) { "请同时加入参考音占位符" }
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
            .put("voicePool", voicePool)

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
                o.optString("voicePool"),
            )
    }
}

internal data class CustomVoice(
    val id: String,
    val prompt: String,
    val style: String = "",
    val age: String = "unknown",
    val gender: String = "neutral",
    val ref: String = "",
    val transcript: String = "",
    val sourceId: String = "",
) {
    init {
        require(
            id.length <= 512 &&
                prompt.length <= 2000 &&
                style.length <= 2000 &&
                (ref.isEmpty() || ref.matches(Regex("[0-9a-f]{64}"))) &&
                transcript.length <= 400 && sourceId.length <= 128 &&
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
            .apply {
                if (ref.isNotEmpty()) put("ref", ref).put("transcript", transcript).put("sourceId", sourceId)
            }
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
                    optString("ref"),
                    optString("transcript"),
                    optString("sourceId"),
                )
            }

        fun forActor(a: Actor, cfg: CustomTts, brief: String? = null): CustomVoice {
            a.hubBinding(cfg.scope)
                .takeIf { it.isNotBlank() }
                ?.let {
                    return decode(it)
                }
            // Only templates that opt into voice instructions should receive a profile.
            // Keep language and per-line emotion out of the stable, shared role binding.
            val prompt =
                when {
                    a.name == NARRATOR -> cfg.prompt
                    !brief.isNullOrBlank() -> brief
                    cfg.prompt.isNotBlank() -> cfg.prompt
                    "{{prompt}}" !in cfg.template -> a.style
                    else ->
                        listOfNotNull(
                                a.age.takeUnless { it == "unknown" }?.zh(),
                                a.gender.takeUnless { it == "neutral" }?.let { it.zh() + "声" },
                                a.style.takeIf { it.isNotBlank() },
                            )
                            .joinToString("，")
                            .ifBlank { "自然的对话语气，吐字清晰，语速适中" }
                            .take(2000)
                }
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
            .filterNot { db.hasClip(it) }
            .map { it.role }
            .toSet()
    val custom = cfg.tts
    val store = cfg.sampleStore ?: CustomReferences(db.sampleContext)
    fun binding(a: Actor) = a.hubBinding(cfg.voiceScope).takeIf { it.isNotBlank() }?.let(CustomVoice::decode)
    val missing = cast.filter { a ->
        if (a.name !in needs) false
        else binding(a)?.let {
            if (it.sourceId.startsWith("shelf:")) check(store.shelf.selected(cfg.voiceScope, it.ref)) {
                "请在音色库重新选择「${a.name}」的样音"
            }
            custom.requiresAudio && !store.available(cfg.voiceScope, it.ref)
        } ?: true
    }.sortedWith(voiceOrder)
    if (missing.isEmpty()) return cast.associate { it.name to it.copy(voice = it.hubBinding(cfg.voiceScope)) }
    val sid = db.seriesId(ch.book)
    val people = sid?.let(db::seriesPeople).orEmpty()
    val independent = db.localVoices(ch.book)
    val represented = cast.filterNot { it.name in independent }
        .mapNotNullTo(hashSetOf()) { people.match(it)?.actor?.name }
    val series = people.map { it.actor }.filterNot { it.name in represented }
    val missingNames = missing.mapTo(hashSetOf()) { it.name }
    val known = (cast + series).distinctBy { it.name }
        .filterNot { it.name in missingNames }
        .mapNotNull { a -> binding(a)?.let { a.name to it } }.toMap().toMutableMap()
    val ids = if (custom.hasVoiceId) custom.availableIds else emptyList()
    val usedIds = known.values.mapTo(hashSetOf()) { it.id }
    // Compare the actual voice parameters independently of dialogue or mood.
    fun signature(name: String, v: CustomVoice) =
        CustomSpeech.render(Cue(1, "试音", name), v.encode(), cfg).cacheKey
    val signatures = hashSetOf<String>()
    if (!custom.requiresAudio) known.forEach { (name, v) -> signatures += signature(name, v) }
    fun remember(name: String, v: CustomVoice) {
        known[name] = v
        usedIds += v.id
        if (!custom.requiresAudio) signatures += signature(name, v)
    }
    if (!custom.requiresAudio && (!custom.dynamicVoice || custom.hasVoiceId && custom.voicePool.isNotBlank())) {
        val pool = if (custom.hasVoiceId) custom.availableIds.ifEmpty { listOf("") } else listOf("")
        val remaining = pool - known.values.map { if (custom.hasVoiceId) it.id else "" }.toSet()
        check(remaining.size >= missing.size) {
            "自定义模板只有固定音色，请在选声中补充不同的音色 ID、加入角色描述或选择单音色制作"
        }
    }
    val briefs = db.externalVoiceBriefs(api, ch, cfg, missing, cast, lines, report)
    for (a in missing) {
        val before = a.hubBinding(cfg.voiceScope)
        val existing = db.cast(ch.book).firstOrNull { it.name == a.name } ?: continue
        if (existing.hubBinding(cfg.voiceScope) != before) {
            binding(existing)?.let { remember(a.name, it) }
            continue
        }
        val base = if (cfg.usesMimo && cfg.mimo.mode == MiMoMode.DESIGN && a.name != NARRATOR)
            CustomVoice.forActor(a, custom.copy(prompt = ""), briefs[a.name]).let { v ->
                v.copy(prompt = (v.prompt + "，" + voiceTone(a, 0) + "。").take(2000))
            }
        else CustomVoice.forActor(a, custom, briefs[a.name])
        val next = if (custom.requiresAudio) {
            val lang = lines.first { it.role == a.name }.lang
            val narrator = if (a.name == NARRATOR && before.isBlank()) cfg.shelfNarrator(store.shelf) else null
            narrator ?: store.make(api, cfg, a, lang, base, known.values, report)
        } else {
            val unused = if (cfg.usesMimo && cfg.mimo.mode == MiMoMode.PRESET)
                cfg.mimo.pickVoice(a, lines.first { it.role == a.name }.lang, ids.filterNot { it in usedIds })
            else ids.firstOrNull { it !in usedIds }
            var candidate = if (unused == null) base else base.copy(id = unused)
            if (signature(a.name, candidate) in signatures &&
                ("{{prompt}}" in custom.template || "{{style}}" in custom.template)) {
                for (i in 0 until voiceVariations) {
                    val suffix = "，" + voiceTone(a, i)
                    val variant = candidate.copy(
                        prompt = candidate.prompt.take(2000 - suffix.length) + suffix,
                        style = candidate.style.take(2000 - suffix.length) + suffix,
                    )
                    if (signature(a.name, variant) !in signatures) {
                        candidate = variant
                        break
                    }
                }
            }
            check(signature(a.name, candidate) !in signatures) {
                "「${a.name}」与已有角色选声参数相同，请补充音色 ID 或在模板中加入角色字段"
            }
            candidate
        }
        // Persist every completed binding for resume, respecting concurrent manual selections.
        db.write {
            val fresh = db.cast(ch.book).firstOrNull { it.name == a.name } ?: return@write
            if (fresh.hubBinding(cfg.voiceScope) == before) {
                val owner = if (before.isNotEmpty() && sid != null && sid == db.seriesId(ch.book) &&
                    fresh.name !in db.localVoices(ch.book)) db.seriesPeople(sid).match(fresh)?.actor else null
                if (owner != null && sid != null && owner.hubBinding(cfg.voiceScope) == before)
                    db.bindSeriesVoice(sid, owner.name, cfg.voiceScope, next.encode(), includeIndependent = false, manual = false)
                else db.actors(ch.book, listOf(fresh.withHubBinding(cfg.voiceScope, next.encode())))
                remember(a.name, next)
            } else {
                binding(fresh)?.let { remember(a.name, it) }
            }
        }
    }
    val resolved = db.cast(ch.book)
    return resolved.associate { it.name to it.copy(voice = it.hubBinding(cfg.voiceScope)) }
}

internal fun Options.speechCharge(chars: Int, model: String = ""): Charge {
    if (usesFish) return fish.charge(chars)
    if (usesMimo) return Charge(Meter(ServiceKind.TTS, "小米 MiMo", mimo.mode.id, "字符"),
        chars.toLong(), (prices.rates[mimo.mode.id] ?: 0.0) * chars / 10000, origin = UsageOrigin.LOCAL)
    if (usesHub) return HubSpeech.charge(chars, model.ifBlank { hub.modelId }, prices = prices)
    if (!usesCustom) return provider.charge(chars, model, prices = prices)
    val rate = rateValue(tts.price)
    return CustomSpeech.charge(chars, tts.label)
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
        val cfg = options.tts
        val v = if (voice == "compare") cfg.solo() else CustomVoice.decode(voice)
        val spoken = cue.speech.ifBlank { cue.text }.spokenText()
        val text = spoken.text
        require(text.isNotBlank()) { "第 ${cue.id} 句没有可读文字" }
        val readings = JSONArray()
        if (cue.lang == "Chinese")
            (options.pronunciations() +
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
        fun bodyWith(audio: String) =
            expandSpeechTemplate(
                cfg.template,
                mapOf(
                    "reference_audio" to audio,
                    "reference_text" to v.transcript,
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
                    "speed" to
                        if (cue.hints.rate == 100) cfg.speed
                        else cfg.speed * (cue.hints.rate / 100.0),
                    "pause_ms" to cue.pause * 100,
                    "pauses" to pauses,
                    "readings" to readings,
                    "cue_id" to cue.id,
                    "is_narrator" to (cue.role == NARRATOR),
                ),
            )
        val body = bodyWith(v.ref.ifEmpty { "<WAV Base64>" })
        val hash =
            ("custom1|" + cfg.scope + "|" + cfg.access.headers + "|" + cfg.response + "|" + body)
                .digest()
        return if (cfg.requiresAudio)
            SpeechRequest(body, text.characters(), hash, reference = v.ref, withSample = ::bodyWith)
        else SpeechRequest(body, text.characters(), hash)
    }

    override suspend fun synthesize(
        api: Cloud,
        request: SpeechRequest,
        options: Options,
        gate: RequestGate?,
    ): ByteArray {
        val cfg = options.tts
        if (options.usesMimo) options.mimo.validate(true)
        val payload = if (cfg.requiresAudio) {
            val samples = checkNotNull(options.sampleStore) { "请先在服务中配置角色样音来源" }
            val wav = if (samples.shelf.selected(cfg.scope, request.reference))
                samples.shelf.resolve(request.reference, options, api)
            else samples.read(cfg.scope, request.reference)
            checkNotNull(request.withSample)(java.util.Base64.getEncoder().encodeToString(wav))
        } else request.body
        val access = if (options.usesMimo) cfg.access.copy(url = api.mimoEndpoint) else cfg.access
        val response =
            CompatibleHttp.post(
                access,
                apiEndpoint(access.url),
                payload,
                if (options.usesMimo) "小米 MiMo" else "自定义 TTS",
                max = 12 * 1024 * 1024,
            )
        if (options.usesMimo) {
            val choice = parseEngineObject(response.bytes.decodeToString(), 24).optJSONArray("choices")?.optJSONObject(0)
            require(choice != null && choice.optString("finish_reason", "stop") == "stop") {
                "MiMo 未完整合成音频，请检查文本长度和服务限制"
            }
        }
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
