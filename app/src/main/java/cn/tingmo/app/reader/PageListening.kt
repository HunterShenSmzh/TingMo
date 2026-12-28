package cn.tingmo.app

import android.content.Intent
import kotlinx.coroutines.flow.first

internal data class PageListenPlan(
    val chapter: Chapter,
    val first: Int,
    val total: Int,
    val missing: Int,
    val characters: Int,
    val cachedStart: Boolean,
    val inPlayer: Boolean = false,
    val sampleEnd: Int = 0,
) {
    val reuse
        get() = (sampleEnd.takeIf { it > 0 } ?: total) - first + 1 - missing

    val needsScript
        get() = chapter.total == 0 || chapter.marked < chapter.total

    val sampleRange: String
        get() = if (first == sampleEnd) "第 $first 句" else "第 $first–$sampleEnd 句"

    fun rangeLabel(estimate: SpeechEstimate) =
        if (sampleEnd > 0) "仅试配$sampleRange · 补配 ${estimate.missing} 句"
        else "第 $first 句至章末 · 补配 ${estimate.missing} 句"
}

internal fun Library.hasClip(c: Cue) =
    c.clip.isNotBlank() && c.size > 0 && recording(c.clip).size == c.size

/** A later worker may finish first. Only the requested line can release the player. */
internal suspend fun Library.awaitPlayable(id: Long, line: Int) {
    changes.first {
        val ch = chapter(id) ?: error("章节不存在")
        val ready = playableCue(id, line)
        if (!ready && !ch.makingAudio) error(ch.error.ifBlank { "尚未生成第 ${line} 句" })
        ready
    }
}

internal fun Library.contiguous(cues: List<Cue>, after: Int): List<Cue> =
    cues.drop(after).takeWhile(::hasClip)

/** Use exactly the same IDs for the preview, analysis, synthesis and the player's first item. */
internal fun Library.scriptUnits(ch: Chapter, lines: List<Cue>): List<Segment> {
    if (ch.total > 0 && lines.size == ch.total)
        return lines.map { Segment(it.id, it.text, false, it.start) }
    return Script.segments(withoutNotes(ch.id, body(ch.id)))
}

internal fun Library.pageListenPlan(id: Long, anchor: Int): PageListenPlan {
    val ch = chapter(id) ?: error("章节不存在")
    val lines = lines(id)
    val units = scriptUnits(ch, lines)
    require(units.isNotEmpty()) { "本章没有可朗读文本" }
    check(lines.size <= units.size && lines.indices.all { lines[it].text == units[it].text }) {
        "分段规则已改变，请先核对旧台本，再重置本章"
    }
    val fallback =
        if (units.any { it.start < 0 }) cuePositions(withoutNotes(id, body(id)), lines) else null
    // An anchor in a paragraph break or a masked footnote belongs to the next readable line.
    val index =
        units.indices.firstOrNull { i ->
            val start = fallback?.get(i) ?: units[i].start
            start + units[i].text.length > anchor.coerceAtLeast(0)
        } ?: units.lastIndex
    return listenPlan(ch, lines, units, index)
}

internal fun Library.listenPlan(
    ch: Chapter,
    lines: List<Cue>,
    units: List<Segment>,
    index: Int,
    sampleEnd: Int = 0,
): PageListenPlan {
    var missing = 0
    var characters = 0
    var cachedStart = false
    for (i in index until (sampleEnd.takeIf { it > 0 } ?: units.size)) {
        val cue = lines.getOrNull(i)
        if (cue != null && hasClip(cue)) {
            if (i == index) cachedStart = true
        } else {
            missing++
            characters += (cue?.transcript?.takeIf { it.isNotBlank() } ?: units[i].text).length
        }
    }
    return PageListenPlan(
        ch,
        units[index].id,
        units.size,
        missing,
        characters,
        cachedStart,
        inPlayer = sampleEnd > 0,
        sampleEnd = sampleEnd,
    )
}

internal fun Reader.playPage(plan: PageListenPlan, wait: Boolean, textOnly: Boolean = false) {
    speech.pause()
    app.deck?.pause()
    if (!plan.inPlayer)
        session.apply {
            follow = true
            auto = false
            menu = false
            panel = ""
            deckShown = false
        }
    app.startService(
        Intent(app, ListenService::class.java)
            .setAction(if (wait) "follow" else "listen")
            .putExtra("ch", plan.chapter.id)
            .putExtra("line", plan.first)
            .putExtra("sampleEnd", plan.sampleEnd)
            .putExtra("textOnly", textOnly)
    )
    if (plan.inPlayer) go(Screen.Play)
}

internal fun Reader.listenHere(ch: Chapter, make: Boolean, fromBook: Book? = null, textOnly: Boolean = false) {
    val reader = session
    val anchor = fromBook?.anchor ?: reader.anchor
    val origin = route
    run("定位本页台词") {
        val plan = io { db.pageListenPlan(ch.id, anchor) }.copy(inPlayer = fromBook != null)
        if (route != origin) return@run
        // Closing the sheet can reflow the page. The tap already chose the original anchor.
        if (
            fromBook == null &&
                (route.page != Screen.Read || session !== reader || session.chapter != ch.id)
        )
            return@run
        val active = app.active.value
        if (active?.revoiceBook == ch.book) {
            say("请先暂停本书的重配")
            return@run
        }
        val cacheOnly = !make && fromBook == null
        when {
            cacheOnly && !plan.cachedStart -> say("本页还没有配音，请选择从本页开始听")
            // An explicit cache-only tap also opts out of the player's automatic prefetch.
            cacheOnly -> playPage(plan, false, textOnly = true)
            !textOnly && !plan.cachedStart && io { app.plans.read(ch.book).enabled } ->
                autoListen(ch, plan.first)
            !make && !plan.cachedStart && fromBook != null ->
                go(Screen.Workshop, fromBook.id, ch.id)
            !make || plan.missing == 0 ->
                playPage(plan, false, textOnly)
            plan.chapter.makingAudio &&
                active != null &&
                active.sampleEnd == 0 &&
                (active.pageFirst == 0 || plan.first >= active.pageFirst) -> playPage(plan, true, textOnly)
            active != null -> say("请先暂停当前制作任务")
            else -> {
                busy = ""
                prepare(listOf(plan.chapter), mode = if (textOnly) DIRECT_TEXT else 2,
                    listen = true, expand = false, page = plan)
            }
        }
    }
}

// Use the source sentence even if the recording has a translation or a pronunciation override.
internal fun Library.listeningAnchor(book: Book): Int {
    require(chapter(book.chapter)?.book == book.id) { "找不到上次收听的章节" }
    val lines = lines(book.chapter)
    val i = lines.indexOfFirst { it.id == book.line }
    require(i >= 0) { "台本已变化，请重新选择章节" }
    val cue = lines[i]
    val start =
        if (cue.start >= 0) cue.start
        else cuePositions(withoutNotes(book.chapter, body(book.chapter)), lines)[i]
    val fraction =
        if (cue.duration <= 0) 0f else (book.offset.toFloat() / cue.duration).coerceIn(0f, 1f)
    return start + ((cue.text.length - 1).coerceAtLeast(0) * fraction).toInt()
}

internal fun Reader.readFromListening(book: Book) {
    val now = app.listening.value
    if (now?.book?.id == book.id && now.sampleEnd == 0) {
        readAlong()
        return
    }
    val origin = route
    run("定位上次收听的原文") {
        val anchor = io { db.listeningAnchor(book) }
        if (route == origin) read(book, book.chapter, anchor)
    }
}
