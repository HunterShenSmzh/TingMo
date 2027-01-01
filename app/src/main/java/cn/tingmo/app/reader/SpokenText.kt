package cn.tingmo.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.text.Spanned
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

/** Half-open offsets in the original chapter. Never search by excerpt, which may recur. */
internal data class SpokenSpan(val chapter: Long, val start: Int, val end: Int)

internal fun SpokenSpan.displayed(
    page: PageText,
    strip: ChapterStrip?,
    chapterId: Long,
): IntRange? {
    val section = strip?.get(chapter)
    if (section == null && (strip != null || chapter != chapterId)) return null
    val body = section?.page ?: page
    if (start < 0 || end <= start || start >= body.source.last()) return null
    val base = section?.start ?: 0
    val lo = max(body.contentStart, body.displayed(start))
    val hi = body.displayed(end)
    if (lo >= hi || body.original(lo) >= end) return null
    return base + lo until base + hi
}

internal fun Cue.spokenSpan(
    chapter: Long,
    body: String,
    lines: List<Cue>,
    starts: IntArray,
): SpokenSpan? {
    // The script masks note references with spaces while preserving their UTF-16 width.
    val matches =
        start >= 0 &&
            start <= body.length - text.length &&
            (body.startsWith(text, start) ||
                text.indices.all { text[it] == ' ' || text[it] == body[start + it] })
    val position =
        if (matches) start
        else {
            val index =
                if (lines.getOrNull(id - 1)?.id == id) id - 1
                else lines.indexOfFirst { it.id == id }
            starts.getOrNull(index)?.takeIf { body.startsWith(text, it) } ?: return null
        }
    return SpokenSpan(chapter, position, position + text.length)
}

/** Paint after TextView so changing the cue never rebuilds a chapter or disturbs selection. */
internal class ReadingTextView(context: Context) : TextView(context) {
    private val rule = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private var spoken: IntRange? = null

    fun underline(range: IntRange?, color: Int) {
        if (spoken == range && rule.color == color) return
        spoken = range
        rule.color = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val range = spoken ?: return
        val layout = layout ?: return
        val chars = layout.text
        if (range.isEmpty() || range.first < 0 || range.last >= chars.length) return
        val first = layout.getLineForOffset(range.first)
        val last = layout.getLineForOffset(range.last)
        val thickness = max(resources.displayMetrics.density * 1.5f, textSize * .075f)
        rule.strokeWidth = thickness
        for (i in first..last) {
            var a = max(range.first, layout.getLineStart(i))
            var b = min(range.last + 1, layout.getLineVisibleEnd(i))
            while (a < b && (chars[a].isWhitespace() || chars[a] == '\uFFFC')) a++
            while (b > a && (chars[b - 1].isWhitespace() || chars[b - 1] == '\uFFFC')) b--
            if (a >= b) continue
            val rtl = layout.getParagraphDirection(i) == Layout.DIR_RIGHT_TO_LEFT
            var x = layout.getPrimaryHorizontal(a)
            val end =
                when {
                    b < layout.getLineEnd(i) -> layout.getPrimaryHorizontal(b)
                    rtl -> layout.getLineLeft(i)
                    else -> layout.getLineRight(i)
                }
            val label =
                (chars as? Spanned)?.getSpans(a, a + 1, SpeakerSpan::class.java)?.firstOrNull()
            if (label != null && !rtl) x += label.advance(textSize)
            if (label == null && !rtl && chars is Spanned) {
                val hit = chars.getSpans(a, a + 1, SoundSpan::class.java).firstOrNull()
                if (hit != null) x += hit.badge.width(textSize)
            }
            val y =
                min(
                    layout.getLineTop(i + 1) - thickness,
                    layout.getLineBaseline(i) + textSize * .245f,
                )
            if (kotlin.math.abs(end - x) > thickness) canvas.drawLine(x, y, end, y, rule)
        }
    }
}
