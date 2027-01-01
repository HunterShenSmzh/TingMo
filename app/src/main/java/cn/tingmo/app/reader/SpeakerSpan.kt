package cn.tingmo.app

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Spannable
import android.text.Spanned
import android.text.style.LeadingMarginSpan
import android.text.style.ReplacementSpan
import kotlin.math.ceil

internal fun cuePositions(body: String, lines: List<Cue>): IntArray {
    var offset = 0
    return IntArray(lines.size) { i ->
        val cue = lines[i]
        val start =
            if (cue.start >= offset && body.startsWith(cue.text, cue.start)) cue.start
            else body.indexOf(cue.text, offset).takeIf { it >= 0 } ?: offset
        offset = (start + cue.text.length).coerceAtMost(body.length)
        start
    }
}

/** Draw before the first glyph. The text buffer, selection and search indices stay untouched. */
internal class SpeakerSpan(val speaker: String, slot: Int, private val indent: Int = 0) :
    ReplacementSpan() {
    private val name =
        if (speaker.codePointCount(0, speaker.length) <= 5) speaker
        else speaker.substring(0, speaker.offsetByCodePoints(0, 4)) + "…"

    companion object {
        private val accents =
            intArrayOf(
                0xff226859.toInt(),
                0xff874932.toInt(),
                0xff555087.toInt(),
                0xff2a5c88.toInt(),
                0xff924967.toInt(),
                0xff536329.toInt(),
                0xff096574.toInt(),
                0xff7f5620.toInt(),
            )
    }

    val shade = if (speaker == NARRATOR) 0xff616868.toInt() else accents[slot % accents.size]
    private val tag = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    // Android draws only one replacement per character. A shared anchor needs both badges.
    var sound: SoundBadge? = null

    // The paragraph margin and the badge share one advance. Short names keep the
    // opening quote on the normal text column. Long names may use extra space.
    internal fun advance(em: Float): Float {
        tag.textSize = em * .62f
        val normal = tag.measureText(name)
        val extra = sound?.width(em) ?: 0f
        if (indent == 0) return normal + .56f * em + extra
        val room = indent - .40f * em
        if (normal > room && room > 0) tag.textSize = maxOf(.54f * em, tag.textSize * room / normal)
        return maxOf(indent.toFloat(), tag.measureText(name) + .40f * em) + extra
    }

    override fun getSize(
        paint: Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int {
        fm?.let { paint.getFontMetricsInt(it) }
        return ceil(advance(paint.textSize) + paint.measureText(text, start, end)).toInt()
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint,
    ) {
        val em = paint.textSize
        val offset = advance(em)
        val center = y + (paint.ascent() + paint.descent()) / 2
        val pad = em * (if (indent == 0) .18f else .13f)
        val width = tag.measureText(name) + 2 * pad
        tag.color = shade
        canvas.drawRoundRect(
            x,
            center - .44f * em,
            x + width,
            center + .44f * em,
            .18f * em,
            .18f * em,
            tag,
        )
        tag.color = -1
        canvas.drawText(name, x + pad, center - (tag.ascent() + tag.descent()) / 2, tag)
        sound?.let { it.draw(canvas, x + offset - it.width(em), center, em) }
        canvas.drawText(text, start, end, x + offset, y.toFloat(), paint)
    }
}

internal fun PageText.withSpeakers(
    raw: String,
    lines: List<Cue>,
    mode: Int,
    roles: List<String> = emptyList(),
): PageText {
    if (mode == 0 || lines.isEmpty()) return this
    val span = text as? Spannable ?: return this
    val starts = cuePositions(raw, lines)
    val slots =
        (roles + lines.map { it.role })
            .filterNot { it == NARRATOR }
            .distinct()
            .withIndex()
            .associate { it.value to it.index }
    for ((i, line) in lines.withIndex()) {
        if (mode == 1 && line.role == NARRATOR) continue
        val begin = starts[i]
        val pos = maxOf(contentStart, displayed(begin))
        if (pos >= text.length || original(pos) != begin || text[pos].isWhitespace()) continue
        val end = pos + Character.charCount(Character.codePointAt(text, pos))
        val margin =
            if (pos == contentStart || text[pos - 1] == '\n')
                span.getSpans(pos, end, LeadingMarginSpan.Standard::class.java).firstOrNull {
                    span.getSpanStart(it) == pos
                }
            else null
        val indent = margin?.getLeadingMargin(true) ?: 0
        if (margin != null) span.removeSpan(margin)
        span.setSpan(
            SpeakerSpan(line.role, slots[line.role] ?: 0, indent),
            pos,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }
    return this
}
