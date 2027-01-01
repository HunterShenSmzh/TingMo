package cn.tingmo.app

import android.graphics.Canvas
import android.graphics.Paint
import android.text.Spannable
import android.text.Spanned
import android.text.style.ReplacementSpan
import kotlin.math.ceil

/** Reserve space before the anchor glyph without inserting anything into the selectable text. */
internal class SoundSpan(val badge: SoundBadge) : ReplacementSpan() {
    override fun getSize(
        paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?,
    ): Int {
        fm?.let { paint.getFontMetricsInt(it) }
        return ceil(badge.width(paint.textSize) + paint.measureText(text, start, end)).toInt()
    }

    override fun draw(
        canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float,
        top: Int, y: Int, bottom: Int, paint: Paint,
    ) {
        badge.draw(canvas, x, y + (paint.ascent() + paint.descent()) / 2, paint.textSize)
        canvas.drawText(text, start, end, x + badge.width(paint.textSize), y.toFloat(), paint)
    }
}

internal fun PageText.withSoundLabels(
    raw: String, lines: List<Cue>, labels: SoundLabels, dark: Boolean,
): PageText {
    if (labels.isEmpty()) return this
    val out = text as? Spannable ?: return this
    val starts = cuePositions(raw, lines)
    val badges = mutableMapOf<Int, MutableList<String>>()
    for (line in lines) {
        val hits = labels[line.id] ?: continue
        val span = line.spokenSpan(0, raw, lines, starts) ?: continue
        for (hit in hits) {
            val offset = span.start + hit.anchor(line.text)
            var pos = maxOf(contentStart, displayed(offset))
            // A plate can precede the text at the same original offset.
            while (pos < out.length && original(pos) == offset &&
                (out[pos] == '\uFFFC' || out[pos].isWhitespace())) pos++
            if (pos >= out.length || original(pos) != offset || out[pos].isLowSurrogate()) continue
            badges.getOrPut(pos) { mutableListOf() }.add(hit.name)
        }
    }
    for ((pos, names) in badges) {
        val end = pos + Character.charCount(Character.codePointAt(out, pos))
        val existing = out.getSpans(pos, end, ReplacementSpan::class.java).firstOrNull()
        val badge = SoundBadge(names.joinToString("·"), dark)
        when (existing) {
            is SpeakerSpan -> existing.sound = badge
            null -> out.setSpan(SoundSpan(badge), pos, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
    return this
}
