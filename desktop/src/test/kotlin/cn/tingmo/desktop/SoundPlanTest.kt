package cn.tingmo.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SoundPlanTest {
    @get:Rule val temp = TemporaryFolder()

    private fun request(book: Long) =
        JSONObject().put("book", book).put("chapter", 1).put("action", "get")

    @Test
    fun plansFollowTheBookAndRespectUpdatedVolumeOrder() {
        val dir = temp.newFolder()
        val first = temp.newFile("一.txt").apply { writeText("第一章 晴\n清早，门开了。") }
        val second = temp.newFile("二.txt").apply { writeText("第一章 夜\n风吹过窗外。") }
        val snapshot = temp.root.resolve("copy.sqlite")
        val book =
            Library(dir).use { db ->
                val id = db.importBook(first)
                val next = db.importBook(second)
                val gap = JSONObject().put("kind", "beds").put("name", "沙沙声")
                val plan =
                    request(id)
                        .put("action", "put")
                        .put("data", JSONObject().put("manual", JSONArray()))
                        .put(
                            "summary",
                            JSONObject()
                                .put("scene", "wind")
                                .put("required", JSONArray().put("wind"))
                                .put("gaps", JSONArray().put(gap).put(gap)),
                        )
                db.soundPlan(plan)
                db.soundPlan(plan)
                assertEquals(0, db.soundPlan(request(next)).getJSONArray("history").length())
                db.updateBook(id, "一", BookDetails(series = "风", volume = 1))
                db.updateBook(next, "二", BookDetails(series = "风", volume = 2))
                val history = db.soundPlan(request(next)).getJSONArray("history")
                assertEquals("wind", history.getJSONObject(0).getString("scene"))
                assertFalse(history.getJSONObject(0).has("manual"))
                db.updateBook(next, "二", BookDetails(series = "雨", volume = 2))
                assertEquals(0, db.soundPlan(request(next)).getJSONArray("history").length())
                val query = JSONObject().put("action", "gaps")
                assertEquals(0, db.soundPlan(query).getJSONArray("gaps").length())
                query.put("assets", JSONArray().put("wind"))
                val gaps = db.soundPlan(query).getJSONArray("gaps")
                assertEquals(1, gaps.getJSONObject(0).getInt("count"))
                db.snapshot(snapshot, false)
                id
            }
        assertEquals(2L, verifySnapshot(snapshot).books)
        Library(dir).use { db ->
            assertTrue(db.soundPlan(request(book)).getJSONObject("data").has("manual"))
            val query = JSONObject().put("books", JSONArray().put(book)).put("action", "inspect")
            val revision = db.bookOriginals(query).getString("revision")
            db.bookOriginals(query.put("action", "remove").put("revision", revision))
            assertFalse(db.soundPlan(request(book)).has("data"))
            assertEquals(0, db.soundPlan(JSONObject().put("action", "gaps")).getJSONArray("gaps").length())
            assertTrue(first.exists())
        }
    }

    @Test
    fun mobileTimeoutsAreTypedAndSeparate() {
        val services = JSONObject().put("ds", true).put("moss", true)
        val options = JSONObject().put("llmTimeoutSeconds", 63).put("ttsTimeoutSeconds", 3600)
        val draft = mobileServiceHints(options, services)
        assertEquals(63, draft.getJSONObject("deepseek").getInt("timeoutSeconds"))
        assertEquals(3600, draft.getJSONObject("moss").getInt("timeoutSeconds"))
        options.put("llmTimeoutSeconds", "123").put("ttsTimeoutSeconds", 3601)
        val invalid = mobileServiceHints(options, services)
        assertFalse(invalid.getJSONObject("deepseek").has("timeoutSeconds"))
        assertFalse(invalid.getJSONObject("moss").has("timeoutSeconds"))
    }
}
