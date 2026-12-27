package cn.tingmo.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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

internal class RetakeSource(private val db: Library, book: Long, cfg: Options) {
    val settings = db.forVolume(book, cfg)
    val rules = db.filters(book)
    val roles =
        db.cast(book).associate { a ->
            a.name to a.copy(voice = a.binding(cfg.externalVoice, cfg.voiceScope))
        }
    val voices = roles.mapValues { it.value.voice }
    val chapters = db.chapters(book)

    fun eligible(ch: Chapter) =
        ch.ready > 0 &&
            !ch.languageConflict &&
            ch.sameEngine(settings) &&
            db.soloInfo(ch.id) == null

    fun prepare(c: Cue): Cue? {
        val next = c.copy(clip = "", duration = 0, size = 0)
        if (rules.silences(next)) return null
        return rules.forSpeech(next)
    }

    fun valid(ch: Chapter, c: Cue) =
        db.hasClip(c) &&
            Translation.pending(c, ch.listeningLanguage, rules) == null &&
            !voices[c.role].isNullOrEmpty()

    fun selected(ch: Chapter, ids: Set<Int>): List<Cue> {
        check(eligible(ch)) { "请重新核对配音引擎和语言" }
        val original = db.lines(ch.id).filter { it.id in ids }
        check(original.size == ids.size && original.all { valid(ch, it) }) { "录音或译稿已变化，请重新检查" }
        return original
    }
}

// A per-line render key does not encode the old pause between two rows. Reconstruct
// the former three-row batches and only offer a repair for matching recordings.
private fun RetakeSource.continuousRetakes(ch: Chapter, same: List<Cue>): List<RetakeRow> {
    if (
        !settings.merge ||
            settings.provider.pcm == null ||
            (1 until same.size).none { Pacing.continues(same[it - 1], same[it]) }
    )
        return emptyList()
    val former =
        Takes.plan(same.map { it.copy(start = -1) }, voices, settings).flatMap { it.hashes }
    return transcriptBlocks(same).mapNotNull { block ->
        if (block.first == block.last) return@mapNotNull null
        val range = block.first..block.last
        if (range.any { same[it].clip != former[it] }) return@mapNotNull null
        val group = same.subList(block.first, block.last + 1)
        val joined = Takes.plan(group, voices, settings).singleOrNull() ?: return@mapNotNull null
        if (joined.hashes == group.map { it.clip }) return@mapNotNull null
        val first = group.first()
        RetakeRow(
            ScriptPlace(ch.id, first.id),
            ch.no,
            first.role + " · " + block.text,
            "整句连读",
            legacy = false,
            through = group.last().id,
        )
    }
}

internal suspend fun Library.retakeList(book: Long, cfg: Options): RetakeList {
    val source = RetakeSource(this, book, cfg)
    val rows = mutableListOf<RetakeRow>()
    var skipped = 0
    var unchanged = 0
    for (ch in source.chapters) {
        currentCoroutineContext().ensureActive()
        if (!source.eligible(ch)) {
            skipped += ch.ready
            continue
        }
        val state =
            readableDatabase
                .rawQuery(
                    """SELECT l.num,l.prior_voice,coalesce(k.stamp,'') FROM lines l
            LEFT JOIN render_keys k ON l.ch=k.ch AND l.num=k.num AND k.clip=l.clip
            WHERE l.ch=? AND l.clip!=''""",
                    arrayOf(ch.id.toString()),
                )
                .use {
                    buildMap {
                        while (it.moveToNext()) put(
                            it.getInt(0),
                            it.getString(1) to it.getString(2),
                        )
                    }
                }
        val same = mutableListOf<Cue>()
        for (c in lines(ch.id)) {
            val (oldVoice, stamp) = state[c.id] ?: continue
            if (!source.valid(ch, c)) {
                skipped++
                continue
            }
            val line = source.prepare(c)
            val request = line?.let {
                cfg.provider.render(it, source.voices.getValue(c.role), source.settings)
            }
            val current = request?.cacheKey?.digest() ?: SILENT_CLIP
            val legacy = stamp.isBlank() && oldVoice.isEmpty() && c.clip != SILENT_CLIP
            val reason =
                when {
                    stamp.isNotBlank() && current == stamp -> null
                    oldVoice.isNotEmpty() -> "角色换声"
                    c.clip == SILENT_CLIP && line != null -> "恢复朗读"
                    line == null -> if (c.clip == SILENT_CLIP) null else "改为静音"
                    legacy -> if (c.clip == request?.cacheKey) null else "旧版录音 · 需人工确认"
                    else -> "读音或合成参数变化"
                }
            if (reason == null) {
                unchanged++
                if (line != null && stamp.isNotBlank()) same += line.copy(clip = c.clip)
            } else
                rows +=
                    RetakeRow(
                        ScriptPlace(ch.id, c.id),
                        ch.no,
                        c.role + " · " + c.text.take(76),
                        reason,
                        legacy,
                    )
        }
        rows += source.continuousRetakes(ch, same)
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
    var unpriced = false
    val byChapter = chosen.groupBy { it.chapter }
    check(source.chapters.map { it.id }.containsAll(byChapter.keys)) { "章节已移除" }
    for (ch in source.chapters) {
        currentCoroutineContext().ensureActive()
        val selected = byChapter[ch.id] ?: continue
        val old = source.selected(ch, selected.mapTo(hashSetOf()) { it.line })
        include(ch.id.toString())
        val reads = old.mapNotNull {
            include(it.toString())
            source.prepare(it).also { spoken ->
                if (spoken == null) {
                    silent++
                    include("silent")
                }
            }
        }
        for (take in Takes.plan(reads, source.voices, source.settings)) {
            include(take.hashes.joinToString())
            if (cache.hit(take)) {
                reused += take.cues.size
                continue
            }
            requests++
            val req = take.request
            val charge =
                cfg.speechCharge(
                    req.characters,
                    req.hubModel.ifEmpty { req.body.optString("model") },
                )
            length += req.characters
            price += charge.high
            unpriced = unpriced || charge.incomplete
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
