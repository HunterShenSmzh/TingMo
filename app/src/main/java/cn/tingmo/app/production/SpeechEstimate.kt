package cn.tingmo.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun Options.soloBinding() =
    if (usesCustom) custom.solo().encode() else if (usesHub) hub.solo().encode() else singleVoice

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
) {
    fun cost(cfg: Options) =
        when {
            cfg.usesHub -> "本地记账 ¥0"
            unpriced -> "未设单价"
            else -> "约 " + price.yuan()
        }

    fun detail() = buildString {
        append("预计合成 $missing 句 · $characters 字符")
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
    val effective = forVolume(book, cfg)
    require(chapters.all { it.book == book })
    val rules = filters(book)
    val actors = cast(book).associateBy { it.name }
    val cache = EstimatedCache(this)
    var missing = 0
    var reused = 0
    var silent = 0
    var characters = 0L
    var price = 0.0
    var unpriced = false
    var provisional = false
    var translating = false
    fun add(count: Int, length: Int, model: String = "") {
        val cost = cfg.speechCharge(length, model)
        missing += count
        characters += length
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
        val reads = mutableListOf<Cue>()
        for (unit in units) {
            if (throughCue > 0 && unit.id > throughCue) break
            if (only > 0 && unit.id != only || unit.id < fromCue) continue
            val old = saved.getOrNull(unit.id - 1)
            val row =
                if (revision != null) {
                    check(revision.before == old) { "台本已变化，请重新确认" }
                    revision.after
                } else old ?: Cue(unit.id, unit.text, start = unit.start)
            val line = if (only > 0) row.copy(clip = "", duration = 0, size = 0) else row
            if (hasClip(line)) {
                reused++
                // Cached rows still occupy a translation chunk position in Studio.
                reads += line
                continue
            }
            if (rules.silences(line)) {
                silent++
                continue
            }
            val pending = Translation.pending(line, ch.listeningLanguage, rules)
            val unmarked = old == null && cfg.singleVoice.isEmpty()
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
        for (chunk in ch.speechChunks(reads, fromCue)) {
            currentCoroutineContext().ensureActive()
            val todo = chunk.filterNot(::hasClip).map(rules::forSpeech)
            if (todo.isEmpty()) continue
            val voices = mutableMapOf<String, String>()
            for (line in todo) {
                val binding =
                    if (cfg.singleVoice.isNotEmpty()) cfg.soloBinding()
                    else actors[line.role]?.binding(cfg.externalVoice, cfg.voiceScope).orEmpty()
                if (binding.isBlank()) unknown += line.id
                voices[line.role] = binding.ifBlank { "compare" }
            }
            if (unknown.isNotEmpty()) provisional = true
            if (todo.all { it.id in unknown } && (saved.isEmpty() || cfg.usesHub)) {
                for (line in todo) add(1, effective.provider.input(line, effective).characters())
                continue
            }
            for (take in Takes.plan(todo, voices, effective)) {
                currentCoroutineContext().ensureActive()
                if (only == 0 && take.cues.none { it.id in unknown } && cache.hit(take)) {
                    reused += take.cues.size
                    continue
                }
                val req = take.request
                add(
                    take.cues.size,
                    req.characters,
                    req.hubModel.ifEmpty { req.body.optString("model") },
                )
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
    )
}
