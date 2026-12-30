package cn.tingmo.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SeriesStateTest {
    @get:Rule val temp = TemporaryFolder()

    private fun row(id: Long, name: String, volume: Int) =
        JSONObject().put("book", id).put("series", name).put("volume", volume)

    private fun edit(vararg rows: JSONObject) =
        JSONObject().put("changes", JSONArray(rows.toList()))

    private fun rename(from: String, to: String, vararg ids: Long) =
        JSONObject()
            .put(
                "renameSeries",
                JSONObject().put("from", from).put("to", to).put("books", JSONArray(ids.toList())),
            )

    private fun dissolve(name: String, vararg ids: Long) =
        JSONObject()
            .put(
                "dissolveSeries",
                JSONObject().put("name", name).put("books", JSONArray(ids.toList())),
            )

    private fun Library.first(state: String, name: String) =
        JSONObject(this.state(state)).getJSONArray(name).getJSONObject(0)

    @Test
    fun renameMaintainsMembershipAndProviderIdentityWithoutGivingNewVolumesAuthority() {
        Library(temp.newFolder()).use { db ->
            val a = db.importText("海雾", "起航。")
            val b = db.importText("雾散", "归航。")
            val c = db.importText("另一卷", "归途。")
            db.shelfEdit(edit(row(a, "航线", 0), row(b, "航线", 3).put("hidden", true)))
            db.state(
                "folders",
                """{"bindings":[{"series":"航线","stamp":"${"f".repeat(64)}"}],"detached":[77]}""",
            )
            db.state(
                "casting",
                """{"profiles":[{"series":"航线","role":"配角"}],"seriesRules":[{"series":"航线","rules":["稿"]}],"bindings":[{"book":$a,"reader":{"voice":"例"}}]}""",
            )
            db.state(
                "continuous",
                """{"entries":[{"series":"航线","enabled":true,"spent":300},{"book":$c,"enabled":true}]}""",
            )
            db.saveSettings("""{"unfilteredBooks":["series:航线","book:$c"]}""")
            assertThrows(IllegalArgumentException::class.java) {
                db.shelfEdit(rename("航线", "航迹", a))
            }
            db.shelfEdit(rename("航线", "航迹", a, b))
            db.shelfEdit(rename("航迹", "航程", a, b))
            assertEquals("航程", db.books(a).single().details.series)
            assertEquals(0, db.books(a).single().details.volume)
            assertEquals(3, db.books(b).single().details.volume)
            assertTrue(db.books(b).single().details.hidden)
            assertEquals("航程", db.first("folders", "bindings").getString("series"))
            assertEquals(1, JSONObject(db.state("folders")).getJSONArray("detached").length())
            assertEquals("航程", db.first("casting", "profiles").getString("series"))
            assertEquals("航程", db.first("casting", "seriesRules").getString("series"))
            assertEquals(
                "例",
                db.first("casting", "bindings").getJSONObject("reader").getString("voice"),
            )
            val keys = JSONObject(db.state("casting")).getJSONArray("seriesKeys")
            val map =
                List(keys.length()) { keys.getJSONObject(it) }
                    .associate { it.getString("series") to it.getString("stableId") }
            assertEquals("航线", map["航程"])
            assertNotEquals("航线", map["航线"])
            assertEquals(
                "series:航程",
                JSONObject(db.settings()).getJSONArray("unfilteredBooks").getString(0),
            )
            assertEquals("航程", db.first("continuous", "entries").getString("series"))
            assertTrue(db.first("continuous", "entries").getBoolean("enabled"))
            assertTrue(db.shelfEdit(edit(row(c, "航程", 5))).getBoolean("pausedSeries"))
            assertFalse(db.first("continuous", "entries").getBoolean("enabled"))
            assertEquals(300, db.first("continuous", "entries").getInt("spent"))
            assertTrue(
                JSONObject(db.state("continuous"))
                    .getJSONArray("entries")
                    .getJSONObject(1)
                    .getBoolean("enabled")
            )
        }
    }

    @Test
    fun renamedSeriesCanSaveCastingAndDissolveWithoutPermittingCredentialFields() {
        val root = temp.newFolder()
        val a =
            Library(root).use { db ->
                val id = db.importText("前卷", "月下。")
                db.shelfEdit(edit(row(id, "旧名", 1)))
                db.state("casting", """{"seriesKeys":[{"series":"旧名","key":"更早的名字"}]}""")
                id
            }
        DesktopApi(root).use { api ->
            api.call("shelfEdit", rename("旧名", "新名", a))
            val request = JSONObject().put("name", "casting")
            val cast = api.call("workState", request)
            val entry = cast.getJSONArray("seriesKeys").getJSONObject(0)
            assertEquals("更早的名字", entry.getString("stableId"))
            assertFalse(entry.has("key"))
            api.call("workState", request.put("data", cast))
            api.call("shelfEdit", dissolve("新名", a))
            request.remove("data")
            val after = api.call("workState", request)
            val ids = after.getJSONArray("seriesKeys")
            val fresh =
                List(ids.length()) { ids.getJSONObject(it) }
                    .single { it.getString("series") == "新名" }
            assertNotEquals("更早的名字", fresh.getString("stableId"))
            api.call("workState", request.put("data", after))
            fresh.put("key", "测试项")
            assertThrows(IllegalArgumentException::class.java) { api.call("workState", request) }
        }
    }

    @Test
    fun dissolveIsAtomicIncludesHiddenVolumesAndPreservesBookAndOtherSeriesData() {
        Library(temp.newFolder()).use { db ->
            val a = db.importText("书甲", "春山。")
            val b = db.importText("书乙", "夏水。")
            db.shelfEdit(edit(row(a, "四季", 1), row(b, "四季", 2).put("hidden", true)))
            val cast =
                """{"profiles":[{"series":"四季"},{"book":$a},{"series":"远山"}],"bindings":[{"book":$a,"role":"甲"}],"seriesRules":[{"series":"四季"},{"series":"远山"}]}"""
            val auto = """{"entries":[{"series":"四季","enabled":true},{"book":$a,"enabled":true}]}"""
            db.state("casting", cast)
            db.state("continuous", auto)
            db.saveSettings("""{"unfilteredBooks":["series:四季","book:$b"]}""")
            assertThrows(IllegalArgumentException::class.java) { db.shelfEdit(dissolve("四季", a)) }
            // A bad scan association fails after metadata and membership changes.
            db.state("folders", """{"bindings":[{"series":"四季","stamp":"invalid"}]}""")
            assertThrows(IllegalArgumentException::class.java) {
                db.shelfEdit(dissolve("四季", a, b))
            }
            assertEquals("四季", db.books(b).single().details.series)
            assertEquals(cast, db.state("casting"))
            assertEquals(auto, db.state("continuous"))
            db.state("folders", """{"bindings":[{"series":"四季","stamp":"${"f".repeat(64)}"}]}""")
            db.shelfEdit(dissolve("四季", a, b))
            assertEquals("", db.books(a).single().details.series)
            assertEquals(0, db.books(b).single().details.volume)
            assertTrue(db.books(b).single().details.hidden)
            assertEquals(a, db.first("casting", "bindings").getLong("book"))
            assertEquals(a, db.first("casting", "profiles").getLong("book"))
            assertEquals("远山", db.first("casting", "seriesRules").getString("series"))
            assertEquals(a, db.first("continuous", "entries").getLong("book"))
            assertEquals(2, JSONObject(db.state("folders")).getJSONArray("detached").length())
            assertTrue(JSONObject(db.state("folders")).getJSONArray("bindings").isEmpty)
            assertEquals(
                "book:$b",
                JSONObject(db.settings()).getJSONArray("unfilteredBooks").getString(0),
            )
            db.shelfEdit(dissolve("远山"))
            assertTrue(JSONObject(db.state("casting")).getJSONArray("seriesRules").isEmpty)
            assertThrows(IllegalArgumentException::class.java) { db.shelfEdit(dissolve("远山")) }
        }
    }

    @Test
    fun archivedAllowancesAndHiddenVolumesPreventAnAccidentalMerge() {
        Library(temp.newFolder()).use { db ->
            val a = db.importText("卷一", "春。")
            val b = db.importText("卷二", "夏。")
            db.shelfEdit(edit(row(a, "春", 1), row(b, "夏", 1).put("hidden", true)))
            val cast = """{"profiles":[{"series":"春","role":"甲"}]}"""
            db.state("casting", cast)
            db.state("continuous", """{"entries":[{"series":"秋","enabled":true}]}""")
            for (name in listOf("夏", "秋", "  ", "春")) {
                assertThrows(IllegalArgumentException::class.java) {
                    db.shelfEdit(rename("春", name, a))
                }
                assertEquals(cast, db.state("casting"))
                assertEquals("春", db.books(a).single().details.series)
            }
        }
    }
}
