package cn.tingmo.app

/** A hint for one request. Only role names already in this chapter and installed IDs may leave it. */
internal data class SoundMemory(
    val score: String = "",
    val scene: String = "",
    val themes: Map<String, String> = emptyMap(),
    val recent: List<String> = emptyList(),
    // Local selection state, never serialized into the model request.
    val lastTakes: Map<String, String> = emptyMap(),
)

private const val HISTORY_WINDOW = 24
private const val MAX_PLANS = 8

/** Series order is user editable. Read it at request time and never rely on row IDs or creation order. */
private fun Library.previousChapterIds(ch: Chapter): List<Long> = buildList {
    fun collect(book: Long, before: Int) {
        val sql = """SELECT CASE WHEN total>0 AND marked=total THEN id ELSE 0 END
            FROM chapters WHERE book=? AND num<? ORDER BY num DESC LIMIT ${HISTORY_WINDOW - size}"""
        readableDatabase.rawQuery(sql, arrayOf("$book", "$before")).use { rows ->
            // Keep empty slots so a gap cannot carry a distant scene into this chapter.
            while (rows.moveToNext()) add(rows.getLong(0))
        }
    }
    collect(ch.book, ch.no)
    if (size == HISTORY_WINDOW) return@buildList
    val volumes = """SELECT v.book FROM series_books b JOIN series_books v ON b.sid=v.sid
        WHERE b.book=? AND v.ord<b.ord ORDER BY v.ord DESC LIMIT $HISTORY_WINDOW"""
    readableDatabase.rawQuery(volumes, arrayOf(ch.book.toString())).use { rows ->
        while (size < HISTORY_WINDOW && rows.moveToNext()) collect(rows.getLong(0), Int.MAX_VALUE)
    }
}

/** Reuse the same validated plans as playback. Edits, retakes or a detached book need no index rebuild. */
internal fun Library.soundMemory(
    current: Chapter,
    lines: List<Cue>,
    plans: ChapterSoundPlans,
    library: DirectorLibrary,
): SoundMemory {
    val roles = lines.map { it.role }.filter { it != NARRATOR && it.isNotBlank() }.toSet()
    val history = SoundHistory(roles, library)
    var remaining = MAX_PLANS
    for ((distance, id) in previousChapterIds(current).withIndex()) {
        if (remaining == 0) break
        if (id == 0L) continue
        val sources = PlanSource.entries.filter { plans.available(id, it) }
        if (sources.isEmpty()) continue
        val ch = chapter(id) ?: continue
        if (!ch.scripted || ch.total > 4096 || ch.chars > 100_000) continue
        remaining--
        val script = this.lines(id)
        if (script.size != ch.total) continue
        for (source in sources) {
            val plan = plans.read(ch, script, source, library) ?: continue
            history.include(distance, script, plan.events.filter(library::contains), source)
            break // A deliberately empty manual plan also overrides automatic choices.
        }
    }
    return history.memory()
}

private class SoundHistory(private val roles: Set<String>, private val library: DirectorLibrary) {
    private val themes = mutableMapOf<String, MutableMap<String, Int>>()
    private val hits = mutableMapOf<String, Int>()
    private val lastTakes = mutableMapOf<String, String>()
    private var score = ""
    private var scene = ""

    fun include(distance: Int, lines: List<Cue>, events: List<SoundEvent>, source: PlanSource) {
        val starts = lines.runningFold(0L) { start, cue ->
            start + (cue.duration.takeIf { it > 0L } ?: (cue.text.length * 230L + 300L))
        }
        val end = starts.last()
        val timed = events.mapNotNull { event ->
            val i = event.line
            if (i !in lines.indices || event.fraction !in 0.0..1.0) return@mapNotNull null
            val time = starts[i] + ((starts[i + 1] - starts[i]) * event.fraction).toLong() + event.offset
            if (time >= end) null else time.coerceAtLeast(0L) to event
        }.sortedBy { it.first }
        val music = timed.filter { it.second.kind == "music" }
        if (distance == 0) {
            score = music.lastOrNull()?.second?.id.orEmpty()
            val bed = timed.lastOrNull { it.second.kind == "beds" }
            if (bed != null && bed.first + bed.second.span >= end) scene = bed.second.id
        }
        if (distance < 3) for ((_, event) in timed.asReversed()) {
            if (event.kind == "shots" || event.kind == "stings") {
                library.family(event.id)?.let { lastTakes.putIfAbsent(it, event.id) }
                hits[event.id] = (hits[event.id] ?: 0) + 1
            }
        }
        // Keyword-based background selections carry the scene but do not establish character motifs.
        if (source == PlanSource.LOCAL || roles.isEmpty()) return
        var line = 0
        for ((index, entry) in music.withIndex()) {
            val until = music.getOrNull(index + 1)?.first ?: end
            val counts = mutableMapOf<String, Int>()
            var spoken = 0
            while (line < lines.size && starts[line] < until) {
                val role = lines[line++].role
                if (role != NARRATOR && role.isNotBlank()) {
                    spoken++
                    if (role in roles) counts[role] = (counts[role] ?: 0) + 1
                }
            }
            // One incidental line or a balanced exchange is poor evidence for a personal theme.
            val lead = counts.entries.singleOrNull { it.value >= 2 && it.value * 2 > spoken } ?: continue
            val votes = themes.getOrPut(lead.key) { mutableMapOf() }
            val id = entry.second.id
            votes[id] = (votes[id] ?: 0) + if (distance < 3) 2 else 1
        }
    }

    fun memory() = SoundMemory(
        score,
        scene,
        themes.entries.sortedByDescending { it.value.values.sum() }.take(4)
            .associate { (role, votes) -> role to votes.maxBy { it.value }.key },
        hits.entries.filter { it.value > 1 }.sortedByDescending { it.value }.take(10).map { it.key },
        lastTakes,
    )
}
