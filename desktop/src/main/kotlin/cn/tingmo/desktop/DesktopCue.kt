package cn.tingmo.desktop

/**
 * [start, end) is always in the imported text, even if the spoken version has a different length.
 */
internal data class DesktopCue(
    val id: Int,
    val start: Int,
    val end: Int,
    val text: String,
    val role: String,
    val mood: String = "自然",
    val pause: Double = 0.3,
    val checked: Boolean = false,
    val speech: String = "",
)

private val quotes = mapOf('“' to '”', '「' to '」', '『' to '』', '‘' to '’', '"' to '"', '＂' to '＂')
private const val terminators = "。！？!?…"
private const val trailing = "，,、！!？?。.；;：:…"
private val abbreviations = setOf("Mr", "Mrs", "Ms", "Dr", "Prof", "Sr", "Jr", "St")

private fun String.endsSentence(i: Int): Boolean {
    if (this[i] in terminators) return true
    if (this[i] != '.' || getOrNull(i + 1)?.isWhitespace() == false) return false
    var word = i
    while (word > 0 && this[word - 1].isLetter()) word--
    return substring(word, i) !in abbreviations
}

private fun String.chunkEnd(start: Int, limit: Int): Int {
    if (limit - start <= 190) return limit
    val split =
        (start + 179 downTo start + 90).firstOrNull {
            this[it].isWhitespace() || this[it] in trailing
        }
    return validOffset(this, split?.plus(1) ?: (start + 180))
}

/** An offline first draft. Quote boundaries identify dialogue, never a person's identity. */
internal fun splitCues(body: String): List<DesktopCue> {
    val cues = mutableListOf<DesktopCue>()
    val closers = ArrayDeque<Char>()
    var from = 0
    var i = 0
    fun emit(dialogue: Boolean) {
        var end = i
        while (from < end && body[from].isWhitespace()) from++
        while (end > from && body[end - 1].isWhitespace()) end--
        // A long, unpunctuated paragraph still needs editable, speakable chunks.
        while (from < end) {
            val until = body.chunkEnd(from, end)
            val text = body.substring(from, until)
            cues += DesktopCue(cues.size + 1, from, until, text, if (dialogue) "对白" else "旁白")
            from = until
        }
        from = i
    }
    while (i < body.length) {
        val ch = body[i]
        when {
            ch == '\n' -> {
                emit(closers.isNotEmpty())
                closers.clear()
                i++
                from = i
            }
            ch == '’' &&
                body.getOrNull(i - 1)?.isLetter() == true &&
                body.getOrNull(i + 1)?.isLetter() == true -> i++
            ch == closers.lastOrNull() -> {
                closers.removeLast()
                i++
                if (closers.isEmpty()) {
                    while (i < body.length && body[i] in trailing) i++
                    emit(true)
                }
            }
            ch in quotes -> {
                if (closers.isEmpty()) emit(false)
                closers.addLast(quotes.getValue(ch))
                i++
            }
            closers.isEmpty() && body.endsSentence(i) -> {
                i++
                while (i < body.length && body[i] in terminators) i++
                emit(false)
            }
            else -> i++
        }
    }
    emit(closers.isNotEmpty())
    return cues
}
