package cn.tingmo.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun Options.soloBinding(language: String = "Chinese") =
    when {
        usesFish -> (sampleStore?.let { shelfNarrator(it.shelf) } ?: fish.narrator()).encode()
        usesCustom -> tts.solo().encode()
        usesHub -> hub.solo().withSampleLanguage(hub.model, language).encode()
        else -> singleVoice
    }

internal fun Chapter.speechChunks(reads: List<Cue>, fromCue: Int) =
    if (listeningLanguage.enabled) reads.chunked(if (fromCue > 0) 8 else 32) else listOf(reads)

// Treat a merged request as one unit, just like AudioQueue. Limit the memory used
// by cross-chapter predictions on very long books. Eviction can only overestimate.
internal class EstimatedCache(private val db: Library) {
    private val seen = linkedSetOf<String>()

    fun hit(take: Take): Boolean {
        val hit = take.hashes.all { it in seen || db.cachedClip(0, it) != null }
        seen.addAll(take.hashes)
        while (seen.size > 50000) seen.remove(seen.first())
        return hit
    }
}

internal fun Options.speechCost(characters: Long, price: Double, unpriced: Boolean) =
    when {
        usesFish -> fish.estimate(characters) +
            (if (unpriced || fish.usd == 0.0) "" else " · 约 " + price.yuan())
        usesHub -> if (price == 0.0) "本地记账 ¥0" else "本地记账 " + price.yuan()
        usesMimo && price == 0.0 -> "约 ¥0 · 限时免费估算"
        unpriced -> "未设单价"
        else -> "约 " + price.yuan()
    }

internal data class SpeechEstimate(
    val missing: Int,
    val reused: Int,
    val silent: Int,
    val characters: Long,
    val price: Double,
    val unpriced: Boolean,
    val provisional: Boolean,
    val translating: Boolean,
    val voices: ReviewedVoices? = null,
    val fishDesigns: Int = 0,
    val designUpperBound: Boolean = false,
    val readerSummary: String = "",
    val fishBytes: Long = 0,
) {
    fun fishNotice(cfg: Options): String {
        val count = voices?.designs?.size ?: fishDesigns
        if (!cfg.usesFish || cfg.importsSamples || count == 0) return ""
        val label = if (designUpperBound) "最多" else "预计"
        return "Fish 私有音色${label}新增 $count 个，设计费另计 " + cfg.fish.designCost(count)
    }

    fun cost(cfg: Options) = when {
        readerSummary.isEmpty() -> cfg.speechCost(characters, price, unpriced)
        unpriced -> "部分模型未设单价"
        else -> "合计约 " + price.yuan()
    }

    fun detail(cfg: Options? = null) = buildString {
        append("预计合成 $missing 句")
        if (readerSummary.isEmpty()) append(" · $characters " + if (cfg?.usesFish == true) "字节" else "字符")
        else {
            if (characters > fishBytes) append(" · ${characters - fishBytes} 字符")
            if (fishBytes > 0) append(" · $fishBytes 字节")
        }
        if (reused > 0) append(" · 复用 $reused 句")
        if (silent > 0) append(" · 静音 $silent 句")
        if (provisional)
            append(if (voices != null) "\n音色确定后，实际用量可能变化。" else "\n未定台本、译文或音色按现有文本估算，实际用量可能变化。")
    }
}

