package cn.tingmo.desktop

import java.io.File
import java.sql.DriverManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShelfGroupsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun edit(vararg rows: JSONObject) =
        JSONObject().put("changes", JSONArray(rows.toList()))

    private fun group(action: String, name: String) =
        JSONObject().put("groupAction", action).put("name", name)

    @Test
    fun migrateLegacyLabelsOncePreserveMultipleAssignmentsAndEmptyGroupsInSnapshots() {
        val root = temp.newFolder()
        val restored = temp.newFolder()
        val id = Library(root).use { it.importText("渡船", "海上升明月。") }
        DriverManager.getConnection("jdbc:sqlite:" + File(root, "library.sqlite").path).use { db ->
            db.createStatement().use {
                it.execute("INSERT OR REPLACE INTO book_details VALUES($id,'云','原分组','航海',2,1,0)")
            }
        }
        Library(root).use { db ->
            assertEquals(listOf("原分组"), db.books(id).single().details.groups)
            db.shelfEdit(group("create", "空组"))
            val row =
                JSONObject()
                    .put("book", id)
                    .put("groups", JSONArray(listOf("原分组", "常听", "晨读")))
                    .put("description", "第一行\n第二行")
            db.shelfEdit(edit(row))
            db.shelfEdit(edit(JSONObject().put("book", id).put("hidden", true)))
            db.shelfEdit(group("rename", "原分组").put("to", "海上"))
            assertEquals("海上", db.books(id).single().details.group)
            db.snapshot(File(restored, "library.sqlite"), false)
        }
        Library(restored).use { db ->
            assertEquals(listOf("海上", "空组", "常听", "晨读"), db.shelfGroups())
            val details = db.books(id).single().details
            assertEquals(listOf("海上", "常听", "晨读"), details.groups)
            assertEquals("第一行\n第二行", details.description)
            assertEquals(2, details.volume)
            assertTrue(details.hidden && details.pinned)
            db.shelfEdit(group("remove", "海上"))
            assertEquals("常听", db.books(id).single().details.group)
            db.shelfEdit(group("remove", "空组"))
        }
        Library(restored).use { db ->
            assertEquals(listOf("常听", "晨读"), db.books(id).single().details.groups)
            assertEquals(listOf("常听", "晨读"), db.shelfGroups())
        }
    }

    @Test
    fun assignmentsAreTransactionalAndLegacyMetadataEditsKeepOtherGroups() {
        val root = temp.newFolder()
        val id =
            Library(root).use { db ->
                val a = db.importText("风", "风起。")
                val b = db.importText("雨", "桥上雨蒙蒙。")
                fun row(id: Long, vararg names: String) =
                    JSONObject().put("book", id).put("groups", JSONArray(names.toList()))
                db.shelfEdit(edit(row(a, "A", "B"), row(b, "B")))
                assertThrows(IllegalArgumentException::class.java) {
                    db.shelfEdit(
                        edit(row(a, "C"), row(b, "B").put("description", "风".repeat(4001)))
                    )
                }
                assertThrows(IllegalArgumentException::class.java) {
                    db.shelfEdit(edit(row(a, "C").put("fromGroups", JSONArray(listOf("A")))))
                }
                for (name in listOf("a", "未分组", "全部", " ", "A".repeat(121))) {
                    assertThrows(IllegalArgumentException::class.java) {
                        db.shelfEdit(group("create", name))
                    }
                }
                assertEquals(listOf("A", "B"), db.shelfGroups())
                assertEquals(3, db.shelfMetric("length").getJSONObject("values").getInt("$a"))
                assertEquals(0, db.shelfMetric("ready").getJSONObject("values").optInt("$a"))
                a
            }
        DesktopApi(root).use { api ->
            val update = JSONObject().put("book", id).put("description", "清风").put("group", "C")
            val book = api.call("updateBook", update)
            assertEquals("C", book.getString("group"))
            assertEquals(listOf("C", "B"), book.getJSONArray("groups").toList())
            assertEquals("清风", book.getString("description"))
            val cleared =
                api.call("updateBook", JSONObject().put("book", id).put("groups", JSONArray()))
            assertEquals("", cleared.getString("group"))
            assertEquals("清风", cleared.getString("description"))
            assertEquals(0, cleared.getJSONArray("groups").length())
        }
    }
}
