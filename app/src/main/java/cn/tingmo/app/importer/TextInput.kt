package cn.tingmo.app

import java.io.File
import java.io.InputStreamReader
import java.io.Reader as CharacterReader
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.concurrent.CancellationException

internal const val MAX_BOOK_BYTES = 64L * 1024 * 1024
private const val LINE_BUFFER = 4096
private val chapter =
    Regex(
        """^(?:正文\s*)?(?:第\s*[零〇一二三四五六七八九十百千万亿两壹贰叁肆伍陆柒捌玖拾\d０-９廿卅]+\s*[卷章节回部篇集幕话折季]|卷[一二三四五六七八九十\d]+|(?:chapter|part|book)\s+[\divxlc]+|序章|楔子|序言|前言|引子|尾声|后记|终章|番外|大结局).{0,60}$""",
        RegexOption.IGNORE_CASE,
    )
private val numeric = Regex("""^\d{1,5}(?:[、.．:：]|\s)\s*\D.{0,40}$""")
private val md = Regex("""^#{1,3}\s+.{1,60}$""")

internal fun openText(
    file: File,
    title: String,
    encoding: String,
    custom: Regex?,
    cancel: () -> Boolean = { false },
): BookInput {
    require(file.length() in 1..MAX_BOOK_BYTES) { "请选择 64 MB 以内的非空文件" }
    val specified = if (encoding != "自动") Charset.forName(encoding) else file.inputStream().use {
        val first = it.read()
        val second = it.read()
        when {
            first == 255 && second == 254 -> Charsets.UTF_16LE
            first == 254 && second == 255 -> Charsets.UTF_16BE
            first == 239 && second == 187 && it.read() == 191 -> Charsets.UTF_8
            else -> null
        }
    }
    fun open(charset: Charset, strict: Boolean = false): BookInput {
        val layout = TextLayout(custom, cancel, fileInput = true)
        val reader = if (strict) InputStreamReader(file.inputStream(), charset.newDecoder())
            else file.reader(charset)
        reader.use { layout.scan(it) }
        return BookInput(title.trim().take(160), "", "TXT · ${charset.name()}", source = file) { emit ->
            file.reader(charset).use { layout.parse(it, emit) }
        }
    }
    if (specified != null) return open(specified)
    // Validate the whole stream, including a multibyte character split across read buffers.
    return try {
        open(Charsets.UTF_8, strict = true)
    } catch (_: CharacterCodingException) {
        open(Charset.forName("GB18030"))
    }
}

internal fun textInput(title: String, format: String, custom: Regex?, raw: String): BookInput {
    val layout = TextLayout(custom, { false }, fileInput = false)
    raw.reader().use { layout.scan(it) }
    return BookInput(title.trim().take(160).ifBlank { "未命名" }, "", format) { emit ->
        raw.reader().use { layout.parse(it, emit) }
    }
}

/** Scan once for encoding and the book-wide heading rule. A single line may span the whole file. */
private class TextLayout(
    private val custom: Regex?,
    private val cancel: () -> Boolean,
    private val fileInput: Boolean,
) {
    private val rules = listOf(chapter, md, numeric)
    private var selected = chapter
    private var hasHeading = false
    // Retain only the right trim point of oversized lines, never an unbounded run of spaces.
    private val trimmedEnds = mutableMapOf<Int, Int>()

    private inline fun walk(
        reader: CharacterReader,
        char: (Char) -> Unit,
        end: () -> Unit,
    ): Int {
        val buffer = CharArray(16384)
        var decoded = 0
        var first = true
        var cr = false
        while (true) {
            if (cancel()) throw CancellationException("已停止导入")
            val n = reader.read(buffer)
            if (n < 0) break
            decoded += n
            for (i in 0 until n) {
                val c = buffer[i]
                if (first) {
                    first = false
                    if (fileInput && c == '\uFEFF') {
                        decoded--
                        continue
                    }
                }
                if (c == '\r' || c == '\n') {
                    if (!cr || c != '\n') end()
                } else char(c)
                cr = c == '\r'
            }
        }
        end()
        return decoded
    }

    fun scan(reader: CharacterReader) {
        val hits = IntArray(rules.size)
        val previous = IntArray(rules.size) { -1000 }
        var offset = 0
        var row = 0
        var width = 0
        var start = -1
        var last = 0
        var invalid = 0
        var nul = false
        val sample = StringBuilder()
        val decoded = walk(reader, { c ->
            if (c == '\uFFFD') invalid++
            if (c == '\u0000') nul = true
            if (!c.isWhitespace()) {
                if (start < 0) start = width
                last = width + 1
            }
            width++
            if (start >= 0 && sample.length < 500) sample.append(c)
        }, {
            if (width > LINE_BUFFER && last < width) trimmedEnds[row] = last
            if (start >= 0 && last - start <= 500) {
                val text = sample.substring(0, last - start)
                if (custom != null) {
                    if (!hasHeading && custom.matches(text)) hasHeading = true
                } else {
                    if (!hasHeading && text.length <= 100 && chapter.matches(text)) hasHeading = true
                    if (width <= 100) {
                        for (i in rules.indices) {
                            if (offset - previous[i] >= 450 && rules[i].matches(text)) {
                                previous[i] = offset
                                hits[i]++
                            }
                        }
                    }
                }
            }
            row++
            offset += width + 1
            width = 0
            start = -1
            last = 0
            sample.setLength(0)
        })
        if (fileInput) require(!nul && invalid <= decoded / 1000) {
            "无法识别文本，请指定编码或选择 TXT、EPUB 文件"
        }
        val best = rules.indices.maxBy { hits[it] }
        selected = if (rules[best] == numeric && hits[best] < 2) chapter else rules[best]
        if (selected != chapter && hits[best] > 0) hasHeading = true
    }

    private fun isHeading(text: String): Boolean =
        if (custom != null) text.length <= 500 && custom.matches(text)
        else text.length <= 100 && (selected.matches(text) || selected != chapter && chapter.matches(text))

    fun parse(reader: CharacterReader, emit: (Part) -> Unit) {
        val writer = ChapterWriter(emit = emit)
        var name = if (hasHeading) "前言" else ""
        var titled = false
        var body = false
        fun finish() {
            if (titled && !body) writer.append(name, name)
            writer.finish(name)
            body = false
        }
        val line = StringBuilder()
        var continued = false
        var row = 0
        var width = 0
        var limit = trimmedEnds[row] ?: Int.MAX_VALUE
        fun consume(more: Boolean) {
            val text = if (continued || more) line.toString() else line.toString().trimEnd()
            line.setLength(0)
            if (text.isEmpty()) return
            if (!continued && !more && isHeading(text)) {
                finish()
                // A number in a heading never determines the insertion order or identity.
                name = text.trimStart('#', ' ')
                titled = true
            } else {
                if (body && !continued) writer.append(name, "\n")
                writer.append(name, text)
                body = true
            }
            continued = more
        }
        walk(reader, { c ->
            if (width++ < limit && (continued || line.isNotEmpty() || !c.isWhitespace())) {
                if (line.length == LINE_BUFFER) consume(true)
                line.append(c)
            }
        }, {
            consume(false)
            row++
            width = 0
            limit = trimmedEnds[row] ?: Int.MAX_VALUE
        })
        finish()
        require(writer.count > 0) { "没有找到正文" }
    }
}
