package cn.tingmo.app

import java.io.*
import java.net.URI
import java.util.zip.ZipFile
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

internal fun readEpub(file: File, fallback: String): Manuscript =
    ZipFile(file).use { zip ->
        require(zip.size() <= 20000) { "EPUB 内部文件数量过多" }
        EpubReader(zip).read(file, fallback)
    }

/** One import owns the archive read budget, chapter buffer and unresolved links. */
private class EpubReader(private val zip: ZipFile) {
    private companion object {
        const val MB = 1024 * 1024
    }

    private data class Ref(val path: String, val id: String = "") {
        fun key() = "${path.length}:$path$id"
    }

    private var budget = 48 * MB
    private var total = 0
    private val toc = linkedMapOf<Ref, String>()
    private var cover: String? = null
    private val parts = mutableListOf<Part>()
    private val body = StringBuilder()
    private var label = ""
    private var pageType = ""
    private val pending = mutableListOf<ArtMark>()
    private val chapters = mutableMapOf<Int, MutableList<ArtMark>>()
    private val anchors = mutableMapOf<String, String>()
    private val noteText = mutableMapOf<String, String>()
    private val requests = linkedMapOf<String, Ref>()
    private var count = 0

    fun read(file: File, fallback: String): Manuscript {
        val opf =
            doc("META-INF/container.xml").selectFirst("rootfile")?.attr("full-path")
                ?: error("缺少 EPUB 书籍信息")
        val info = doc(opf)
        val title =
            info.selectFirst("dc|title, metadata > title")?.text()?.trim()?.takeUnless {
                it.isEmpty() || it.equals("Unknown", true) || it.equals("Untitled", true)
            } ?: fallback
        val author = info.selectFirst("dc|creator, metadata > creator")?.text().orEmpty()
        val items = info.select("manifest > item").associateBy { it.id() }

        readContents(opf, items)
        cover = coverPath(info, items, opf)
        val guide = info.select("guide > reference").associate {
            resolve(opf, it.attr("href"))?.path to it.attr("type")
        }
        for (ref in info.select("spine > itemref")) {
            val item = items[ref.attr("idref")] ?: error("EPUB 章节索引缺失")
            if (!item.attr("media-type").contains("html")) continue
            val path = resolve(opf, item.attr("href"))?.path ?: continue
            readPage(path, title, guide[path].orEmpty())
        }
        flush()
        require(parts.isNotEmpty()) { "未找到可读章节，请使用无 DRM 的文字版 EPUB" }
        attachTrailingImages()
        loadEndnotes()
        return Manuscript(
            title.take(160),
            author.take(120),
            "EPUB",
            parts,
            BookArt(file, cover, resolveLinks()),
        )
    }

    private fun doc(path: String, html: Boolean = false): Document {
        val entry = zip.getEntry(path) ?: error("EPUB 缺少文件 ${path.take(100)}")
        val data = zip.getInputStream(entry).use { it.readLimited(minOf(6 * MB, budget)) }
        budget -= data.size
        return Jsoup.parse(
            data.inputStream(),
            null,
            "",
            if (html) Parser.htmlParser() else Parser.xmlParser(),
        )
    }

    private fun resolve(base: String, href: String): Ref? {
        if (href.isBlank()) return null
        val uri =
            try {
                URI(href.trim().replace(" ", "%20"))
            } catch (_: java.net.URISyntaxException) {
                return null
            }
        if (uri.isAbsolute || uri.rawAuthority != null || uri.rawPath.startsWith("//")) return null
        val dest = URI(null, null, "/$base", null).resolve(uri).normalize()
        return Ref(dest.path.trimStart('/'), dest.fragment.orEmpty())
    }

    private fun readContents(opf: String, items: Map<String, Element>) {
        val nav = items.values.firstOrNull { "nav" in it.attr("properties").split(" ") }
        val ncx = items.values.firstOrNull { "ncx" in it.attr("media-type") }
        for (index in listOfNotNull(nav, ncx).distinct()) {
            val path = resolve(opf, index.attr("href"))?.path ?: continue
            val contents =
                try {
                    doc(path, index == nav)
                } catch (_: IOException) {
                    continue
                } catch (_: IllegalStateException) {
                    continue
                }
            val anchors =
                if (index == nav) {
                    val root =
                        contents.select("nav").firstOrNull { it.attr("epub:type") == "toc" }
                            ?: contents
                    root.select("a[href]")
                } else contents.select("navPoint > content")
            for (a in anchors) {
                val dest = resolve(path, a.attr(if (index == nav) "href" else "src")) ?: continue
                if (zip.getEntry(dest.path) == null) continue
                val label =
                    if (index == nav) a.text()
                    else a.parent()?.selectFirst("navLabel")?.text().orEmpty()
                if (label.isNotBlank() && dest !in toc) toc[dest] = label
            }
        }
    }

