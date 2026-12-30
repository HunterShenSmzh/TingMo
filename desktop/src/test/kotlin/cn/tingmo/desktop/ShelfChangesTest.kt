package cn.tingmo.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShelfChangesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun swapVolumesAsOneUnitAndRollBackOnConflictsIncludingHiddenBooks() {
        Library(temp.newFolder()).use { db ->
            val a = db.importText("甲", "晨。")
            val b = db.importText("乙", "暮。")
            val c = db.importText("丙", "夜。")
            fun edit(vararg entries: JSONObject) =
                db.shelfEdit(JSONObject().put("changes", JSONArray(entries.toList())))
            fun book(id: Long, n: Int) =
                JSONObject().put("book", id).put("series", "浮岛").put("volume", n)
            edit(book(a, 1).put("group", "海上"), book(b, 2), book(c, 3).put("hidden", true))
            edit(book(a, 2), book(b, 1))
            fun current(id: Long) = db.books(id).single()
            assertEquals(2, current(a).details.volume)
            assertEquals(1, current(b).details.volume)
            assertEquals("海上", current(a).details.group)
            assertThrows(IllegalArgumentException::class.java) {
                edit(book(a, 4).put("title", "不应保存"), book(b, 3))
            }
            assertEquals(2, current(a).details.volume)
            assertEquals("甲", current(a).title)
            assertThrows(IllegalArgumentException::class.java) {
                edit(book(a, 4).put("fromSeries", "浮岛").put("fromVolume", 1))
            }
            edit(JSONObject().put("book", a).put("series", ""))
            assertEquals(0, current(a).details.volume)
            assertTrue(current(c).details.hidden)
            val state = JSONObject(db.state("folders"))
            assertEquals(a, state.getJSONArray("detached").getLong(0))
            assertThrows(IllegalArgumentException::class.java) {
                db.shelfEdit(
                    JSONObject()
                        .put("changes", JSONArray().put(book(a, 4)))
                        .put(
                            "bindings",
                            JSONArray().put(JSONObject().put("series", "浮岛").put("stamp", "bad")),
                        )
                )
            }
            assertEquals(0, current(a).details.volume)
        }
    }
}
