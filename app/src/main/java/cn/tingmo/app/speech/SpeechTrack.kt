package cn.tingmo.app

internal data class SpeechStep(val end: Int, val span: SpokenSpan)

internal data class SpeechCursor(val index: Int, val step: Int = 0) {
    fun move(parts: List<EngineChunk>, delta: Int): SpeechCursor? {
        require(delta == 1 || delta == -1)
        if (step + delta in parts[index].steps.indices) return copy(step = step + delta)
        val next = parts.getOrNull(index + delta) ?: return null
        return SpeechCursor(index + delta, if (delta < 0) next.steps.lastIndex else 0)
    }
}

internal data class EngineChunk(val text: String, val steps: List<SpeechStep>) {
    // Temporary TTS has one duration per request. Seek and underline use the same estimate.
    fun stepAt(position: Long, duration: Long): Int {
        if (duration <= 0) return 0
        val offset = position.coerceIn(0, duration) * text.length / duration
        return steps.indexOfFirst { it.end > offset }.takeIf { it >= 0 } ?: steps.lastIndex
    }

    fun at(position: Long, duration: Long) = steps.getOrNull(stepAt(position, duration))?.span

    fun start(step: Int, duration: Long): Long {
        if (step == 0 || duration <= 0) return 0
        return ((steps[step - 1].end * duration + text.length - 1) / text.length).coerceAtMost(
            duration - 1
        )
    }
}

internal fun Filtered.chunks(chapter: Long, limit: Int): List<EngineChunk> =
    engineRanges(text, limit).mapNotNull { range ->
        val words = text.substring(range)
        val spoken = words.spokenText()
        val steps =
            buildList<SpeechStep> {
                var i = 0
                while (i < words.length) {
                    while (i < words.length && words[i].isWhitespace()) i++
                    val start = i
                    while (i < words.length) {
                        val c = words[i++]
                        if (
                            c in "。！？!?；;…\n" ||
                                c == '.' && words.getOrNull(i)?.isWhitespace() == true ||
                                i - start >= 55 && c in "，、：, " ||
                                i - start >= 90 && !c.isHighSurrogate()
                        )
                            break
                    }
                    while (
                        i < words.length && (words[i] in "…？！!?。" || words[i] in closingMarks)
                    ) i++
                    var end = i
                    while (end > start && words[end - 1].isWhitespace()) end--
                    if (start >= end || spoken.boundary(i) <= spoken.boundary(start)) continue
                    val first = source[range.first + start]
                    val last = source[range.first + end - 1]
                    val next = source[range.first + end]
                    val until = maxOf(first + 1, minOf(next, last + 1))
                    add(SpeechStep(spoken.boundary(i), SpokenSpan(chapter, first, until)))
                }
            }
        if (steps.isEmpty()) null else EngineChunk(spoken.text, steps)
    }
