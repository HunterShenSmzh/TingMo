package cn.tingmo.app

import android.text.SpannableStringBuilder

/**
 * The scroll view contains a bounded set of neighbours. Saved positions always use the individual
 * chapter's unmodified UTF-16 offsets. Chapter titles and plates are display-only.
 */
class ChapterStrip(pages: List<Pair<Long, PageText>>, val lastInBook: Boolean) {
    class Section(val id: Long, val page: PageText, val start: Int, val base: Int) {
        val end
            get() = start + page.text.length

        fun displayed(offset: Int) = start + page.displayed(offset)

        fun original(index: Int) = page.original(index - start)
    }

    val sections: List<Section>
    val merged: PageText

    init {
        require(pages.isNotEmpty())
        val out = SpannableStringBuilder()
        val source = IntArray(pages.sumOf { it.second.text.length } + 2 * (pages.size - 1) + 1)
        var base = 0
        sections = pages.mapIndexed { i, (id, page) ->
            if (i > 0) {
                source[out.length] = base++
                source[out.length + 1] = base++
                out.append("\n\n")
            }
            val section = Section(id, page, out.length, base)
            for (j in page.source.indices) source[out.length + j] = page.source[j] + base
            base += page.source.last()
            out.append(page.text)
            section
        }
        merged = PageText(out, source, 0)
    }

    operator fun get(id: Long) = sections.firstOrNull { it.id == id }

    fun at(index: Int) = sections.lastOrNull { index >= it.start } ?: sections.first()
}

internal fun neighbours(chapters: List<Chapter>, center: Int): List<Chapter> {
    fun limit(direction: Int): Int {
        var chars = 0
        var i = center
        while (
            i + direction in chapters.indices &&
                (chars < 1500 || kotlin.math.abs(i - center) < 2) &&
                kotlin.math.abs(i - center) < 12
        ) {
            i += direction
            chars += chapters[i].chars
        }
        return i
    }
    return chapters.subList(limit(-1), limit(1) + 1)
}