    private fun coverPath(info: Document, items: Map<String, Element>, opf: String): String? {
        val coverId = info.selectFirst("metadata > meta[name=cover]")?.attr("content")
        val coverItem =
            items.values.firstOrNull { "cover-image" in it.attr("properties").split(" ") }
                ?: items[coverId]
                ?: items.values.firstOrNull {
                    it.attr("media-type").startsWith("image/") &&
                        (it.id() == "cover" ||
                            it.attr("href")
                                .substringAfterLast('/')
                                .substringBefore('.')
                                .equals("cover", true))
                }
        val href = coverItem?.attr("href")?.trim() ?: return null
        val path = resolve(opf, href)?.path ?: return null
        if (zip.getEntry(path) != null) return path
        // Some editors put "/images/..." in an OPF under OPS/ for an OPS/images/ entry.
        // Honor a valid root entry first. Only retry a single leading slash inside this ZIP.
        if (!href.startsWith('/') || href.startsWith("//")) return null
        return resolve(opf, href.drop(1))?.path?.takeIf { zip.getEntry(it) != null }
    }

    private fun Element.isNote(): Boolean {
        val tags = attr("epub:type").split(" ") + attr("role")
        return tags.any { it in setOf("footnote", "endnote", "doc-footnote", "doc-endnote") }
    }

    private fun mark(value: ArtMark) {
        require(++count <= 60000) { "EPUB 插图或链接数量过多" }
        pending.add(value)
    }

    /** Anchor offsets are based on original UTF-16 text, even when a chapter splits. */
    private fun flush() {
        val raw = body.toString()
        val first = parts.size
        Importer.appendChapterParts(label, raw, parts)
        if (pageType.isNotEmpty() && parts.size == first + 1)
            parts[first] = parts[first].copy(epubType = pageType)
        pageType = ""
        body.setLength(0)
        if (first == parts.size) return
        // Match the same character ranges after trimming and splitting long chapters.
        var cursor = 0
        for (index in first until parts.size) {
            val text = parts[index].body
            val start = raw.indexOf(text, cursor)
            val end = start + text.length
            val last = index == parts.lastIndex
            for (m in pending) {
                if (
                    m.anchor + m.width < cursor ||
                        index != first && m.anchor + m.width == cursor && m.width > 0
                )
                    continue
                if (m.anchor >= end && !last) continue
                val at = (m.anchor - start).coerceIn(0, text.length)
                val n = (m.anchor + m.width - start).coerceIn(at, text.length) - at
                when {
                    m.kind == "anchor" -> anchors.putIfAbsent(m.target, "${index+1}:$at")
                    n > 0 || m.kind == "image" ->
                        chapters
                            .getOrPut(index + 1) { mutableListOf() }
                            .add(m.copy(anchor = at, width = n))
                }
            }
            cursor = end
        }
        pending.clear()
    }

    private fun image(path: String, e: Element): String? {
        val src =
            when (e.normalName()) {
                "img" -> e.attr("src")
                "image" -> e.attr("href").ifBlank { e.attr("xlink:href") }
                "object" -> e.attr("data")
                else -> return null
            }
        if (src.length > 2048) return null
        return resolve(path, src)?.path?.takeIf { zip.getEntry(it) != null }
    }

    private fun readPage(path: String, title: String, guideType: String) {
        val page = doc(path, true)
        page.select("script,style,noscript,rt,rp,[hidden],nav,[aria-hidden=true]").remove()
        val images = page.body().select("img,image,object[type^=image/]")
        val heading = page.selectFirst("h1,h2,h3")?.text().orEmpty()
        if (images.isNotEmpty() && page.body().text().trim() == heading) {
            // Keep plate pages in reading order without adding a synthetic, billable chapter.
            mark(ArtMark(body.length, 0, "anchor", Ref(path).key()))
            for (e in images) image(path, e)?.let { src ->
                if (cover == null && parts.isEmpty() && body.isBlank()) cover = src
                mark(ArtMark(body.length, 0, "image", src, e.attr("alt").take(120), plate = true))
            }
            return
        }
        page.select("svg").forEach { svg ->
            svg.select("image").forEach {
                it.remove()
                svg.before(it)
            }
            svg.remove()
        }

        startPage(path, title, heading, page.title())
        // Do not let a heading or an embedded section classify a whole multi-page chapter.
        pageType =
            if (body.isNotBlank()) ""
            else page.body().attr("epub:type").ifBlank {
                page.body().children().singleOrNull()?.attr("epub:type").orEmpty().ifBlank { guideType }
            }
        mark(ArtMark(body.length, 0, "anchor", Ref(path).key()))
        NodeTraversor.traverse(PageVisitor(path), page.body())
        body.append('\n')
    }

