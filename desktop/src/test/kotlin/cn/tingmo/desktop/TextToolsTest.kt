package cn.tingmo.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TextToolsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun rule(pattern: String, value: String, flags: Int) =
        JSONObject().put("pattern", pattern).put("replacement", value).put("flags", flags)

    @Test
    fun separateScopesAndPreserveRawOffsets() {
        DesktopApi(temp.newFolder()).use { api ->
            fun add(name: String, body: String) =
                api.call("importText", JSONObject().put("title", name).put("text", body))
                    .getLong("id")
            val id = add("灯火", "第一章 广告\n🌊广告春風。")
            val second = add("路上", "第一章 旅程\n广告同行。")
            fun params(book: Long) = JSONObject().put("book", book).put("chapter", 1)
            val save =
                params(id)
                    .put("action", "save")
                    .put("global", JSONArray().put(rule("广告", "", 1 + 8)))
                    .put(
                        "local",
                        JSONArray().put(rule("(春)(風)", "$2$1", 16 + 2)).put(rule("广告", "播报", 4)),
                    )
            api.call("textTools", save)
            val open = api.call("open", params(id).put("mode", "peek"))
            val line = open.getJSONArray("cues").getJSONObject(0)
            assertTrue(line.getString("text").contains("广告春風"))
            assertTrue(line.getString("analysisText").contains("广告風春"))
            assertTrue(line.getString("voiceText").contains("播报春風"))
            assertFalse(
                open.getJSONArray("chapters").getJSONObject(0).getString("title").contains("广告")
            )
            val display =
                api.call("textTools", params(id).put("action", "display").put("transform", 1))
            assertEquals("🌊春风。", display.getString("text"))
            assertEquals(4, display.getJSONArray("source").getInt(2))
            assertEquals(7, display.getJSONArray("source").getInt(5))
            val other = api.call("textTools", params(second).put("action", "display"))
            assertEquals("同行。", other.getString("text"))
            assertEquals(
                "广告",
                api.call("textTools", params(second).put("action", "voice").put("text", "广告"))
                    .getString("text"),
            )
            val speech = params(id).put("action", "voice").put("text", "🌊广告春風")
            assertFalse(api.call("textTools", speech).has("source"))
            save.put("local", JSONArray().put(rule("广告", "", 4)))
            api.call("textTools", save)
            val spoken = api.call("textTools", speech.put("map", true))
            assertEquals("🌊春風", spoken.getString("text"))
            // Both UTF-16 code units of the wave point to the same character boundary.
            assertEquals("[0,0,4,5,6]", spoken.getJSONArray("source").toString())
            api.call("textTools", save.put("enabled", false))
            assertEquals(
                open.getString("body"),
                api.call("textTools", params(id).put("action", "display")).getString("text"),
            )
        }
    }

    @Test
    fun globalRulesWorkBeforeImportAndNeverWriteLocalOrSampleText() {
        DesktopApi(temp.newFolder()).use { api ->
            fun run(action: String, p: JSONObject) = api.call("textTools", p.put("action", action))
            val query = JSONObject().put("book", 0)
            val rules =
                run("list", query)
                    .put("book", 0)
                    .put("global", JSONArray().put(rule("广告", "", 15)))
                    .put("sample", "广告航路\n试验文字")
            val result = run("preview", rules)
            assertEquals("航路", result.getString("title"))
            assertEquals("航路\n试验文字", result.getString("display"))
            assertEquals(0, run("list", query).getJSONArray("global").length())
            run("save", rules)
            val saved = run("list", query)
            assertEquals(1, saved.getJSONArray("global").length())
            assertEquals(0, saved.getJSONArray("local").length())
            assertFalse(saved.toString().contains("试验文字"))
            assertThrows(IllegalArgumentException::class.java) {
                run("save", rules.put("local", JSONArray().put(rule("正文", "", 1))))
            }
            assertThrows(IllegalArgumentException::class.java) { run("display", query) }
            val book =
                api.call("importText", JSONObject().put("title", "").put("text", "广告星光。"))
                    .getLong("id")
            assertEquals("星光。", run("display", JSONObject().put("book", book)).getString("text"))
        }
    }

    @Test
    fun shiftJisCanBeSelectedForImportAndReflowButUnknownEncodingsAreRejected() {
        DesktopApi(temp.newFolder()).use { api ->
            val file = temp.newFile("例文.txt")
            file.writeText("春の章\n港です。\n秋の章\n遠い波。", charset("Shift_JIS"))
            val params = JSONObject().put("path", file.path).put("encoding", "Shift_JIS")
            val book = api.call("importTxt", params).getLong("id")
            val opts =
                JSONObject()
                    .put("book", book)
                    .put("title", "例文")
                    .put("action", "refine")
                    .put("pattern", "[春秋]の章")
                    .put("encoding", "Shift_JIS")
            val result = api.call("textTools", opts)
            assertEquals(2, result.getInt("count"))
            assertEquals("春の章", result.getJSONArray("entries").getJSONObject(0).getString("title"))
            assertThrows(IllegalArgumentException::class.java) {
                api.call("textTools", opts.put("encoding", "UTF-7"))
            }
            assertThrows(IllegalArgumentException::class.java) {
                api.call("importTxt", params.put("encoding", "UTF-7"))
            }
        }
    }

    @Test
    fun invalidRulesCannotReplaceWorkingState() {
        Library(temp.newFolder()).use { db ->
            val id = db.importText("云", "云".repeat(300))
            val save = JSONObject().put("book", id).put("action", "save").put("global", JSONArray())
            for (pattern in listOf(".*", "(", "(?=a)", "(a)\\1", "云")) {
                assertThrows(IllegalArgumentException::class.java) {
                    db.textTools(
                        save.put("local", JSONArray().put(rule(pattern, "大".repeat(160), 17)))
                    )
                }
            }
            assertEquals(
                0,
                db.textTools(JSONObject().put("book", id).put("action", "list"))
                    .getJSONArray("local")
                    .length(),
            )
        }
    }

    @Test
    fun reflowPreviewAndSaveUseSameBytesAndNeverReplaceLibraryBook() {
        Library(temp.newFolder()).use { db ->
            val id = db.importText("航行", "航段甲\n港口。\n航段乙\n波浪。")
            val initial = db.passage(id, 1).body
            val commands =
                JSONObject()
                    .put("book", id)
                    .put("title", "重新分章")
                    .put("action", "refine")
                    .put("pattern", "航段[甲乙]")
            val preview = db.textTools(commands)
            assertTrue(preview.getBoolean("original"))
            assertEquals(2, preview.getInt("count"))
            assertEquals(1, db.books().size)
            assertThrows(IllegalArgumentException::class.java) {
                db.textTools(commands.put("save", true).put("token", "stale"))
            }
            val copy = db.textTools(commands.put("token", preview.getString("token"))).getLong("id")
            assertNotEquals(id, copy)
            assertEquals("波浪。", db.passage(copy, 2).body)
            assertEquals(initial, db.passage(id, 1).body)
            assertThrows(IllegalArgumentException::class.java) { db.textTools(commands) }
            assertEquals(2, db.books().size)
        }
    }
}
