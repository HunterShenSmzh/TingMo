package cn.tingmo.app

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal val fishId = Regex("[0-9a-fA-F]{32}")
// Use the portable, per-engine binding format. The speaker IDs work across Fish TTS models.
internal val fishScope = "custom:" + "tingmo/fish-audio/tts".digest()

enum class FishModel(val id: String, val label: String, val usdPerMillion: Int) {
    S3_FREE("s3-pro-free", "S3 Pro 免费", 0),
    S21_FREE("s2.1-pro-free", "S2.1 Pro 免费", 0),
    S3("s3-pro", "S3 Pro", 15),
    DRAMA("drama-3", "Drama 3", 50),
    S21("s2.1-pro", "S2.1 Pro", 15),
    S2("s2-pro", "S2 Pro", 15);

    val free get() = usdPerMillion == 0
    val price get() = if (free) "免费试用 · 有用量限制" else "每百万 UTF-8 字节 $usdPerMillion 美元"
}

data class FishSettings(
    val key: String = "",
    val model: FishModel = FishModel.S3_FREE,
    val voice: String = "",
    val title: String = "",
    val auto: Boolean = true,
    val exchange: String = "",
    val design: Boolean = !model.free,
    val designRank: Int = 1,
    val designLimit: Int = 10,
    val rates: Map<String, Double> = emptyMap(),
) {
    val usd get() = rates[model.id] ?: model.usdPerMillion.toDouble()
    val designUsd get() = rates[FISH_DESIGN_MODEL] ?: 0.01
    val ready get() = key.isNotBlank() && fishId.matches(voice)
    override fun toString() = "FishSettings(model=" + model.id + ", ready=" + ready + ")"
    internal fun narrator() = CustomVoice(voice, title)
    internal fun select(v: Voice) = copy(voice = v.id, title = v.name)
    internal fun validate() {
        require(rates.all { (id, value) ->
            (id == FISH_DESIGN_MODEL || FishModel.entries.any { it.id == id }) && value in 0.0..1_000_000.0
        })
        require(designRank in 1..3 && designLimit in 1..50) { "请检查 Fish Audio 自动设计范围和数量" }
        require(key.all { it.code in 33..126 }) { "请只填写 Fish Audio API Key，不含 Bearer 和空格" }
        require(voice.isEmpty() || fishId.matches(voice)) { "Fish Audio 音色 ID 应为 32 位十六进制字符" }
        require(title.length <= 80 && title.none(Char::isISOControl))
        require(exchange.isBlank() || (rateValue(exchange) ?: 0.0) > 0.0) { "请检查美元折算汇率" }
    }

    internal fun encode() = JSONObject().put("model", model.id).put("voice", voice)
        .put("title", title).put("auto", auto).put("exchange", exchange)
        .put("design", design).put("designRank", designRank).put("designLimit", designLimit).put("rates", JSONObject(rates))

    companion object {
        internal fun decode(o: JSONObject, key: String): FishSettings {
            // The server bills unknown model names at the default paid rate.
            val model = FishModel.entries.firstOrNull { it.id == o.optString("model") }
                ?: error("不支持的 Fish Audio 语音模型")
            return FishSettings(key, model, o.optString("voice"), o.optString("title"),
                o.optBoolean("auto", true), o.optString("exchange"), o.optBoolean("design", !model.free),
                o.optInt("designRank", 1), o.optInt("designLimit", 10),
                o.optJSONObject("rates")?.let { r ->
                    r.keys().asSequence().associateWith { r.getDouble(it) }
                }.orEmpty()).also { it.validate() }
        }
    }

    fun estimate(bytes: Long): String =
        if (usd == 0.0) "免费试用"
        else "约 " + (bytes * usd / 1_000_000.0).decimal() + " 美元"

    fun charge(bytes: Int): Charge {
        val rate = rateValue(exchange)
        return Charge(
            Meter(ServiceKind.TTS, "Fish Audio", model.id, "字节"),
            bytes.toLong(),
            bytes * usd * (rate ?: 0.0) / 1_000_000,
            origin = if (usd == 0.0 || rate != null) UsageOrigin.LOCAL else UsageOrigin.UNPRICED,
        )
    }
}

internal fun CustomVoice.fishLabel() = prompt.ifBlank { if (id.isBlank()) "未选音色" else "音色 " + id.takeLast(6) }

internal fun Actor.fishVoice() = hubBinding(fishScope).takeIf { it.isNotBlank() }?.let(CustomVoice::decode)

internal fun chooseFishVoice(actor: Actor, voices: List<Voice>, used: Set<String>): CustomVoice? {
    val voice = voices.asSequence().filter {
        it.available && !it.hidden && !it.personal && it.id.lowercase() !in used
    }
        .maxByOrNull { v ->
            (if (actor.gender == "neutral") 0 else if (actor.gender == v.gender) 12
                else if (v.gender == "neutral") 4 else 0) +
                (if (actor.age != "unknown" && actor.age == v.age) 3 else 0)
        } ?: return null
    return CustomVoice(voice.id, voice.name)
}

