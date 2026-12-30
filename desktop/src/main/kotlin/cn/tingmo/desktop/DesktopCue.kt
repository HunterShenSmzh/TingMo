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
    val delivery: String? = null,
)

private val quotes = mapOf('“' to '”', '「' to '」', '『' to '』', '‘' to '’', '"' to '"', '＂' to '＂')
private const val terminators = "。！？!?…"
private const val trailing = "，,、！!？?。.；;：:…"
private val abbreviations = setOf("Mr", "Mrs", "Ms", "Dr", "Prof", "Sr", "Jr", "St")
private val naming =
    Regex(
        """(?:称之?为|名为|命名为|叫作|叫做|所谓的?|名叫|代号是?|指的是|被誉为|题为|绰号是?|[这那](?:就是|就?叫)|(?:像是|仿佛|好似|好像)在问)$"""
    )
private val publication =
    Regex("""^的(?:动画化|影视化|电影版|动画版|漫画版|续集|单行本|中文译本|原作者|作者|出版|封面|插画|改编|连载|第.{1,6}卷)""")
private val qualifier =
    Regex(
        """^(?:标签|开头的|字样|的(?:观点|说法|主张|称号|称谓|称呼|字样|技能|招式|标记|意思|定义|按钮|菜单|名字|名称|制度|想法|含义|词语|单词|标题|标识))"""
    )
private val reference = Regex("""^[这那](?:一个|个|一)(?:词|单词|名词|术语|字眼|说法|名字|名称|称呼|称号|称谓)""")

private fun String.isQuotedTerm(start: Int, end: Int, continuesList: Boolean): Boolean {
    if (end - start !in 2..60 || quotes[this[start]] != this[end - 1]) return false
    val after = substring(end, minOf(end + 12, length))
    if (publication.containsMatchIn(after.trimStart())) return true
    if (substring(start, end).any { it in terminators }) return false
    return continuesList ||
        naming.containsMatchIn(substring(maxOf(0, start - 12), start).trimEnd()) ||
        qualifier.containsMatchIn(after.trimStart()) ||
        reference.containsMatchIn(after.trimStart(' ', '　', '\t'))
}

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
    var previousTermEnd = -1
    fun emit(dialogue: Boolean, quoteEnd: Int = -1) {
        var end = i
        while (from < end && body[from].isWhitespace()) from++
        while (end > from && body[end - 1].isWhitespace()) end--
        val term =
            dialogue &&
                quoteEnd > from &&
                body.isQuotedTerm(from, quoteEnd, previousTermEnd == from)
        // A long, unpunctuated paragraph still needs editable, speakable chunks.
        while (from < end) {
            val until = body.chunkEnd(from, end)
            val text = body.substring(from, until)
            if (text.codePoints().anyMatch(Character::isLetterOrDigit)) {
                cues +=
                    DesktopCue(
                        cues.size + 1,
                        from,
                        until,
                        text,
                        if (dialogue && !term) "对白" else "旁白",
                    )
                previousTermEnd =
                    if (term && (text.last() in quotes.values || text.last() == '、')) until else -1
            } else if (cues.isNotEmpty() && (dialogue || '…' in text)) {
                // Keep reactions in the original text. A pause never needs a voice, a fee or a
                // role.
                val previous = cues.last()
                cues[cues.lastIndex] = previous.copy(pause = maxOf(previous.pause, 0.4))
            }
            from = until
        }
        from = i
    }
    var nextQuote = -1
    var expected: Char? = null
    while (i < body.length) {
        val ch = body[i]
        when {
            ch == '\n' -> {
                emit(closers.isNotEmpty())
                i++
                from = i
                // A quote can continue across paragraphs. A new opening quote or a missing
                // closer should not turn the rest of the chapter into dialogue.
                if (closers.isNotEmpty()) {
                    val closer = closers.last()
                    if (closer != expected || nextQuote < i) {
                        nextQuote = body.indexOfAny((quotes.keys + closer).toCharArray(), i)
                        expected = closer
                    }
                    if (
                        nextQuote < 0 ||
                            body[nextQuote] != closer ||
                            closer in quotes.keys && body.getOrNull(i) == closer
                    )
                        closers.clear()
                }
            }
            ch == '’' &&
                body.getOrNull(i - 1)?.isLetter() == true &&
                body.getOrNull(i + 1)?.isLetter() == true -> i++
            ch == closers.lastOrNull() -> {
                closers.removeLast()
                i++
                if (closers.isEmpty()) {
                    val quoteEnd = i
                    var tail = i
                    while (
                        tail < body.length && body[tail] != '\n' && body[tail].isWhitespace()
                    ) tail++
                    val first = tail
                    while (
                        tail < body.length &&
                            body[tail] in trailing &&
                            !(body[tail] == '.' && body.getOrNull(tail + 1)?.isDigit() == true)
                    ) tail++
                    if (tail > first) i = tail
                    emit(true, quoteEnd)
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
