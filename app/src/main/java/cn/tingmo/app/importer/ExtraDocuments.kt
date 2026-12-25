package cn.tingmo.app

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.Base64
import java.util.zip.ZipFile
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

/**
 * Parse local markup only. No script execution, remote requests, or reads relative to a book path.
 */
internal object ExtraDocuments {
    private const val MB = EXTRA_MB
    private val headers = setOf("h1", "h2", "h3", "h4", "h5", "h6")
    private val sections =
        setOf(
            "p",
            "div",
            "br",
            "li",
            "tr",
            "section",
            "article",
            "blockquote",
            "hr",
            "pre",
            "v",
            "stanza",
            "text-author",
            "subtitle",
            "empty-line",
            "mbp:pagebreak",
            "pagebreak",
        )
    private val imageType = Regex("""image/(?:png|jpeg|jpg|webp|gif)""", RegexOption.IGNORE_CASE)

    private fun doc(raw: ByteArray, xml: Boolean, encoding: String = "自动"): Document {
        require(raw.size <= 16 * MB && raw.count { it == 60.toByte() } <= 260000) {
            "文档过大或标签过多，请分卷导入"
        }
        val charset =
            when {
                encoding != "自动" -> Charset.forName(encoding).name()
                raw.take(2).let {
                    it == listOf((-1).toByte(), (-2).toByte()) ||
                        it == listOf((-2).toByte(), (-1).toByte())
                } -> null
                String(raw, 0, minOf(4096, raw.size), Charsets.ISO_8859_1).let {
                    it.contains("charset", true) || it.contains("encoding=", true)
                } -> null
                else -> {
                    val result =
                        Charsets.UTF_8.newDecoder()
                            .decode(ByteBuffer.wrap(raw), java.nio.CharBuffer.allocate(8192), true)
                    if (result.isError) "GB18030" else "UTF-8"
                }
            }
        val parser = if (xml) Parser.xmlParser() else Parser.htmlParser()
        return Jsoup.parse(raw.inputStream(), charset, "", parser)
    }

    private fun Element.attrLocal(name: String): String =
        attributes()
            .firstOrNull { it.key.substringAfterLast(':').equals(name, true) }
            ?.value
            .orEmpty()

    private fun Node.local() = nodeName().substringAfterLast(':').lowercase()

