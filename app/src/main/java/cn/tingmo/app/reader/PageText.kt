package cn.tingmo.app

import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.text.*
import android.text.style.*
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt

/** Every displayed UTF-16 offset maps back to the imported body, including after substitutions. */
class PageText(val text: CharSequence, val source: IntArray, val contentStart: Int) {
    fun original(i: Int) = source[i.coerceIn(source.indices)]

    fun displayed(pos: Int): Int {
        if (pos <= 0) return 0
        var l = contentStart
        var r = source.lastIndex
        while (l < r) {
            val mid = (l + r) / 2
            if (source[mid] < pos) l = mid + 1 else r = mid
        }
        return l
    }
}

internal fun replacementRules(raw: String): List<Pair<String, String>> {
    val entries =
        raw.lines()
            .filter { it.isNotBlank() }
            .map {
                val left = it.substringBefore('=')
                val right = it.substringAfter('=', "")
                require(
                    '=' in it && left.isNotBlank() && left.length <= 80 && right.length <= 120
                ) {
                    "每行填写 原词=替换词，右侧留空可删除文字"
                }
                left to right
            }
    require(entries.size <= 80) { "每本书可添加 80 条替换规则" }
    return entries.sortedByDescending { it.first.length }
}

private class TextGap(val above: Int, val below: Int) : LineHeightSpan {
    override fun chooseHeight(
        text: CharSequence,
        start: Int,
        end: Int,
        spanstartv: Int,
        v: Int,
        fm: Paint.FontMetricsInt,
    ) {
        if (start == 0 && above > 0) {
            fm.ascent -= above
            fm.top -= above
        }
        if (end > start && text[end - 1] == '\n') {
            fm.descent += below
            fm.bottom += below
        }
    }
}

@RequiresApi(29)
private object Chinese {
    private val forward by lazy {
        android.icu.text.Transliterator.getInstance("Traditional-Simplified")
    }
    private val reverse by lazy {
        android.icu.text.Transliterator.getInstance("Simplified-Traditional")
    }

    @Synchronized
    fun convert(value: String, type: Int) =
        if (type == 1) forward.transliterate(value) else reverse.transliterate(value)
}

fun typeset(
    title: String,
    body: String,
    style: Typesetting,
    dp: Float,
    sp: Float,
    highlight: String = "",
): PageText {
    val out = SpannableStringBuilder()
    val positions = ArrayList<Int>(body.length + title.length + 2)
    val rules = replacementRules(style.rules).groupBy { it.first.first() }
    fun span(s: Any, l: Int, r: Int) {
        if (l < r) out.setSpan(s, l, r, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    fun append(text: String, at: Int, len: Int = text.length) {
        if (text.isEmpty()) return
        out.append(text)
        repeat(text.length) { positions.add(at + (it * len / text.length)) }
    }
    fun script(s: String): String {
        if (style.transform == 0 || Build.VERSION.SDK_INT < 29) return s
        return runCatching { Chinese.convert(s, style.transform) }.getOrDefault(s)
    }
    if (style.title != 2) {
        val label = script(title).trim()
        append(label + "\n", 0, 0)
        span(StyleSpan(Typeface.BOLD), 0, label.length)
        span(AbsoluteSizeSpan(((style.size + style.titleSize) * sp).roundToInt()), 0, label.length)
        if (style.title == 1)
            span(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER), 0, out.length)
        span(
            TextGap((style.aboveTitle * dp).roundToInt(), (style.belowTitle * dp).roundToInt()),
            0,
            out.length,
        )
    }
    val start = out.length
    var p = 0
    while (p < body.length) {
        val boundary = body.indexOf('\n', p).let { if (it == -1) body.length else it }
        var end = boundary
        if (style.split && boundary - p > 220) {
            val stop = (p + 120 until minOf(p + 270, boundary)).firstOrNull { body[it] in "。！？!?…" }
            if (stop != null) {
                end = stop + 1
                while (end < boundary && body[end] in "…！？!?”’」』") end++
            }
        }
        val rowStart = out.length
        var i = p
        var slice = i
        while (i < end) {
            val replacement =
                rules[body[i]]?.firstOrNull {
                    i + it.first.length <= end && body.startsWith(it.first, i)
                }
            if (replacement != null) {
                if (i > slice) append(script(body.substring(slice, i)), slice, i - slice)
                append(script(replacement.second), i, replacement.first.length)
                i += replacement.first.length
                slice = i
            } else i++
        }
        if (slice < end) append(script(body.substring(slice, end)), slice, end - slice)
        if (out.length > rowStart) {
            if (end < body.length) append("\n", end, if (end == boundary) 1 else 0)
            val px = (style.indent * sp * style.size).roundToInt()
            if (px > 0) span(LeadingMarginSpan.Standard(px, 0), rowStart, out.length)
            if (style.paragraph > 0)
                span(TextGap(0, (style.paragraph * dp).roundToInt()), rowStart, out.length)
        }
        p = if (end == boundary) end + 1 else end
    }
    if (out.length == start) append("（此章节的文字已被替换规则隐藏）", 0, 0)
    if (style.underline) span(UnderlineSpan(), start, out.length)
    positions += body.length
    val result = PageText(out, positions.toIntArray(), start)
    if (highlight.isNotBlank()) {
        var found = body.indexOf(highlight, ignoreCase = true)
        while (found >= 0) {
            span(
                BackgroundColorSpan(0x99dfa93b.toInt()),
                maxOf(start, result.displayed(found)),
                result.displayed(found + highlight.length),
            )
            found = body.indexOf(highlight, found + highlight.length, ignoreCase = true)
        }
    }
    return result
}

/** Pages hold whole measured lines. The last entry is an exclusive sentinel. */
fun pageBreaks(tops: IntArray, height: Int, plates: Set<Int> = emptySet()): IntArray {
    require(height > 0 && tops.size >= 2)
    val breaks = mutableListOf(0)
    var first = 0
    for (i in 1 until tops.lastIndex) {
        if (i in plates || i - 1 in plates || tops[i + 1] - tops[first] > height) {
            breaks += i
            first = i
        }
    }
    breaks += tops.lastIndex
    return breaks.toIntArray()
}