// Keep search results local to this casting pass. A new key or a retry gets a fresh search.
private class FishVoicePool(private val api: FishApi, private val key: String) {
    private class Search {
        val voices = mutableListOf<Voice>()
        val ids = mutableSetOf<String>()
        var page = 1
        var more = true
    }
    private val searches = mutableMapOf<String, Search>()

    suspend fun choose(actor: Actor, language: String, used: Set<String>): CustomVoice? {
        val search = searches.getOrPut(language) { Search() }
        while (true) {
            chooseFishVoice(actor, search.voices, used)?.let { return it }
            if (!search.more || search.page > 100) return null
            val result = api.voices(key, page = search.page++, language = language, size = 40)
            val fresh = result.voices.filter { search.ids.add(it.id.lowercase()) }
            search.voices.addAll(fresh)
            search.more = result.more && (fresh.isNotEmpty() || result.voices.isEmpty())
        }
    }
}

internal suspend fun FishApi.publicVoice(
    key: String, actor: Actor, language: String, used: Set<String>,
): CustomVoice? = FishVoicePool(this, key).choose(actor, language, used.mapTo(hashSetOf()) { it.lowercase() })

private val fishPublicCasting = Mutex()

internal suspend fun fishCast(
    db: Library, api: Cloud, ch: Chapter, lines: List<Cue>, cfg: Options,
    designs: FishCasting = FishCasting(), report: (String) -> Unit,
): Map<String, Actor> {
    val settings = cfg.fish
    val narrator = cfg.shelfNarrator(VoiceShelf(db.sampleContext))
    require(settings.key.isNotBlank() && (if (cfg.narratorRef.isEmpty()) settings.ready || cfg.importsSamples else narrator?.fishReference == true)) {
        "请先在 Fish Audio 设置中选择旁白音色"
    }
    val needed = lines.filterNot(db::hasClip).mapTo(hashSetOf()) { it.role }
    if (cfg.importsSamples) return fishPublicCasting.withLock {
        val shelf = VoiceShelf(db.sampleContext)
        val unbound = db.cast(ch.book).filter { it.name in needed && it.fishVoice() == null }.sortedWith(voiceOrder)
        for (actor in unbound) {
            val voice = if (actor.name == NARRATOR && narrator != null) narrator else {
                val language = lines.first { it.role == actor.name }.lang
                shelf.fishSample(db, api, cfg, ch.book, actor, language, report)
            }
            db.bindFishVoices(ch.book, mapOf(actor.name to voice))
        }
        db.cast(ch.book).associate { it.name to it.copy(voice = it.hubBinding(fishScope)) }
    }
    if (settings.design && needed.any { it != NARRATOR }) {
        designs.assign(db, api, ch, lines, needed, cfg, report)
    }
    return fishPublicCasting.withLock {
        assignPublicVoices(db, api.fish, ch, lines, settings, needed, report, narrator)
    }
}

private suspend fun assignPublicVoices(
    db: Library, api: FishApi, ch: Chapter, lines: List<Cue>, settings: FishSettings, needed: Set<String>,
    report: (String) -> Unit,
    narrator: CustomVoice?,
): Map<String, Actor> {
    val cast = db.cast(ch.book)
    val missing = cast.filter { it.name in needed && it.fishVoice() == null }.sortedWith(voiceOrder)
    val used = cast.mapNotNullTo(mutableSetOf(settings.voice.lowercase())) { it.fishVoice()?.id?.lowercase() }
    val pool = FishVoicePool(api, settings.key)
    if (settings.auto && missing.any { it.name != NARRATOR }) {
        report("匹配 Fish Audio 公用音色")
        db.seriesId(ch.book)?.let { sid ->
            db.seriesPeople(sid).mapNotNullTo(used) { it.actor.fishVoice()?.id?.lowercase() }
        }
    }
    val fresh = missing.map { a ->
        val voice = if (a.name == NARRATOR || !settings.auto) narrator ?: settings.narrator() else {
            val language = fishLanguage(VoiceDirector.context(a, lines).language)
            pool.choose(a, language, used)
                ?: error("Fish Audio 暂无可用的独立音色（$language），请稍后继续或为「${a.name}」指定音色")
        }
        used.add(voice.id.lowercase())
        a.withHubBinding(fishScope, voice.encode())
    }
    if (fresh.isNotEmpty()) db.bindFishVoices(ch.book, fresh.associate { it.name to it.fishVoice()!! })
    return db.cast(ch.book).associate { it.name to it.copy(voice = it.hubBinding(fishScope)) }
}