    private fun base64(value: String): ByteArray? {
        if (value.length > 6 * MB) return null
        return try {
            Base64.getDecoder().decode(value.filterNot { it.isWhitespace() })
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun html(file: File, book: ExtraBook, encoding: String) {
        require(file.length() <= 12L * MB) { "单个 HTML 请控制在 12 MB 以内" }
        markup(file.readBytes(), book, encoding)
    }

    fun markup(
        raw: ByteArray,
        book: ExtraBook,
        encoding: String,
        image: ((Element) -> String?)? = null,
    ) {
        val page = doc(raw, false, encoding)
        if (book.format == "HTML" && page.title().isNotBlank()) book.name = page.title()
        if (book.author.isBlank())
            book.author = page.selectFirst("meta[name=author]")?.attr("content").orEmpty()
        page
            .select(
                "script,style,link,noscript,iframe,object,embed,canvas,svg,form,nav,template,rt,rp,[hidden],[aria-hidden=true]"
            )
            .remove()
        var serial = 0
        traverse(page.body(), book, emptyMap(), false) { e ->
            val src = e.attr("src")
            if (!src.startsWith("data:", true)) image?.invoke(e)
            else {
                val comma = src.indexOf(',')
                if (
                    comma !in 10..48 ||
                        !src.substring(5, comma).endsWith(";base64", true) ||
                        !imageType.matches(src.substring(5, comma).substringBefore(';'))
                )
                    null
                else base64(src.substring(comma + 1))?.let { book.embed("data-${++serial}", it) }
            }
        }
    }

    fun fb2(file: File, book: ExtraBook, encoding: String) {
        require(file.length() <= 16L * MB) { "单个 FB2 请控制在 16 MB 以内" }
        val page = doc(file.readBytes(), true, encoding)
        val root =
            page.children().firstOrNull { it.local() == "fictionbook" }
                ?: error("没有找到 FictionBook 文档")
        val info = root.getAllElements().firstOrNull { it.local() == "title-info" }
        info
            ?.children()
            ?.firstOrNull { it.local() == "book-title" }
            ?.text()
            ?.takeIf { it.isNotBlank() }
            ?.let { book.name = it }
        book.author =
            info
                ?.children()
                ?.filter { it.local() == "author" }
                ?.joinToString("、") { person ->
                    person
                        .children()
                        .filter { it.local() in listOf("first-name", "middle-name", "last-name") }
                        .joinToString(" ") { it.text() }
                        .ifBlank {
                            person
                                .children()
                                .firstOrNull { it.local() == "nickname" }
                                ?.text()
                                .orEmpty()
                        }
                }
                .orEmpty()
        val binary = mutableMapOf<String, String>()
        for (e in root.children()) if (
            e.local() == "binary" && imageType.matches(e.attr("content-type"))
        ) {
            val id = e.id()
            if (id.isEmpty() || id.length > 300 || id in binary) continue
            val bytes = base64(e.wholeText()) ?: continue
            book.embed(id, bytes)?.let { binary[id] = it }
        }
        fun key(e: Element) = binary[e.attrLocal("href").removePrefix("#")]
        book.cover =
            info
                ?.getAllElements()
                ?.firstOrNull { it.local() == "image" && it.parent()?.local() == "coverpage" }
                ?.let(::key)
        val bodies = root.children().filter { it.local() == "body" }
        fun notes(body: Element) =
            body.attr("name").lowercase() in listOf("notes", "comments", "footnotes")
        val notes = mutableMapOf<String, String>()
        for (body in bodies.filter(::notes)) {
            for (e in body.getAllElements()) if (
                e.local() == "section" && e.id().isNotEmpty() && e.id().length <= 512
            )
                notes[e.id()] = e.text().take(3000)
        }
        for (body in bodies.filterNot(::notes)) traverse(body, book, notes, true, ::key)
    }

    private fun traverse(
        root: Element,
        book: ExtraBook,
        notes: Map<String, String>,
        fb2: Boolean,
        image: (Element) -> String?,
    ) {
        val links = mutableMapOf<Element, Int>()
        var skip = -1
        NodeTraversor.traverse(
            object : NodeVisitor {
                override fun head(node: Node, depth: Int) {
                    if (skip >= 0) return
                    require(depth < 512) { "文档嵌套层级过多" }
                    when (node) {
                        is TextNode -> {
                            val text = node.wholeText
                            if (node.parent()?.local() == "pre") {
                                text.lineSequence().forEach { book.newLine(it) }
                            } else book.text(text)
                        }
                        is Element -> {
                            val tag = node.local()
                            if (
                                node.hasAttr("style") &&
                                    node
                                        .attr("style")
                                        .replace(" ", "")
                                        .contains("display:none", true)
                            ) {
                                skip = depth
                                return
                            }
                            if ((fb2 && tag == "title") || (!fb2 && tag in headers)) {
                                book.heading(node.text())
                                skip = depth
                            } else if (tag in sections) book.end()
                            val id = node.id()
                            if (id.isNotEmpty() && id.length <= 512)
                                book.mark(ArtMark(book.offset, 0, "anchor", id))
                            when (tag) {
                                "img",
                                "image" ->
                                    image(node)?.let {
                                        book.mark(
                                            ArtMark(
                                                book.offset,
                                                0,
                                                "image",
                                                it,
                                                node.attr("alt").take(120),
                                            )
                                        )
                                    }
                                "a" -> links[node] = book.offset
                            }
                        }
                    }
                }

                override fun tail(node: Node, depth: Int) {
                    if (skip >= 0) {
                        if (skip == depth) skip = -1
                        return
                    }
                    if (node !is Element) return
                    val tag = node.local()
                    if (tag in sections) book.end()
                    if (tag == "a") {
                        val at = links.remove(node) ?: return
                        val href = node.attrLocal("href")
                        if (href.startsWith("#")) {
                            val id = href.drop(1)
                            val note = notes[id]
                            when {
                                note != null -> book.link(at, note, "note")
                                node.attr("type") == "note" -> book.link(at, "", "silent")
                                else -> book.link(at, id, "ref")
                            }
                        } else book.link(at, href)
                    }
                }
            },
            root,
        )
    }

    private val headingStyle =
        Regex("""(?:heading|标题|章标题)\s*[1-6一二三四五六]?""", RegexOption.IGNORE_CASE)

    fun docx(file: File, book: ExtraBook) {
        ZipFile(file).use { zip ->
            require(zip.size() <= 20000) { "DOCX 内部文件过多" }
            fun xml(path: String, limit: Int): Document? {
                val item = zip.getEntry(path) ?: return null
                require(item.size in 1L..limit.toLong()) { "DOCX 中的 $path 过大" }
                return zip.getInputStream(item).use { doc(it.readLimited(limit), true) }
            }
            xml("docProps/core.xml", MB)?.let { info ->
                info
                    .getAllElements()
                    .firstOrNull { it.local() == "title" }
                    ?.text()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { book.name = it }
                book.author =
                    info.getAllElements().firstOrNull { it.local() == "creator" }?.text().orEmpty()
            }
            val identifiers = mutableSetOf<String>()
            xml("word/styles.xml", 2 * MB)?.getAllElements()?.forEach { e ->
                if (
                    e.local() == "style" &&
                        e.children().any {
                            it.local() == "name" && headingStyle.matches(it.attrLocal("val"))
                        }
                )
                    identifiers += e.attrLocal("styleId")
            }
            val rels =
                xml("word/_rels/document.xml.rels", 2 * MB)
                    ?.getAllElements()
                    ?.filter { it.local() == "relationship" }
                    ?.associate { it.attr("Id") to it.attr("Target") }
                    .orEmpty()
            val footnotes = mutableMapOf<String, String>()
            for (which in listOf("footnote", "endnote")) {
                xml("word/${which}s.xml", 2 * MB)?.getAllElements()?.forEach { e ->
                    if (e.local() == which)
                        footnotes[which + e.attrLocal("id")] = e.text().take(3000)
                }
            }
            val root = zip.getEntry("word/document.xml") ?: error("无法找到 DOCX 正文")
            require(root.size in 1L..24L * MB) { "DOCX 正文 XML 超过 24 MB，请分卷导入" }
            val pics = mutableMapOf<String, String?>()
            var budget = 10 * MB
            fun photo(target: String): String? {
                if (target in pics) return pics[target]
                if (!target.startsWith("media/") || ".." in target || budget <= 0) return null
                val entry = zip.getEntry("word/$target") ?: return null
                if (entry.size !in 1L..minOf(4 * MB, budget).toLong()) return null
                budget -= entry.size.toInt()
                val image =
                    zip.getInputStream(entry).use {
                        book.embed(target, it.readLimited(entry.size.toInt()))
                    }
                pics[target] = image
                return image
            }
            zip.getInputStream(root).use { stream ->
                WordBody(book, identifiers, rels, footnotes, ::photo).parse(stream)
            }
        }
    }
}
