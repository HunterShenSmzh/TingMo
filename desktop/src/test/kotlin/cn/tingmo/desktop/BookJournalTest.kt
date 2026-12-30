package cn.tingmo.desktop

import java.nio.charset.Charset
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookJournalTest {
    @get:Rule val temp = TemporaryFolder()

    private fun DesktopApi.request(method: String, vararg args: Pair<String, Any>) =
        call(method, JSONObject(mapOf(*args)))

    private fun DesktopApi.paste(body: String) =
        request("importText", "title" to "行舟", "text" to body).getLong("id")

    private val manuscript = "第一章 船\n甲。乙。\n第二章 港\n月𠀀起。云开。\n第三章 雾\n三。四。五。"

    @Test
    fun checkingAnUnproducedChapterForExportDoesNotFreezeItsScript() {
        DesktopApi(temp.newFolder()).use { api ->
            val id = api.paste(manuscript)
            val preview = api.request("open", "book" to id, "mode" to "peek", "readOnly" to true)
            assertEquals(2, preview.getJSONArray("cues").length())
            assertTrue(api.request("roles", "book" to id).getJSONArray("roles").isEmpty)
            assertTrue(api.request("library").isNull("activeBook"))
        }
    }

    @Test
    fun notebookSearchesOriginalTextAndNotesAcrossBooks() {
        DesktopApi(temp.newFolder()).use { api ->
            val a = api.paste(manuscript)
            val b = api.paste("新书。")
            for (book in listOf(a, b)) api.request(
                "bookmark",
                "book" to book,
                "chapter" to 1,
                "offset" to 0,
                "label" to "书摘",
                "enabled" to true,
                "note" to if (book == a) "航海笔记" else "陆地",
            )
            val result = api.request("notebook", "query" to "书摘")
            assertEquals(2, result.getJSONArray("notes").length())
            val match = api.request("notebook", "query" to "航海")
            assertEquals(a, match.getJSONArray("notes").getJSONObject(0).getLong("book"))
            assertFalse(match.getBoolean("more"))
        }
    }

    @Test
    fun positionsStayIndependentAcrossChaptersBooksAndRestart() {
        val root = temp.newFolder()
        val version = "a".repeat(64)
        val (book, other) =
            DesktopApi(root).use { api ->
                val id = api.paste(manuscript)
                val other = api.paste("另一本书。")
                val fresh = api.request("open", "book" to id)
                assertTrue(fresh.isNull("listening"))
                assertTrue(fresh.isNull("studio"))
                api.request("saveReading", "book" to id, "chapter" to 1, "offset" to 2)
                api.request("open", "book" to other)
                val peek =
                    api.request(
                        "open",
                        "book" to id,
                        "mode" to "peek",
                        "chapter" to 2,
                        "compact" to true,
                    )
                assertTrue(peek.getJSONArray("chapters").isEmpty)
                assertEquals(2, peek.getJSONArray("cues").length())
                val listen =
                    api.request(
                        "saveListening",
                        "book" to id,
                        "chapter" to 2,
                        "id" to 1,
                        "ms" to 317,
                        "offset" to 2,
                        "version" to version,
                    )
                assertEquals(1, listen.getInt("offset"))
                api.request("saveStudio", "book" to id, "chapter" to 2, "id" to 2)
                api.request("open", "book" to id, "mode" to "studio", "chapter" to 3)
                api.request("saveStudio", "book" to id, "chapter" to 3, "id" to 3)
                val invalid =
                    JSONObject().put("book", id).put("chapter", 2).put("id", 3).put("ms", 10)
                for (method in listOf("saveListening", "saveStudio")) {
                    assertThrows(IllegalArgumentException::class.java) { api.call(method, invalid) }
                }
                id to other
            }
        DesktopApi(root).use { api ->
            val listen = api.request("open", "book" to book, "mode" to "listen")
            assertEquals(2, listen.getInt("chapter"))
            val point = listen.getJSONObject("listening")
            assertEquals(317, point.getInt("ms"))
            assertEquals(version, point.getString("version"))
            val selection = api.request("open", "book" to book, "mode" to "studio")
            assertEquals(3, selection.getInt("chapter"))
            assertEquals(3, selection.getJSONObject("studio").getInt("id"))
            val earlier = api.request("open", "book" to book, "mode" to "studio", "chapter" to 2)
            assertEquals(2, earlier.getJSONObject("studio").getInt("id"))
            val shelf = api.request("library")
            assertEquals(other, shelf.getLong("activeBook"))
            val otherBook = api.request("open", "book" to other, "mode" to "listen")
            assertTrue(otherBook.isNull("listening"))
            assertTrue(otherBook.isNull("studio"))
            val restored = api.request("open", "book" to book)
            assertEquals(1, restored.getInt("chapter"))
            assertEquals(2, restored.getInt("offset"))
        }
    }

    @Test
    fun explicitHistoryBoundedPerBookAndOrderedByEvent() {
        DesktopApi(temp.newFolder()).use { api ->
            val a = api.paste(manuscript)
            val b = api.paste("次日。雨来。")
            for (book in listOf(a, b)) {
                api.request("open", "book" to book, "mode" to "listen")
                val p =
                    JSONObject()
                        .put("book", book)
                        .put("chapter", 1)
                        .put("id", 2)
                        .put("version", "")
                        .put("history", true)
                repeat(if (book == a) 34 else 1) { api.call("saveListening", p.put("ms", it)) }
                val last = api.call("saveListening", p.put("history", false).put("ms", 99))
                assertEquals(99, last.getInt("ms"))
                assertTrue(last.isNull("version"))
                assertTrue(last.getInt("offset") > 0)
            }
            val history = api.request("history", "book" to a).getJSONArray("history")
            assertEquals(30, history.length())
            assertEquals(33, history.getJSONObject(0).getInt("ms"))
            assertEquals(4, history.getJSONObject(29).getInt("ms"))
            assertEquals(1, api.request("history", "book" to b).getJSONArray("history").length())
            assertTrue(api.request("library").isNull("activeBook"))
        }
    }

    @Test
    fun metadataAndArchiveAreReversibleAndPastedTextDeduplicates() {
        val root = temp.newFolder()
        val file =
            temp.newFile("渡船.txt").apply { writeText(manuscript, Charset.forName("GB18030")) }
        val id =
            DesktopApi(root).use { api ->
                val id = api.paste("\uFEFF" + manuscript)
                api.paste("另一本书。")
                api.request("open", "book" to id)
                api.request("saveReading", "book" to id, "chapter" to 2, "offset" to 4)
                api.request(
                    "updateBook",
                    "book" to id,
                    "title" to "升帆",
                    "author" to "甲",
                    "pinned" to true,
                    "series" to "江湖",
                    "volume" to 2,
                    "group" to "航海",
                )
                assertEquals(
                    id,
                    api.request("importBook", "path" to file.path, "encoding" to "GB18030")
                        .getLong("id"),
                )
                assertThrows(IllegalArgumentException::class.java) {
                    api.request("updateBook", "book" to id, "title" to "不应生效", "volume" to 1.5)
                }
                api.request("updateBook", "book" to id, "hidden" to true)
                val shelf = api.request("library")
                assertTrue(shelf.isNull("activeBook"))
                assertEquals(2, shelf.getJSONArray("books").length())
                assertTrue(shelf.getJSONArray("books").getJSONObject(0).getBoolean("hidden"))
                id
            }
        DesktopApi(root).use { api ->
            val book = api.request("updateBook", "book" to id, "hidden" to false)
            assertEquals("升帆", book.getString("title"))
            assertEquals("甲", book.getString("author"))
            assertEquals("江湖", book.getString("series"))
            assertEquals("航海", book.getString("group"))
            assertEquals(2, book.getInt("volume"))
            assertTrue(book.getBoolean("pinned"))
            assertEquals(4, book.getInt("offset"))
            assertEquals(2, book.getInt("chapter"))
            assertEquals(id, api.request("library").getLong("activeBook"))
        }
    }

    @Test
    fun searchHandlesSupplementaryCharactersCaseAndTruncation() {
        DesktopApi(temp.newFolder()).use { api ->
            val body = "𠀀" + "甲".repeat(19) + "abc" + "乙".repeat(31) + "𠀀"
            val id = api.paste("第一章 重复\n" + body + "\n第二章 重复\nABC\nabc")
            val response = api.request("search", "book" to id, "query" to "AbC", "limit" to 2)
            assertTrue(response.getBoolean("truncated"))
            val hits = response.getJSONArray("hits")
            assertEquals(2, hits.length())
            assertEquals(body.indexOf("abc"), hits.getJSONObject(0).getInt("offset"))
            assertTrue(
                Charsets.UTF_8.newEncoder().canEncode(hits.getJSONObject(0).getString("label"))
            )
            assertEquals(2, hits.getJSONObject(1).getInt("chapter"))
            val all = api.request("search", "book" to id, "query" to "abc")
            assertEquals(3, all.getJSONArray("hits").length())
            assertFalse(all.getBoolean("truncated"))
            assertTrue(
                api.request("search", "book" to id, "query" to " ").getJSONArray("hits").isEmpty
            )
            assertTrue(api.request("library").isNull("activeBook"))
        }
    }

    @Test
    fun bookmarkNotesAndCueFlagsSurviveRestartAndClearSeparately() {
        val root = temp.newFolder()
        val params =
            DesktopApi(root).use { api ->
                val id = api.paste(manuscript)
                api.request("open", "book" to id)
                val p =
                    JSONObject()
                        .put("book", id)
                        .put("chapter", 1)
                        .put("id", 2)
                        .put("offset", 2)
                        .put("label", "此处")
                        .put("enabled", true)
                        .put("note", "查证")
                api.call("bookmark", p)
                api.call("flagCue", p.put("note", "重配"))
                p
            }
        DesktopApi(root).use { api ->
            val reopened = api.call("open", params)
            assertEquals(
                "查证",
                reopened.getJSONArray("bookmarks").getJSONObject(0).getString("note"),
            )
            val flag = reopened.getJSONArray("flags").getJSONObject(0)
            assertEquals("重配", flag.getString("note"))
            assertEquals(2, flag.getInt("offset"))
            api.call("bookmark", params.put("enabled", false))
            params.remove("note")
            val mark =
                api.call("bookmark", params.put("enabled", true))
                    .getJSONArray("bookmarks")
                    .getJSONObject(0)
            assertEquals("", mark.getString("note"))
            assertTrue(
                api.call("flagCue", params.put("enabled", false)).getJSONArray("flags").isEmpty
            )
            assertEquals(1, api.call("open", params).getJSONArray("bookmarks").length())
        }
    }

    @Test
    fun atomicPartialUpdatesAndRecordingDurationsFollowContent() {
        DesktopApi(temp.newFolder()).use { api ->
            val id = api.paste(manuscript)
            fun cue() =
                api.request("open", "book" to id, "mode" to "peek")
                    .getJSONArray("cues")
                    .getJSONObject(0)
            assertTrue(cue().isNull("durationMs"))
            val p = JSONObject().put("book", id).put("chapter", 1).put("id", 1)
            val a = "a".repeat(64)
            val b = "b".repeat(64)
            api.call("setRecording", p.put("version", a))
            api.call("setRecording", p.put("version", a).put("expected", a).put("durationMs", 1100))
            assertEquals(1100, cue().getInt("durationMs"))
            api.call("setRecording", p.put("version", b).put("durationMs", 3200))
            assertEquals(3200, cue().getInt("durationMs"))
            val changes =
                JSONArray()
                    .put(JSONObject().put("id", 1).put("role", "云").put("text", "不能改"))
                    .put(JSONObject().put("id", 99).put("role", "云"))
            assertThrows(IllegalArgumentException::class.java) {
                api.call("updateCues", p.put("cues", changes))
            }
            assertEquals("旁白", cue().getString("role"))
            changes.getJSONObject(1).put("id", 2)
            assertEquals(2, api.call("updateCues", p).getJSONArray("cues").length())
            assertEquals("甲。", cue().getString("text"))
            assertEquals("云", cue().getString("role"))
            assertEquals("自然", cue().getString("mood"))
            assertEquals(
                2,
                api.request("roles", "book" to id)
                    .getJSONArray("roles")
                    .getJSONObject(0)
                    .getInt("count"),
            )
            api.call(
                "setRecording",
                p.put("version", a).put("expected", b).put("durationMs", JSONObject.NULL),
            )
            val restored = cue()
            assertEquals(1100, restored.getInt("durationMs"))
            assertEquals(a, restored.getString("current"))
            assertEquals(b, restored.getString("previous"))
        }
    }
}
