package cn.tingmo.desktop

import java.sql.DriverManager
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AndroidShelfStateTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun userSelectedScopeDecidesWhichMobileFieldsCanBeRetained() {
        val input =
            JSONObject(
                """{"reading-v1":{"seconds.1":28,"purify.1":false,"seconds.3":"bad","size":22,"token":"excluded"},
            "options":{"pronunciation":true,"rhythm":false,"secret":"excluded"},
            "listen":{"pacing":1,"align":true,"account":"excluded"},
            "shelf-ui":{"positions":"1,2","sort":6}}"""
            )
        val onlyBooks = mobileLibraryPreferences(input, true, false, false)
        assertEquals(setOf("reading-v1"), onlyBooks.keySet())
        assertEquals(setOf("purify.1"), onlyBooks.getJSONObject("reading-v1").keySet())
        val withStats = mobileLibraryPreferences(input, true, false, true)
        assertEquals(setOf("purify.1", "seconds.1"), withStats.getJSONObject("reading-v1").keySet())
        val withSettings = mobileLibraryPreferences(input, false, true, true)
        assertEquals(setOf("size"), withSettings.getJSONObject("reading-v1").keySet())
        assertEquals(setOf("sort"), withSettings.getJSONObject("shelf-ui").keySet())
        assertEquals(setOf("pacing", "align"), withSettings.getJSONObject("listen").keySet())
        assertEquals(
            setOf("pronunciation", "rhythm"),
            withSettings.getJSONObject("options").keySet(),
        )
        assertFalse(withSettings.toString().contains("excluded"))
    }

    @Test
    fun cumulativeMobileSecondsOnlyFillTheUndatedRemainderAndNoBookIsInvented() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createMobileTables()
            db.createStatement().use {
                it.execute("CREATE TABLE books(id INTEGER PRIMARY KEY, format TEXT)")
                it.execute("CREATE TABLE desktop_state(name TEXT PRIMARY KEY, data TEXT)")
                it.execute("CREATE TABLE text_sources(book INTEGER, part INTEGER, raw BLOB)")
                it.execute("INSERT INTO books(id) VALUES(1),(2),(3)")
                it.execute(
                    "INSERT INTO m_journal_day VALUES(1,'2025-06-08',1600,2700),(1,'2025-06-09',1000,0),(2,'2025-06-08',4050,0)"
                )
            }
            val reader =
                JSONObject(
                    """{"seconds.1":6,"seconds.2":4,"seconds.3":9,"seconds.4":10,"purify.2":false}"""
                )
            val result = JSONObject()
            val folder = temp.newFolder()
            db.mobileJournal(folder, result, reader)
            val output = JSONObject(folder.resolve("usage.json").readText())
            val carry = output.getJSONObject("undatedRead")
            assertTrue(result.getBoolean("stats"))
            assertEquals(2, result.getInt("undatedBooks"))
            assertEquals(setOf("1", "3"), carry.keySet())
            assertEquals(3400, carry.getInt("1"))
            assertEquals(9000, carry.getInt("3"))
            assertEquals(
                2700,
                output
                    .getJSONObject("days")
                    .getJSONObject("2025-06-08")
                    .getJSONArray("1")
                    .getInt(1),
            )
            db.mobileTexts(JSONObject().put("reading-v1", reader), result)
            assertFalse(checkNotNull(db.shelfState("text-filters-2")).getBoolean("enabled"))
            assertNull(db.shelfState("text-filters-1"))
        }
    }

    @Test
    fun manualFoldersExpandByVolumeAndOnlyKeepKnownBooks() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use {
                it.execute("CREATE TABLE desktop_state(name TEXT PRIMARY KEY, data TEXT)")
                it.execute("CREATE TABLE books(id INTEGER PRIMARY KEY)")
                it.execute("CREATE TABLE m_series_books(book INTEGER, sid INTEGER, ord INTEGER)")
                it.execute("INSERT INTO books VALUES(2),(4),(7),(8)")
                it.execute("INSERT INTO m_series_books VALUES(2,1,1),(7,1,0),(30,1,2)")
            }
            db.mobileShelfOrder("series-2,30,bad")
            assertNull(db.shelfState("shelf"))
            db.mobileShelfOrder("8,series-1,4,series-1,30,7,bad")
            assertEquals("[8,7,2,4]", db.shelfState("shelf")?.getJSONArray("order").toString())
        }
    }

    @Test
    fun libraryOnlyRestoreKeepsManualExclusionsAndRechecksChapterTypeHints() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use {
                it.execute("CREATE TABLE desktop_state(name TEXT PRIMARY KEY, data TEXT)")
                it.execute("CREATE TABLE books(id INTEGER PRIMARY KEY)")
                it.execute("CREATE TABLE chapter_types(book INTEGER, chapter INTEGER, kind TEXT)")
                it.execute("CREATE TABLE m_chapters(id INTEGER, book INTEGER, num INTEGER)")
                it.execute("CREATE TABLE m_chapter_extras(ch INTEGER, reason TEXT)")
                it.execute("CREATE TABLE m_shelf_detached(book INTEGER)")
            }
            db.mobileShelfMetadata()
            assertNull(db.shelfState("folders"))
            db.createStatement().use {
                it.execute("INSERT INTO books VALUES(2)")
                it.execute("INSERT INTO m_shelf_detached VALUES(2),(2),(9)")
                it.execute("INSERT INTO m_chapters VALUES(15,2,1),(16,2,2),(17,2,3)")
                it.execute(
                    "INSERT INTO m_chapter_extras VALUES(15,'目录'),(16,'未知'),(17,'封面与扉页'),(18,'目录')"
                )
            }
            db.mobileShelfMetadata()
            val folders = checkNotNull(db.shelfState("folders"))
            assertEquals("[2]", folders.getJSONArray("detached").toString())
            assertTrue(folders.getJSONArray("bindings").isEmpty)
            db.createStatement().use { s ->
                s.executeQuery("SELECT kind FROM chapter_types ORDER BY chapter").use {
                    assertTrue(it.next())
                    assertEquals("目录", extraReason("起始页", "甲 乙", it.getString(1)))
                    assertTrue(it.next())
                    assertEquals("封面与扉页", extraReason("页面", "作者", it.getString(1)))
                    assertEquals("", extraReason("第一章", "小说正文", it.getString(1)))
                    assertFalse(it.next())
                }
            }
        }
    }
}
