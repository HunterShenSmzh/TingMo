package cn.tingmo.desktop

import cn.tingmo.app.SourceClient
import cn.tingmo.app.SourceRule
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SourceBridgeTest {
    @Test
    fun addressPreviewUsesSavedSiteEncodingWithoutNetwork() = runBlocking {
        val rule =
            JSONObject(
                """{"name":"规则","base":"https://books.example/","search":"/s?q={{key}}&page={{page}}","items":"a","chapters":"ol a","body":"article","encoding":"GB18030"}"""
            )
        val request =
            JSONObject()
                .put("action", "address")
                .put("rule", rule)
                .put("query", "中 文")
                .put("page", 2)
        assertEquals(
            "https://books.example/s?q=%D6%D0%20%CE%C4&page=2",
            SourceBridge.execute(request).getString("url"),
        )
    }

    @Test
    fun acceptsStaticProfilesAndRejectsCredentialsAndScripts() = runBlocking {
        val valid =
            JSONObject(
                """{"name":"规则","base":"https://books.example/","search":"/s?q={{key}}","items":"a","chapters":"ol a","body":"article"}"""
            )
        val raw =
            JSONArray()
                .put(valid)
                .put(JSONObject(valid.toString()).put("base", "http://books.example/"))
                .put(JSONObject(valid.toString()).put("search", "/s?q={{key}}&token=test"))
                .put(JSONObject(valid.toString()).put("items", "a:matches(.*)"))
        val imported =
            SourceBridge.execute(JSONObject().put("action", "parse").put("raw", raw.toString()))
        val accepted = imported.getJSONArray("rules")
        assertEquals(1, accepted.length())
        assertEquals("books.example", accepted.getJSONObject(0).getString("origin"))
        assertEquals(3, imported.getJSONArray("errors").length())
    }

    @Test
    fun legacySelectorsRoundTripThroughDesktopNativeExport() = runBlocking {
        val rule =
            JSONObject(
                """{"bookSourceName":"潮声","bookSourceUrl":"https://shore.example/","searchUrl":"/s?q={{key}}","ruleSearch":{"bookList":"class.row","name":"tag.a.0@text","bookUrl":"tag.a.0@href"},"ruleToc":{"chapterList":"-id.toc@tag.a","chapterName":"text","chapterUrl":"href"},"ruleContent":{"content":"@css:#story@html"}}"""
            )
        suspend fun parse(items: JSONArray) =
            SourceBridge.execute(JSONObject().put("action", "parse").put("raw", items.toString()))
        val rows =
            parse(JSONArray().put(rule).put(JSONObject(rule.toString()).put("loginUrl", "/signin")))
        assertEquals(1, rows.getJSONArray("errors").length())
        val native = rows.getJSONArray("rules").getJSONObject(0).getJSONObject("fields")
        assertEquals("true", native.getString("reverse"))
        assertEquals("#toc a", native.getString("chapters"))
        assertEquals("#story", native.getString("body"))
        val imported = parse(JSONArray().put(native))
        assertEquals(0, imported.getJSONArray("errors").length())
        assertEquals(
            "shore.example",
            imported.getJSONArray("rules").getJSONObject(0).getString("origin"),
        )
    }

    @Test
    fun offlineSearchTableOfContentsPreviewAndBatchUseTheSameParser() = runBlocking {
        val client = demoClient()
        val search =
            SourceBridge.execute(JSONObject().put("action", "search").put("query", "渡口"), client)
        val hit = search.getJSONArray("hits").getJSONObject(0)
        assertEquals("渡口的钟", hit.getString("title"))
        val book =
            SourceBridge.execute(JSONObject().put("action", "details").put("hit", hit), client)
        val chapters = book.getJSONArray("chapters")
        assertEquals(2, chapters.length())
        val request = JSONObject().put("action", "content").put("chapters", chapters)
        val single = SourceBridge.execute(request.put("selected", JSONArray().put(0)), client)
        val batch = SourceBridge.execute(request.put("selected", JSONArray().put(0).put(1)), client)
        val streamed = mutableListOf<Pair<Int, String>>()
        val result = SourceBridge.execute(request, client) { i, body -> streamed.add(i to body) }
        assertEquals(0, result.getJSONArray("bodies").length())
        assertEquals(List(2) { it to batch.getJSONArray("bodies").getString(it) }, streamed)
        assertEquals("船头靠岸时，渡口的钟正指向六点。\n“它终于走准了。”林舟说。", single.getJSONArray("bodies").getString(0))
        assertEquals(
            single.getJSONArray("bodies").getString(0),
            batch.getJSONArray("bodies").getString(0),
        )
        assertEquals("雾里传来一声汽笛。\n他把扳手收进布包，登上了回家的船。", batch.getJSONArray("bodies").getString(1))
    }

    @Test
    fun refusesCrossOriginChaptersBeforeTransport() {
        val malicious = JSONObject().put("url", "https://else.example/b").put("title", "站外")
        val request =
            JSONObject()
                .put("action", "content")
                .put("chapters", JSONArray().put(malicious))
                .put("selected", JSONArray().put(0))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { SourceBridge.execute(request, demoClient()) }
        }
    }

    /**
     * Self-written static HTML fixtures exercise the same parser without opening any connection.
     */
    private fun demoClient(): SourceClient {
        val rule =
            SourceRule(
                mapOf(
                    "name" to "离线体验",
                    "base" to "https://demo.example/",
                    "search" to "/find?q={{key}}",
                    "items" to ".hit",
                    "title" to "a",
                    "author" to "span",
                    "bookTitle" to "h1",
                    "intro" to "p",
                    "chapters" to "li a",
                    "body" to "article",
                    "remove" to "aside",
                    "nextBody" to ".more",
                )
            )
        return SourceClient(rule) { url ->
            when (url.encodedPath) {
                "/find" -> """<div class="hit"><a href="/dock">渡口的钟</a><span>听墨样书</span></div>"""
                "/dock" ->
                    """<h1>渡口的钟</h1><p>雾散之前，有人来修一口旧钟。</p>
                    <ol><li><a href="/one">第一章 潮声</a></li><li><a href="/two">第二章 摆渡</a></li></ol>"""
                "/one" ->
                    """<article>船头靠岸时，渡口的钟正指向六点。<aside>页脚</aside></article>
                    <a class="more" href="/extra">下一页</a>"""
                "/extra" ->
                    """<article>“它终于走准了。”林舟说。</article><a class="more" href="/two">下一章</a>"""
                "/two" -> """<article>雾里传来一声汽笛。<br>他把扳手收进布包，登上了回家的船。</article>"""
                else -> error("离线示例页面不存在。")
            }
        }
    }
}
