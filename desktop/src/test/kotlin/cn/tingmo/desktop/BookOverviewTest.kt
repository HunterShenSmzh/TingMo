package cn.tingmo.desktop

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookOverviewTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun onlyEffectiveRecordingsContributeAndBrowsingDoesNotCreateScripts() {
        Library(temp.newFolder()).use { db ->
            val id = db.importText("渡口", "第一章 月下\n月亮。\n第二章 潮声\n听潮。\n第三章 启程\n船开了。")
            val initial = db.bookOverview(id)
            assertEquals(3, initial.rows("chapters").size)
            assertTrue(initial.rows("chapters").all { it.getInt("total") == 0 })
            for (chapter in 1..2) {
                db.cues(id, db.passage(id, chapter))
                db.setRecording(
                    id,
                    chapter,
                    1,
                    null,
                    (if (chapter == 1) "c" else "b").repeat(64),
                    chapter * 500L,
                )
            }
            val before = db.recording(id, 1, 1)
            val script = requireNotNull(before.script)
            db.updateCues(
                id,
                1,
                listOf(script.copy(speech = "月光。")),
                expected = script,
                markPending = true,
                expectedCurrent = before.current,
            )
            val state = db.bookOverview(id)
            assertEquals(1, state.getInt("ready"))
            assertEquals(1000L, state.getLong("durationMs"))
            assertEquals(listOf(0, 1, 0), state.rows("chapters").map { it.getInt("recorded") })
            assertEquals(listOf(1, 1, 0), state.rows("chapters").map { it.getInt("total") })
            assertEquals(
                2,
                db.scriptReview(JSONObject().put("book", id).put("action", "chapters"))
                    .rows("chapters")
                    .size,
            )
            assertEquals(before.current, db.recording(id, 1, 1).current)
        }
    }
}