    private fun startPage(path: String, title: String, heading: String, pageTitle: String) {
        val standalone = heading.ifBlank { pageTitle }.trim()
        val appendix =
            standalone != label &&
                standalone != title &&
                standalone.length <= 80 &&
                listOf("后记", "後記", "卷末语", "附录", "附錄", "译后记", "作者的话", "致谢", "Afterword", "Appendix")
                    .any { standalone.startsWith(it, true) }
        if (toc.isEmpty() || Ref(path) in toc || label.isEmpty() || appendix) {
            flush()
            label =
                toc[Ref(path)] ?: heading.ifBlank { pageTitle.ifBlank { "第 ${parts.size+1} 节" } }
        }
    }

    /** Link ranges only span a single chapter. Nested nodes need separate start positions. */
    private inner class PageVisitor(private val path: String) : NodeVisitor {
        private val starts = mutableMapOf<Element, Pair<Int, Int>>()

        override fun head(node: Node, depth: Int) {
            when (node) {
                is Element -> startElement(node)
                is TextNode -> appendText(node)
            }
        }

        private fun startElement(node: Element) {
            val id = node.id().ifBlank { if (node.normalName() == "a") node.attr("name") else "" }
            val anchor = if (id.isNotBlank()) toc[Ref(path, id)] else null
            if (anchor != null) {
                flush()
                label = anchor
            }
            if (node.isBlock || node.tagName() == "br") {
                if (body.lastOrNull() == ' ') body.setLength(body.length - 1)
                if (body.isNotEmpty() && body.last() != '\n') body.append('\n')
            }
            if (id.isNotBlank() && id.length <= 512) {
                val key = Ref(path, id).key()
                mark(ArtMark(body.length, 0, "anchor", key))
                if (node.isNote()) noteText[key] = node.text().take(3000)
            }
            image(path, node)?.let {
                mark(ArtMark(body.length, 0, "image", it, node.attr("alt").take(120)))
            }
            if (node.isNote() || node.normalName() == "a" && node.hasAttr("href"))
                starts[node] = parts.size to body.length
        }

        private fun appendText(node: TextNode) {
            val s = node.text()
            if (s.isBlank()) {
                if (body.lastOrNull()?.isWhitespace() == false) body.append(' ')
                return
            }
            total += s.length
            require(total <= 12 * MB) { "EPUB 正文过长，请分卷导入" }
            body.append(s)
        }

        override fun tail(node: Node, depth: Int) {
            if (node !is Element) return
            val (part, start) = starts.remove(node) ?: return
            val width = body.length - start
            if (parts.size != part || width <= 0) return
            if (node.isNote()) {
                mark(ArtMark(start, width, "silent"))
                return
            }
            val href = node.attr("href").trim()
            if (href.length !in 1..2048) return
            val dest = resolve(path, href)
            if (dest != null) {
                val isNote =
                    node.attr("epub:type") == "noteref" ||
                        node.attr("role") == "doc-noteref" ||
                        node.parent()?.normalName() == "sup" ||
                        node.selectFirst("sup") != null
                if (isNote) requests[dest.key()] = dest
                mark(ArtMark(start, width, if (isNote) "noteref" else "link", dest.key()))
            } else if (httpLink(href)) mark(ArtMark(start, width, "web", href))
        }
    }

    private fun attachTrailingImages() {
        if (pending.isNotEmpty()) {
            val last = parts.last().body.length
            for (m in pending) if (m.kind == "image")
                chapters.getOrPut(parts.size) { mutableListOf() }.add(m.copy(anchor = last))
        }
    }

    private fun loadEndnotes() {
        // EPUB3 sometimes places endnotes outside the spine. Resolve local references only.
        for ((path, dests) in
            requests.values
                .filter { it.id.isNotEmpty() && it.key() !in noteText }
                .groupBy { it.path }
                .entries
                .take(24)) {
            if (budget <= 0 || zip.getEntry(path) == null) continue
            val notes =
                try {
                    doc(path, true)
                } catch (_: Exception) {
                    continue
                }
            notes.select("script,style,nav,noscript").remove()
            for (dest in dests) {
                val el = notes.getElementById(dest.id) ?: continue
                val txt = el.text().ifBlank { el.parent()?.text().orEmpty() }.take(3000)
                if (txt.isNotBlank()) noteText[dest.key()] = txt
            }
        }
    }

    private fun resolveLinks(): Map<Int, List<ArtMark>> = chapters.mapValues { (_, marks) ->
        marks.mapNotNull { m ->
            when (m.kind) {
                "link",
                "noteref" -> {
                    val note = noteText[m.target]
                    val jump = anchors[m.target]
                    when {
                        !note.isNullOrBlank() -> m.copy(kind = "note", target = note)
                        jump != null -> m.copy(kind = "jump", target = jump)
                        m.kind == "noteref" -> m.copy(kind = "silent", target = "")
                        else -> null
                    }
                }
                else -> m
            }
        }
    }
}
