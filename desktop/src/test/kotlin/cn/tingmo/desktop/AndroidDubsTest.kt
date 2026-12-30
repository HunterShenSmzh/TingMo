package cn.tingmo.desktop

import java.sql.DriverManager
import org.junit.Assert.*
import org.junit.Test

class AndroidDubsTest {
    @Test
    fun chapterLanguageAndHandwrittenSpeechTakePrecedence() {
        val mode = checkNotNull(mobileTargets("English|Japanese"))
        assertEquals("Good.", mode.draft("旁白", "", "English", "Good."))
        assertEquals("海風。", mode.draft("船长", "", "Japanese", "海風。"))
        assertNull(mode.draft("船长", "手工修订。", "Japanese", "海風。"))
        assertNull(mode.draft("船长", "", "English", "Good."))
        assertNull(mode.draft("旁白", "", "Japanese", "海風。"))
        assertNull(checkNotNull(mobileTargets("|English")).draft("旁白", "", "", "Empty."))
    }

    @Test
    fun malformedAndPrivateValuesDoNotBecomeScripts() {
        for (value in
            listOf(null, "Japanese", "", "|", "private|", "en|ja", "|English|")) assertNull(
            value,
            mobileTargets(value),
        )
        val mode = checkNotNull(mobileTargets("Japanese|Japanese"))
        for (words in
            listOf(null, " ", "X".repeat(1001), "Bearer private-fixture", "token=1")) assertNull(
            mode.draft("旁白", "", "Japanese", words)
        )
        assertNull(mode.draft("旁白", "", null, "中"))
    }

    @Test
    fun onlySafeDefaultsWithMatchingBooksCanBeRestored() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use {
                it.execute("CREATE TABLE books(id INTEGER)")
                it.execute("CREATE TABLE reading(book INTEGER, visited INTEGER)")
                it.execute("CREATE TABLE m_dub_books(book INTEGER, mode TEXT)")
                it.execute("INSERT INTO books VALUES(1),(2),(3)")
                it.execute("INSERT INTO reading VALUES(1,1),(2,2),(3,3)")
                it.execute(
                    "INSERT INTO m_dub_books VALUES(1,'French|'),(2,'|Japanese'),(3,'bad'),(9,'|English')"
                )
            }
            val prefs = db.mobileLanguagesByBook()
            assertEquals(setOf("1", "2"), prefs.keySet())
            assertEquals("French", prefs.getJSONObject("1").getString("narrator"))
            assertEquals("", prefs.getJSONObject("1").getString("dialogue"))
            assertEquals("Japanese", prefs.getJSONObject("2").getString("dialogue"))
        }
    }
}
