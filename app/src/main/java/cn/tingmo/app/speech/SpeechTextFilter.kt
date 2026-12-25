package cn.tingmo.app

/** UTF-16 boundaries in the manuscript stay authoritative for hints and highlighting. */
internal class SpokenText(val text: String, private val offsets: IntArray) {
    fun boundary(raw: Int) = offsets[raw.coerceIn(offsets.indices)]
}

private val reservedPause = Regex("""(?i)\[pause\s+[\d.]+s\]""")
private const val wrappers = "「」『』“”‘’\"＂（）()【】"
internal const val punctuationTail = "。！？!?，,；;：:、…"
internal const val closingMarks = "）」』”’】)\"＂"

internal fun String.spokenText(): SpokenText {
    val out = StringBuilder(length)
    val offsets = IntArray(length + 1)
    var tagEnd = 0
    var prev: Char? = null
    for (i in indices) {
        val c = this[i]
        if (c == '[') reservedPause.matchAt(this, i)?.let { tagEnd = it.range.last + 1 }
        val apostrophe =
            c == '’' &&
                getOrNull(i - 1)?.isLatinLetter() == true &&
                getOrNull(i + 1)?.isLatinLetter() == true
        val skip =
            i < tagEnd ||
                c in "\u200b\u200c\u200d\ufeff" ||
                c in wrappers && !apostrophe ||
                c in "。，、；：" && prev == null ||
                c == '。' && prev != null && prev in "。！？!?…"
        if (!skip && (out.isNotEmpty() || !c.isWhitespace())) {
            if (c in punctuationTail || c == '.') {
                while (out.isNotEmpty() && out.last() in " 　\t") out.setLength(out.length - 1)
                var j = i
                while (j > 0 && offsets[j] > out.length) offsets[j--] = out.length
            }
            out.append(c)
            if (c == '\n') prev = null else if (!c.isWhitespace()) prev = c
        }
        offsets[i + 1] = out.length
    }
    while (out.isNotEmpty() && out.last().isWhitespace()) out.setLength(out.length - 1)
    for (i in offsets.lastIndex downTo 0) {
        if (offsets[i] <= out.length) break
        offsets[i] = out.length
    }
    return SpokenText(out.toString(), offsets)
}

private fun Char.isLatinLetter() = this in 'a'..'z' || this in 'A'..'Z'
