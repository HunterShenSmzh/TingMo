package cn.tingmo.app

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element

/** Conservative alternatives for legacy fields without a declarative equivalent. */
internal object SourceFallback {
    private val groups =
        listOf(
            "data",
            "result",
            "results",
            "rows",
            "list",
            "items",
            "records",
            "page",
            "info",
            "book",
        )
    private val bookLists = listOf("books", "bookList", "book_list", "search", "docs") + groups
    private val catalogs =
        listOf("chapters", "chapterList", "chapter_list", "bookChapters", "volumes", "catalog") +
            groups

    private fun nodes(root: Any, keys: List<String>): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        var budget = 50000
        fun visit(item: Any?, depth: Int) {
            if (depth > 7 || --budget < 0) return
            when (item) {
                is JSONArray ->
                    for (i in 0 until item.length()) {
                        if (budget <= 0) break
                        visit(item.opt(i), depth + 1)
                    }
                is JSONObject -> {
                    out.add(item)
                    keys.forEach { name -> if (item.has(name)) visit(item.opt(name), depth + 1) }
                }
            }
        }
        visit(root, 0)
        return out
    }

    private val chapterNumber = Regex("""^第[0-9０-９一二三四五六七八九十百千零〇两]{1,12}[章节回篇集]""")

    fun catalogIndex(doc: Element, address: okhttp3.HttpUrl): String {
        return doc.select("a[href]")
            .take(200)
            .filter {
                it.text().trim() in setOf("目录", "作品目录", "全部章节", "章节目录", "查看目录", "完整目录", "全部目录")
            }
            .mapNotNull { address.resolve(it.attr("href")) }
            .filter {
                it.host == address.host && it != address && it.fragment == null && it.query == null
            }
            .distinct()
            .singleOrNull()
            ?.toString()
            .orEmpty()
    }

    fun rows(doc: Any, chapter: Boolean): List<Any> {
        if (doc !is Element)
            return nodes(doc, if (chapter) catalogs else bookLists).filter {
                title(it, chapter).isNotEmpty() && url(it, chapter).isNotEmpty()
            }
        if (chapter) {
            val known =
                doc.select(
                        "#list dd a[href], #list li a[href], #chapterlist a[href], #chapters a[href], " +
                            ".chapter-list a[href], .chapterlist a[href], .chapters a[href], .listmain dd a[href], " +
                            ".catalog a[href], .volume dd a[href], .book-list dd a[href], #dir a[href], [itemprop=hasPart] a[href]"
                    )
                    .filterNot { navigation(it.text()) }
            if (known.isNotEmpty()) return known
            // With no named list, require several numbered links sharing one container.
            val numbered =
                doc.select("a[href]").take(30000).filter {
                    val label = it.selectFirst("h2,h3,h4")?.text() ?: it.text()
                    label.length <= 120 && chapterNumber.containsMatchIn(label.trim())
                }
            if (numbered.size < 3) return emptyList()
            val groups = numbered.groupBy { it.parent()?.parent() }
            val shared = groups.values.filter { it.size >= 3 }
            if (shared.size == 1) return shared.single()
            val stems = numbered.groupBy {
                it.attr("href").trimEnd('/').substringBefore('?').substringBeforeLast('/', "")
            }
            return stems
                .filter { it.key.isNotBlank() && it.value.size >= 4 }
                .values
                .singleOrNull()
                .orEmpty()
        }
        return doc.select(
                ".bookbox, .book-item, .book, .book-list li, .book-list tr, .booklist li, .search-result li, " +
                    ".search-list li, .result-item, .result-list li, article, tr, li:has(.author), li:has(.bookname)"
            )
            .filter { it.selectFirst("a[href]") != null }
    }

    private fun navigation(text: String) =
        text.isBlank() ||
            text.trim() in
                setOf(
                    "首页",
                    "下一页",
                    "上一页",
                    "尾页",
                    "上一章",
                    "下一章",
                    "返回目录",
                    "返回书页",
                    "目录",
                    "登录",
                    "注册",
                    "详情",
                    "阅读",
                    "立即阅读",
                )

    private fun anchor(row: Element, chapter: Boolean): Element? {
        if (row.normalName() == "a" && row.hasAttr("href")) return row
        if (!chapter)
            row.selectFirst(
                    ".book-title a[href], .bookname a[href], .name a[href], .title a[href], h2 a[href], h3 a[href], h4 a[href], .s2 a[href]"
                )
                ?.let {
                    return it
                }
        return row.select("a[href]").firstOrNull { !navigation(it.text()) }
    }

    fun url(row: Any, chapter: Boolean): String =
        when {
            row is Element -> anchor(row, chapter)?.attr("href").orEmpty()
            chapter -> row.fields("chapterUrl", "chapter_url", "readUrl", "url", "href", "link")
            else -> row.fields("bookUrl", "book_url", "detailUrl", "url", "href", "link")
        }

    fun title(row: Any, chapter: Boolean): String =
        when {
            row is Element ->
                anchor(row, chapter)
                    ?.let { it.text().ifBlank { it.attr("title") } }
                    ?.takeUnless(::navigation)
                    .orEmpty()
            chapter ->
                row.fields(
                    "chapterName",
                    "chapter_name",
                    "chapterTitle",
                    "chapter_title",
                    "title",
                    "name",
                )
            else -> row.fields("bookName", "book_name", "bookname", "title", "name", "novelName")
        }

    fun toc(doc: Any): String =
        if (doc is Element) {
            doc.select("a[href]")
                .take(150)
                .firstOrNull {
                    it.text().trim() in setOf("章节目录", "查看目录", "全部章节", "完整目录", "查看全部章节", "全部目录")
                }
                ?.attr("href")
                .orEmpty()
        } else
            nodes(doc, groups)
                .firstNotNullOfOrNull {
                    it.fields("tocUrl", "catalogUrl", "chaptersUrl", "chapterListUrl").ifBlank {
                        null
                    }
                }
                .orEmpty()

    fun body(doc: Any): String {
        val text =
            if (doc is Element) {
                doc.selectFirst(
                        "#chaptercontent, #chapterContent, #content, main .content, .chapter-content, .chapterContent, .read-content, .readcontent, .txtnav, [itemprop=articleBody], article, main[id]"
                    )
                    ?.paragraphs()
                    .orEmpty()
            } else
                nodes(doc, groups)
                    .firstNotNullOfOrNull {
                        it.fields("chapterContent", "chapter_content", "content", "body", "text")
                            .ifBlank { null }
                    }
                    .orEmpty()
        check(text.length >= 32 && !text.take(200).matches(Regex("[a-zA-Z0-9+=/_-]{100,}"))) {
            "未识别到可读正文，可能需要专用脚本"
        }
        return text
    }
}