/** Read-only dry run. Do not bind a voice, request a translation, or reserve the budget. */
internal suspend fun Library.estimateSpeech(
    chapters: List<Chapter>,
    cfg: Options,
    only: Int = 0,
    fromCue: Int = 0,
    revision: CueRevision? = null,
    throughCue: Int = 0,
): SpeechEstimate {
    val book = chapters.first().book
    val effective = forVolume(book, cfg).let {
        if (it.usesFish && it.narratorRef.isNotEmpty()) it.copy(sampleStore = CustomReferences(sampleContext))
        else it
    }
    require(chapters.all { it.book == book })
    val rules = filters(book)
    val actors = cast(book).associateBy { it.name }
    val routing = roleRouting(book, effective)
    val savedSolo by lazy { savedCustomSolo(book, cfg)?.encode().orEmpty() }
    val cache = EstimatedCache(this)
    var missing = 0
    var reused = 0
    var silent = 0
    var characters = 0L
    var price = 0.0
    var fishBytes = 0L
    var unpriced = false
    var provisional = false
    var translating = false
    val designable = mutableSetOf<String>()
    val design = cfg.usesFish && !cfg.importsSamples && cfg.fish.design && cfg.singleVoice.isBlank()
    var unmarkedRoles = false
    fun add(reader: Options, count: Int, length: Int, model: String = "") {
        val cost = reader.speechCharge(length, model)
        missing += count
        characters += length
        if (reader.usesFish) fishBytes += length
        price += cost.high
        unpriced = unpriced || cost.incomplete
    }
    for (ch in chapters) {
        currentCoroutineContext().ensureActive()
        val saved = lines(ch.id)
        val units = scriptUnits(ch, saved)
        require(
            throughCue == 0 ||
                (chapters.size == 1 &&
                    only == 0 &&
                    fromCue > 0 &&
                    throughCue in fromCue..units.size)
        ) {
            "试听范围已变化，请重新选择"
        }
        require(
            units.isNotEmpty() &&
                saved.size <= units.size &&
                saved.indices.all { saved[it].text == units[it].text }
        ) {
            "分段规则已改变，请先核对台本"
        }
        val unknown = mutableSetOf<Int>()
        val unassigned = mutableSetOf<Int>()
        val spoken = mutableMapOf<Options, MutableSet<String>>()
        val reads = mutableListOf<Cue>()
        for (unit in units) {
            if (throughCue > 0 && unit.id > throughCue) break
            if (only > 0 && unit.id != only || unit.id < fromCue) continue
            val old = saved.getOrNull(unit.id - 1)
            val row =
                if (revision != null) {
                    check(revision.before == old) { "台本已变化，请重新确认" }
                    revision.after
                } else old ?: if (cfg.singleVoice.isNotBlank()) unit.soloCue()
                    else Cue(unit.id, unit.text, start = unit.start)
            val line = if (only > 0) row.copy(clip = "", duration = 0, size = 0) else row
            if (hasClip(line)) {
                reused++
                // Cached rows still occupy a translation chunk position in Studio.
                reads += line
                continue
            }
            val reader = if (old == null) effective else routing[line.role]
            if (rules.silences(line, reader)) {
                silent++
                continue
            }
            val pending = Translation.pending(line, ch.listeningLanguage, rules)
            val unmarked = old == null && cfg.singleVoice.isEmpty()
            if (unmarked) unassigned += line.id
            if (!unmarked) spoken.getOrPut(reader) { mutableSetOf() } += line.spokenLanguage(ch.listeningLanguage)
            if (design) {
                if (unmarked) unmarkedRoles = true
                else if (reader.usesFish && !reader.importsSamples) actors[line.role]?.takeIf(reader.fish::shouldDesign)?.let { designable += it.name }
            }
            if (pending != null || unmarked && ch.listeningLanguage.enabled) translating = true
            if (unmarked || pending != null) unknown += line.id
            reads +=
                line.copy(
                    dub =
                        line.dub?.takeIf {
                            pending == null && it.target == ch.listeningLanguage.target(line.role)
                        }
                )
        }
        for ((reader, languages) in spoken) reader.checkSpokenLanguages(languages)
        for (chunk in ch.speechChunks(reads, fromCue)) {
            currentCoroutineContext().ensureActive()
            val pending = chunk.filterNot(::hasClip).map(rules::forSpeech)
            for ((reader, todo) in routing.runs(pending, unassigned)) {
                val voices = mutableMapOf<String, String>()
                for (line in todo) {
                    val binding =
                        if (cfg.singleVoice.isNotEmpty()) {
                            if (cfg.usesCustom && cfg.tts.requiresAudio || cfg.autoFishSolo) savedSolo
                            else if (cfg.autoHubReference && cfg.hub.reference.isEmpty()) ""
                            else effective.soloBinding(line.lang)
                        }
                        else actors[line.role]?.binding(reader.externalVoice, reader.voiceScope).orEmpty()
                    if (binding.isBlank()) unknown += line.id
                    voices[line.role] = binding.ifBlank { "compare" }
                }
                if (unknown.isNotEmpty()) provisional = true
                // Unbound clone-only voices will be resolved at production time. A forecast
                // must neither query a server nor render a bogus "compare" reference.
                val needsSample = (reader.usesHub && reader.hub.model.needsRef ||
                    reader.usesCustom && reader.tts.requiresAudio || reader.usesFish && reader.importsSamples) && "compare" in voices.values
                if (needsSample || todo.all { it.id in unknown } && (saved.isEmpty() || reader.usesHub)) {
                    for (line in todo) {
                        val text = reader.provider.input(line, reader)
                        add(reader, 1, if (reader.usesFish) text.toByteArray().size else text.characters())
                    }
                    continue
                }
                for (take in Takes.plan(todo, voices, reader)) {
                    currentCoroutineContext().ensureActive()
                    if (only == 0 && take.cues.none { it.id in unknown } && cache.hit(take)) {
                        reused += take.cues.size
                        continue
                    }
                    val req = take.request
                    add(
                        reader, take.cues.size,
                        req.characters,
                        req.hubModel.ifEmpty { req.body.optString("model") },
                    )
                }
            }
        }
    }
    return SpeechEstimate(
        missing,
        reused,
        silent,
        characters,
        price,
        unpriced,
        provisional,
        translating,
        fishDesigns = if (unmarkedRoles) cfg.fish.designLimit else minOf(designable.size, cfg.fish.designLimit),
        designUpperBound = unmarkedRoles,
        readerSummary = routing.pins.readerSummary(cfg),
        fishBytes = fishBytes,
    )
}
