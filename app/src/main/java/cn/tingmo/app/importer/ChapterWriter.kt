package cn.tingmo.app

/** Same boundaries for documents, pasted text and TXT, including chapters without line breaks. */
internal class ChapterWriter(initialSize: Int = 0, private val emit: (Part) -> Unit) {
    private val pending = StringBuilder()
    private var section = 0
    var count = initialSize
        private set

    fun append(name: String, text: CharSequence) {
        var offset = 0
        while (offset < text.length) {
            val end = minOf(offset + 4096, text.length)
            pending.append(text, offset, end)
            offset = end
            while (pending.length > 8500) flush(name, boundary())
        }
    }

    fun finish(name: String) {
        if (pending.isNotEmpty()) flush(name, pending.length)
        section = 0
    }

    private fun flush(name: String, end: Int) {
        val body = pending.substring(0, end).trim()
        pending.delete(0, end)
        section++
        if (body.isEmpty()) return
        require(++count <= 30000) { "章节过多，请拆分成多个文件导入" }
        val title = when {
            name.isBlank() -> "第 $count 节"
            section == 1 -> name
            else -> "$name · $section"
        }
        emit(Part(title.take(120), body))
    }

    // Prefer a sentence boundary outside dialogue. Never split a surrogate pair.
    private fun boundary(): Int {
        val closes = ArrayDeque<Char>()
        var boundary = 0
        var fallback = 0
        for (i in 0 until 7000) {
            val c = pending[i]
            if (closes.lastOrNull() == c) closes.removeLast()
            else quotes[c]?.let { closes.addLast(it) }
            if (i < 4000) continue
            if (c in "\n。！？….!?") fallback = i + 1
            if (closes.isEmpty() && (fallback == i + 1 || c in quotes.values))
                boundary = i + 1
        }
        val end = when {
            boundary > 0 -> boundary
            fallback > 0 -> fallback
            else -> 7000
        }
        return if (pending[end - 1].isHighSurrogate()) end - 1 else end
    }

    private companion object {
        val quotes =
            mapOf('“' to '”', '「' to '」', '『' to '』', '‘' to '’', '"' to '"', '＂' to '＂')
    }
}
