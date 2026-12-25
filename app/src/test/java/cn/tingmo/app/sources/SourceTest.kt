package cn.tingmo.app

import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun fixtureSource() =
    SourceRule(
        mapOf(
            "name" to "本地测试",
            "base" to "https://books.example/",
            "search" to "/find?q={{key}}&p={{page}}",
            "items" to ".row",
            "title" to "a",
            "author" to "span",
            "link" to "a",
            "bookTitle" to "h1",
            "intro" to ".intro",
            "toc" to "#catalog",
            "chapters" to "li a",
            "nextToc" to "#more",
            "body" to "#content",
            "remove" to ".advert",
            "nextBody" to ".next",
        )
    )

class SourceTest {
    private val rule = fixtureSource()

    @Test
    fun nativeAndLegacyJsonRulesImportWithExplicitRejections() {
        val legacy =
            JSONObject()
                .put("bookSourceName", "规则")
                .put("bookSourceUrl", "https://legacy.example/")
                .put("searchUrl", "/find?q={{key}}")
                .put(
                    "ruleSearch",
                    JSONObject()
                        .put("bookList", "class.row")
                        .put("name", "tag.a.0@text")
                        .put("bookUrl", "tag.a.0@href"),
                )
                .put(
                    "ruleToc",
                    JSONObject()
                        .put("chapterList", "-id.list@tag.a")
                        .put("chapterName", "text")
                        .put("chapterUrl", "href")
                        .toString(),
                )
                .put("ruleContent", JSONObject().put("content", "@css:#content@html"))
        val active = JSONObject(legacy.toString()).put("jsLib", "not supported")
        val badPath =
            JSONObject(legacy.toString())
                .put("ruleContent", JSONObject().put("content", "//div/text()"))
        val image = JSONObject(legacy.toString()).put("bookSourceType", 2)
        val result =
            parseSourceProfiles(
                JSONArray()
                    .put(rule.json())
                    .put(legacy)
                    .put(active)
                    .put(badPath)
                    .put(image)
                    .toString()
            )
        assertEquals(3, result.errors.size)
        assertEquals(2, result.accepted.size)
        val imported = result.accepted.last()
        assertEquals("#content", imported["body"])
        assertEquals("#list a", imported["chapters"])
        assertTrue(imported.reverse)
        assertEquals(".row", imported["items"])
        assertEquals("a", imported["link"])
        assertEquals("a", imported["title"])
        assertEquals(rule, parseSourceProfiles(rule.json().toString()).accepted.single())
        assertThrows(IllegalArgumentException::class.java) {
            parseSourceProfiles("[".repeat(20000))
        }
    }

    @Test
    fun disallowsOtherOriginsCredentialsAndPrivateNetworks() {
        for (uri in
            listOf(
                "http://books.example/a",
                "https://x.books.example/a",
                "//else.example/x",
                "file:///data/example",
                "javascript:void(0)",
                "https://books.example:444/a",
                "https://user@books.example/",
                "/page?token=test-only",
                "/page?api_key=test-only",
                "#hidden",
            )) {
            assertThrows(IllegalArgumentException::class.java) { rule.link(rule.base, uri) }
        }
        for (base in
            listOf(
                "https://127.0.0.1/",
                "https://localhost/",
                "https://home.local/",
                "https://[::1]/",
            )) {
            assertThrows(IllegalArgumentException::class.java) {
                SourceRule(rule.fields + ("base" to base)).validate()
            }
        }
        for (css in
            listOf("div:matches(.*)", "a[href~=.*]", "//x", "<js>example</js>", "@get:{x}")) {
            assertThrows(IllegalArgumentException::class.java) {
                SourceRule(rule.fields + ("body" to css)).validate()
            }
        }
        for (raw in
            listOf(
                byteArrayOf(10, 0, 0, 1),
                byteArrayOf(127, 0, 0, 1),
                byteArrayOf(100, 64, 0, 1),
                byteArrayOf(169.toByte(), 254.toByte(), 1, 1),
                ByteArray(16).apply { this[0] = 0xfc.toByte() },
            )) {
            assertFalse(publicSourceAddress(InetAddress.getByAddress(raw)))
        }
    }

    @Test
    fun localHtmlSupportsCatalogPaginationKeepsParagraphsAndStopsAtNextChapter() = runBlocking {
        val seen = mutableListOf<String>()
        val pages =
            mapOf(
                "/find" to
                    """<div class=row><a href="/book">旧名</a><span>作者甲</span></div>
                <div class=row><a href="//other.example/book">站外</a></div>""",
                "/book" to """<h1>青石</h1><p class=intro>长篇故事</p><a id=catalog href="toc">目录</a>""",
                "/toc" to
                    """<ul><li><a href="/c1">启程</a></li></ul><a id=more href="/toc2">更多</a>""",
                "/toc2" to
                    """<ul><li><a href="/c1">重复</a></li><li><a href="/c2">抵达</a></li></ul><a id=more href="/toc">循环</a>""",
                "/c1" to
                    """<div id=content><script>window.open()</script><p>风起。</p><span class=advert>广告</span>上船。<br>出发。</div>
                <a class=next href="/c1p2">下页</a>""",
                "/c1p2" to """<div id=content>两岸群山。</div><a class=next href="/c2">下一章</a>""",
            )
        val client =
            SourceClient(rule) { url ->
                if (url.encodedPath == "/find") {
                    assertEquals("甲 乙&丙", url.queryParameter("q"))
                    assertEquals("2", url.queryParameter("p"))
                }
                seen += url.encodedPath
                pages.getValue(url.encodedPath)
            }
        val hit = client.search("甲 乙&丙", 2).single()
        assertEquals("作者甲", hit.author)
        val book = client.details(hit)
        assertEquals("青石", book.info.title)
        assertEquals("长篇故事", book.info.intro)
        assertEquals(listOf("启程", "抵达"), book.chapters.map { it.title })
        val urls = book.chapters.map { it.url }.toSet()
        assertEquals("风起。\n上船。\n出发。\n两岸群山。", client.content(book.chapters.first(), urls))
        assertEquals(listOf("/find", "/book", "/toc", "/toc2", "/c1", "/c1p2"), seen)
    }

    @Test
    fun rangeValidationSkipsDownloadedAndDeduplicates() {
        val items = (1..150).map { SourceEntry(it.toString(), "第 $it 章") }
        assertEquals(setOf("1", "3", "4", "7"), sourceRange("1-3，3至4,7", items, setOf("2")))
        assertThrows(IllegalArgumentException::class.java) {
            sourceRange("1-101", items, emptySet())
        }
        assertThrows(IllegalArgumentException::class.java) { sourceRange("5-2", items, emptySet()) }
        assertThrows(IllegalArgumentException::class.java) { sourceRange("0", items, emptySet()) }
    }
}