object FishSpeech : SpeechProvider, StreamingSpeech {
    override val pcm: StreamingSpeech get() = this
    override val defaultTemplate = ""
    override fun preview(raw: String) = JSONObject().put("text", "你好，听墨。").put("format", "mp3").toString()
    override suspend fun voices(api: Cloud, options: Options) = api.fish.voices(options.fish.key).voices
    override fun charge(characters: Int, model: String, design: Boolean, prices: PriceBook, origin: UsageOrigin) =
        if (design) FishSettings().designCharge() else
        FishSettings(model = if (model.isEmpty()) FishModel.S3_FREE else FishModel.entries.first { it.id == model })
            .charge(characters)

    private val cues = listOf("", "happy", "angry", "sad", "scared", "surprised", "whispering",
        "nervous", "gentle", "curious")
    private val syllables = Regex("[a-zv]+[1-5]?( [a-zv]+[1-5]?)*")
    private val phoneme = Regex("""<\|phoneme_start\|>[a-zv]+[1-5]<\|phoneme_end\|>""")
    private val direction = Regex("""\[[a-z-]+]""")

    private fun pause(ticks: Int) = if (ticks >= 6) "[long-break]" else "[break]"

    override fun input(c: Cue, cfg: Options): String {
        val spoken = c.speech.ifBlank { c.text }.spokenText()
        // Only the adapter may supply Fish control tokens, never the book or voice name.
        val raw = spoken.text.replace('[', '［').replace(']', '］').replace('<', '＜').replace('>', '＞')
        require(raw.isNotBlank()) { "第 " + c.id + " 句没有可读文字" }
        val readings = if (c.lang != "Chinese") emptyList() else {
            val hints = if (c.speech.isBlank()) c.hints.readings.sortedByDescending { it.first.length }
                else emptyList()
            (cfg.pronunciations() + hints).filter { it.first.isNotEmpty() && syllables.matches(it.second) }
        }
        val pauses = if (c.speech.isBlank())
            c.hints.pauses.associate { spoken.boundary(it.first) to it.second }
        else emptyMap()
        val mood = cues.getOrNull(c.mood).orEmpty()
        return buildString {
            if (mood.isNotEmpty()) append("[$mood]")
            var i = 0
            while (i < raw.length) {
                val hit = readings.firstOrNull { raw.startsWith(it.first, i) }
                if (hit == null) append(raw[i++])
                else {
                    for (pinyin in hit.second.split(' ')) {
                        append("<|phoneme_start|>").append(pinyin)
                        if (!pinyin.last().isDigit()) append('5')
                        append("<|phoneme_end|>")
                    }
                    i += hit.first.length
                }
                val ticks = if (i == raw.length && c.pause > 0) c.pause else pauses[i] ?: 0
                if (ticks > 0) append(pause(ticks))
            }
        }
    }

    private fun request(model: String, id: String, text: String, format: String): SpeechRequest {
        require(fishId.matches(id) || id.matches(Regex("shelf:[a-f0-9]{64}"))) { "请先选择 Fish Audio 音色" }
        val body = JSONObject().put("text", text).put("reference_id", id).put("format", format)
        if (format == "pcm") body.put("sample_rate", 24000)
        return SpeechRequest(body, text.toByteArray().size, "fish|$model|$format|$id|$text".digest(),
            reference = model)
    }

    override fun render(cue: Cue, voice: String, options: Options): SpeechRequest {
        val v = if (voice == "compare") options.sampleStore?.let { options.shelfNarrator(it.shelf) }
            ?: options.fish.narrator() else CustomVoice.decode(voice)
        val id = if (v.fishReference) v.sourceId else v.id
        return request(options.fish.model.id, id, input(cue, options), "mp3")
    }

    override fun text(request: SpeechRequest) = request.body.getString("text")

    // A pinyin token takes one syllable in the audio but many bytes in the bill.
    override fun weight(request: SpeechRequest) =
        text(request).replace(phoneme, "字").replace(direction, "").count { it.isLetterOrDigit() }

    override fun streaming(base: SpeechRequest, texts: List<String>) =
        request(base.reference, base.body.getString("reference_id"), texts.joinToString("\n"), "pcm")

    override suspend fun synthesize(api: Cloud, request: SpeechRequest, options: Options, gate: RequestGate?): ByteArray {
        require(request.reference == options.fish.model.id) { "Fish Audio 模型已更改，请重新确认" }
        val id = request.body.getString("reference_id")
        if (id.startsWith("shelf:")) {
            val shelf = checkNotNull(options.sampleStore).shelf
            val key = id.removePrefix("shelf:")
            val words = checkNotNull(shelf.entry(key)) { "请重新选择本机音色" }.words
            val wav = shelf.resolve(key, options, api)
            return api.fish.synthesize(options.fish, request.body, wav, words, options.ttsTimeoutSeconds)
        }
        return api.fish.synthesize(options.fish, request.body, timeoutSeconds = options.ttsTimeoutSeconds)
    }

    override suspend fun stream(api: Cloud, request: SpeechRequest, options: Options, gate: RequestGate,
        onFirst: () -> Unit): Pcm {
        val samples = synthesize(api, request, options, gate)
        onFirst()
        return Pcm(24000, samples, -1)
    }
}
