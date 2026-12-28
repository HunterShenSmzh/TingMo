package cn.tingmo.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val HUB_TRUNCATED = "修复 Hub 漏读"

internal data class RetakeRow(
    val place: ScriptPlace,
    val no: Int,
    val text: String,
    val reason: String,
    val legacy: Boolean,
    val through: Int = place.line,
) {
    val continuous
        get() = through > place.line

    val changed
        get() = !legacy && !continuous

    val places
        get() = (place.line..through).map { place.copy(line = it) }

    val location
        get() =
            "第 $no 章 · " + (if (continuous) "片段 ${place.line}–$through" else "第 ${place.line} 句")
}

internal data class RetakeList(val rows: List<RetakeRow>, val unchanged: Int, val skipped: Int)

internal data class RetakePlan(
    val book: Long,
    val chosen: Set<ScriptPlace>,
    val estimate: SpeechEstimate,
    val signature: String,
    val requests: Int,
) {
    fun progress(ch: Long = 0, label: String = "核对录音", done: Int = 0) =
        Progress(ch, "按句重配", label, done, chosen.size, book)
}

internal class RetakeCast(val roles: Map<String, Actor>, val solo: Boolean = false) {
    val voices = roles.mapValues { it.value.voice }
}

internal class RetakeSource(private val db: Library, book: Long, cfg: Options) {
    val settings = db.forVolume(book, cfg)
    val rules = db.filters(book)
    val routing = db.roleRouting(book, settings.copy(singleVoice = ""))
    fun reader(c: Cue, cast: RetakeCast) = if (cast.solo) settings else routing[c.role]
    fun runs(lines: List<Cue>, cast: RetakeCast) =
        if (cast.solo) listOf(settings to lines) else routing.runs(lines)
    private val cast = RetakeCast(
        db.cast(book).associate { a ->
            val reader = routing[a.name]
            a.name to a.copy(voice = a.binding(reader.externalVoice, reader.voiceScope))
        }
    )
    val chapters = db.chapters(book)

    fun castFor(ch: Chapter, lines: List<Cue>): RetakeCast? {
        if (ch.ready == 0 || ch.languageConflict || !ch.sameEngine(settings)) return null
        val solo = db.soloInfo(ch.id)?.first ?: return cast
        // Solo takes have no character bindings. Only recover the old Hub defect
        // when the saved solo identity and the original merged clip keys agree.
        if (!settings.usesHub || !settings.merge || solo != settings.hub.soloKey()) return null
        val language = lines.firstOrNull()?.spokenLanguage(ch.listeningLanguage) ?: "Chinese"
        val saved = settings.savedHubSolo(db.sampleContext, language)
        if (settings.hub.model.needsRef && settings.hub.reference.isBlank() && saved == null) return null
        val voice = saved?.encode() ?: settings.soloBinding(language)
        val roles = lines.mapTo(mutableSetOf()) { it.role }.associateWith { Actor(it, voice = voice) }
        return RetakeCast(roles, solo = true)
    }

    fun prepare(c: Cue, cast: RetakeCast): Cue? {
        val next = c.copy(clip = "", duration = 0, size = 0)
        if (rules.silences(next, reader(c, cast))) return null
        return rules.forSpeech(next)
    }

    fun valid(ch: Chapter, c: Cue, cast: RetakeCast) =
        db.hasClip(c) &&
            Translation.pending(c, ch.listeningLanguage, rules) == null &&
            !cast.voices[c.role].isNullOrEmpty()

    fun sourceKey(c: Cue) =
        db.query("SELECT original FROM mp3_parts WHERE part=?", c.clip) { getString(0) }
            .firstOrNull() ?: c.clip

    fun selected(ch: Chapter, ids: Set<Int>): Pair<RetakeCast, List<Cue>> {
        val original = db.lines(ch.id).filter { it.id in ids }
        val current = checkNotNull(castFor(ch, original)) { "请重新核对配音引擎和语言" }
        check(original.size == ids.size && original.all { valid(ch, it, current) }) { "录音或译稿已变化，请重新检查" }
        if (current.solo) {
            val prepared = original.mapNotNull { c -> prepare(c, current)?.copy(clip = sourceKey(c)) }
            val repairs = continuousRetakes(ch, prepared, current)
            check(repairs.flatMap { it.places }.map { it.line }.toSet() == ids) { "旧录音或参数已变化，请重新检查" }
        }
        return current to original
    }
}

// A per-line render key does not encode the old pause between two rows. Reconstruct
// the former three-row batches and only offer a repair for matching recordings.
private fun RetakeSource.continuousRetakes(ch: Chapter, same: List<Cue>, cast: RetakeCast, settings: Options = this.settings): List<RetakeRow> {
    if (
        !settings.merge ||
            settings.provider.pcm == null ||
            (1 until same.size).none { Pacing.continues(same[it - 1], same[it]) }
    )
        return emptyList()
    val voices = cast.voices
    val former by lazy {
        Takes.plan(same.map { it.copy(start = -1) }, voices, settings).flatMap { it.hashes }
    }
    return transcriptBlocks(same).flatMap { block ->
        if (block.first == block.last) return@flatMap emptyList()
        val range = block.first..block.last
        val group = same.subList(block.first, block.last + 1)
        fun repair(part: List<Cue>, reason: String) =
            RetakeRow(
                ScriptPlace(ch.id, part.first().id),
                ch.no,
                part.first().role + " · " + part.joinToString("") { it.transcript },
                reason,
                legacy = false,
                through = part.last().id,
            )
        if (settings.usesHub) {
            val truncated = Takes.truncatedHubTakes(group, voices, settings)
            if (truncated.isNotEmpty()) return@flatMap truncated.map { repair(it, HUB_TRUNCATED) }
        }
        if (cast.solo) return@flatMap emptyList()
        val joined = Takes.plan(group, voices, settings).singleOrNull() ?: return@flatMap emptyList()
        if (joined.hashes == group.map { it.clip } || range.any { same[it].clip != former[it] })
            return@flatMap emptyList()
        listOf(repair(group, "整句连读"))
    }
}

