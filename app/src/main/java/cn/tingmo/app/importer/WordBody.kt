package cn.tingmo.app

import java.io.InputStream
import java.io.InputStreamReader
import java.io.PushbackInputStream
import java.io.Reader
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

// Parse one paragraph at a time. Word can emit hundreds of formatting tags per line.
internal class WordBody(
    private val book: ExtraBook,
    private val headings: Set<String>,
    private val targets: Map<String, String>,
    private val notes: Map<String, String>,
    private val image: (String) -> String?,
) : DefaultHandler() {
    private data class Run(val kind: String, val value: String, val link: String?)

    private val runs = mutableListOf<Run>()
    private var level = 0
    private var ignored = 0
    private var paragraph = 0
    private var title = false
    private var hyperlink: String? = null
    private var text: StringBuilder? = null
    private var chars = 0
    private var tags = 0

    override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
        error("不读取 DOCX 外部实体")

    private fun Attributes.attr(key: String): String {
        for (i in 0 until length) if (getQName(i).substringAfterLast(':') == key) return getValue(i)
        return ""
    }

    override fun startElement(uri: String?, localName: String?, qName: String, a: Attributes) {
        require(++level <= 256 && ++tags <= 2_000_000) { "DOCX 的结构过于复杂" }
        if (ignored > 0) return
        val tag = qName.substringAfterLast(':').lowercase()
        if (tag == "del" || tag == "movefrom" || tag == "fallback") {
            ignored = level
            return
        }
        if (tag == "p" && paragraph == 0) {
            paragraph = level
            title = false
            hyperlink = null
            chars = 0
            runs.clear()
        }
        if (paragraph == 0) return
        require(runs.size <= 100000) { "DOCX 段落过于复杂" }
        when (tag) {
            "pstyle" -> {
                val style = a.attr("val")
                if (style in headings || heading.matches(style)) title = true
            }
            "outlinelvl" -> if ((a.attr("val").toIntOrNull() ?: 9) < 6) title = true
            "hyperlink" -> hyperlink = targets[a.attr("id")]
            "t" -> text = StringBuilder()
            "br",
            "cr" -> runs += Run("end", "", null)
            "tab" -> runs += Run("t", " ", null)
            "blip",
            "imagedata" ->
                targets[a.attr(if (tag == "blip") "embed" else "id")]?.let {
                    runs += Run("image", it, null)
                }
            "footnotereference",
            "endnotereference" -> {
                val id = a.attr("id")
                notes[tag.removeSuffix("reference") + id]?.let {
                    runs += Run("note", "〔${id.take(6)}〕", it)
                }
            }
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        val builder = text ?: return
        chars += length
        require(chars <= 1024 * 1024) { "DOCX 单段过长" }
        if (ignored == 0) builder.append(ch, start, length)
    }

    override fun endElement(uri: String?, localName: String?, qName: String) {
        if (ignored == 0 && paragraph != 0)
            when (qName.substringAfterLast(':').lowercase()) {
                "t" -> {
                    text?.let { runs += Run("t", it.toString(), hyperlink) }
                    text = null
                }
                "hyperlink" -> hyperlink = null
                "p" ->
                    if (level == paragraph) {
                        if (title)
                            book.heading(
                                runs.filter { it.kind == "t" }.joinToString("") { it.value }
                            )
                        else {
                            book.end()
                            for (r in runs) when (r.kind) {
                                "end" -> book.end()
                                "image" ->
                                    image(r.value)?.let {
                                        book.mark(ArtMark(book.offset, 0, "image", it))
                                    }
                                else -> {
                                    val from = book.offset
                                    book.text(r.value)
                                    r.link?.let {
                                        book.link(from, it, if (r.kind == "note") "note" else "web")
                                    }
                                }
                            }
                            book.end()
                        }
                        paragraph = 0
                    } else book.end()
            }
        if (ignored == level) ignored = 0
        level--
    }

    fun parse(input: InputStream) {
        val head = PushbackInputStream(input.buffered(), 3)
        val first = head.read()
        val second = head.read()
        val encoding =
            when {
                first == 255 && second == 254 -> Charsets.UTF_16LE
                first == 254 && second == 255 -> Charsets.UTF_16BE
                first == 239 && second == 187 && head.read() == 191 -> Charsets.UTF_8
                else -> {
                    require(first >= 0 && second >= 0)
                    head.unread(second)
                    head.unread(first)
                    Charsets.UTF_8
                }
            }
        val reader =
            object : Reader() {
                private val data = InputStreamReader(head, encoding)
                private var total = 0
                private var tail = ""

                override fun read(dst: CharArray, off: Int, len: Int): Int {
                    val n = data.read(dst, off, len)
                    if (n > 0) {
                        total += n
                        require(total <= 24 * 1024 * 1024) { "DOCX 正文超过上限" }
                        val block = tail + String(dst, off, n)
                        require("<!DOCTYPE" !in block && "<!ENTITY" !in block) {
                            "DOCX 不允许包含外部实体声明"
                        }
                        tail = block.takeLast(9)
                    }
                    return n
                }

                override fun close() = data.close()
            }
        reader.use {
            val factory =
                SAXParserFactory.newInstance().apply {
                    isNamespaceAware = false
                    isValidating = false
                }
            factory.newSAXParser().parse(InputSource(it), this)
        }
    }

    companion object {
        private val heading =
            Regex("""(?:heading|标题|章标题)\s*[1-6一二三四五六]?""", RegexOption.IGNORE_CASE)
    }
}