internal suspend fun Library.retakeList(book: Long, cfg: Options): RetakeList {
    val source = RetakeSource(this, book, cfg)
    val rows = mutableListOf<RetakeRow>()
    var skipped = 0
    var unchanged = 0
    for (ch in source.chapters) {
        currentCoroutineContext().ensureActive()
        if (ch.ready == 0) continue
        val lines = lines(ch.id)
        val cast = source.castFor(ch, lines)
        if (cast == null) {
            skipped += ch.ready
            continue
        }
        val state =
            readableDatabase
                .rawQuery(
                    """SELECT l.num,l.prior_voice,coalesce(k.stamp,''),coalesce(p.original,l.clip) FROM lines l
            LEFT JOIN render_keys k ON l.ch=k.ch AND l.num=k.num AND k.clip=l.clip
            LEFT JOIN mp3_parts p ON p.part=l.clip
            WHERE l.ch=? AND l.clip!=''""",
                    arrayOf(ch.id.toString()),
                )
                .use {
                    buildMap {
                        while (it.moveToNext()) put(
                            it.getInt(0),
                            Triple(it.getString(1), it.getString(2), it.getString(3)),
                        )
                    }
                }
        val same = mutableListOf<Cue>()
        for (c in lines) {
            val (oldVoice, stamp, key) = state[c.id] ?: continue
            if (!source.valid(ch, c, cast)) {
                skipped++
                continue
            }
            val line = source.prepare(c, cast)
            val reader = source.reader(c, cast)
            val request = line?.let {
                reader.provider.render(it, cast.voices.getValue(c.role), reader)
            }
            val current = request?.cacheKey?.digest() ?: SILENT_CLIP
            val legacy = stamp.isBlank() && oldVoice.isEmpty() && c.clip != SILENT_CLIP
            val reason =
                when {
                    stamp.isNotBlank() && current == stamp -> null
                    oldVoice.isNotEmpty() -> "角色换声"
                    c.clip == SILENT_CLIP && line != null -> "恢复朗读"
                    line == null -> if (c.clip == SILENT_CLIP) null else "改为静音"
                    legacy -> if (key == request?.cacheKey) null else "旧版录音 · 需人工确认"
                    else -> "读音或合成参数变化"
                }
            if (reason == null) {
                unchanged++
                if (line != null && stamp.isNotBlank()) same += line.copy(clip = key)
            } else if (cast.solo) skipped++
            else
                rows +=
                    RetakeRow(
                        ScriptPlace(ch.id, c.id),
                        ch.no,
                        c.role + " · " + c.text.take(76),
                        reason,
                        legacy,
                    )
        }
        for ((reader, group) in source.runs(same, cast)) rows += source.continuousRetakes(ch, group, cast, reader)
    }
    return RetakeList(rows, unchanged, skipped)
}

internal suspend fun Library.planRetakes(
    book: Long,
    chosen: Set<ScriptPlace>,
    cfg: Options,
): RetakePlan {
    require(chosen.isNotEmpty())
    val source = RetakeSource(this, book, cfg)
    val cache = EstimatedCache(this)
    val fingerprint = java.security.MessageDigest.getInstance("SHA-256")
    fun include(value: String) {
        fingerprint.update(value.toByteArray())
        fingerprint.update(0)
    }
    include(book.toString())
    include(cfg.voiceScope)
    var reused = 0
    var requests = 0
    var silent = 0
    var price = 0.0
    var length = 0L
    var fishBytes = 0L
    var unpriced = false
    val byChapter = chosen.groupBy { it.chapter }
    check(source.chapters.map { it.id }.containsAll(byChapter.keys)) { "章节已移除" }
    for (ch in source.chapters) {
        currentCoroutineContext().ensureActive()
        val selected = byChapter[ch.id] ?: continue
        val (cast, old) = source.selected(ch, selected.mapTo(hashSetOf()) { it.line })
        include(ch.id.toString())
        val reads = old.mapNotNull {
            // A verified local format switch does not change the requested performance.
            include(it.copy(clip = source.sourceKey(it), duration = 0, size = 0).toString())
            source.prepare(it, cast).also { spoken ->
                if (spoken == null) {
                    silent++
                    include("silent")
                }
            }
        }
        for ((reader, group) in source.runs(reads, cast)) {
            reader.checkSpokenLanguages(group.map { it.lang })
            include(reader.productionRoute())
            for (take in Takes.plan(group, cast.voices, reader)) {
                include(take.hashes.joinToString())
                if (cache.hit(take)) {
                    reused += take.cues.size
                    continue
                }
                requests++
                val req = take.request
                val charge =
                    reader.speechCharge(
                        req.characters,
                        req.hubModel.ifEmpty { req.body.optString("model") },
                    )
                length += req.characters
                if (reader.usesFish) fishBytes += req.characters
                price += charge.high
                unpriced = unpriced || charge.incomplete
            }
        }
    }
    val estimate =
        SpeechEstimate(
            chosen.size - reused - silent,
            reused,
            silent,
            length,
            price,
            unpriced,
            false,
            false,
            readerSummary = source.routing.pins.readerSummary(cfg),
            fishBytes = fishBytes,
        )
    include(estimate.toString())
    return RetakePlan(
        book,
        chosen.toSet(),
        estimate,
        java.util.Base64.getEncoder().encodeToString(fingerprint.digest()),
        requests,
    )
}
