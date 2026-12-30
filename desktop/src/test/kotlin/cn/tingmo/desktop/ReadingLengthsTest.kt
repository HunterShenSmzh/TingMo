package cn.tingmo.desktop

import java.io.File
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReadingLengthsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun unevenBookAndSurrogateAnchorsSurviveOldSnapshotAndLazyFill() {
        val source = temp.newFolder()
        val first = "长".repeat(3400) + "𠀀"
        val second = "🌊靠岸。"
        val body = "第一章 出发\n$first\n第二章 到达\n$second"
        val expected = (first.length + 2).toDouble() / (first.length + second.length)
        val id =
            Library(source).use { db ->
                val book = db.importText("旧书", body)
                assertEquals(
                    listOf(first.length, second.length),
                    db.chapters(book).map { it.units },
                )
                db.saveReading(book, 2, 2)
                assertEquals(expected, db.books(book).single().progress, 1e-9)
                book
            }
        // A pre-index schema-2 database only has position rows for visited chapters.
        DriverManager.getConnection("jdbc:sqlite:" + File(source, "library.sqlite").path).use { raw
            ->
            raw.createStatement().use { it.executeUpdate("DELETE FROM positions WHERE chapter=1") }
        }
        val restored = temp.newFolder()
        Library(source).use { db -> db.snapshot(File(restored, "library.sqlite"), false) }
        Library(restored).use { db ->
            val legacy = (1.0 + 2.0 / second.length) / 2
            assertEquals(legacy, db.books().single().progress, 1e-9)
            assertNull(db.chapters(id).first().units)
            assertEquals(legacy, db.books().single().progress, 1e-9)
            assertNotNull(db.chapters(id, fillLengths = true).first().units)
            assertEquals(Reading(2, 2), db.reading(id))
            assertEquals(expected, db.books().single().progress, 1e-9)
        }
        Library(restored).use { db ->
            assertEquals(expected, db.books().single().progress, 1e-9)
            db.saveReading(id, 2, second.length)
            assertEquals(1.0, db.books().single().progress, 1e-9)
        }
    }

    @Test
    fun largeCatalogueOnlyNeedsCursorTableAndRecomputesAfterReorder() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            val lengths = ReadingLengths()
            db.createStatement().use {
                it.execute(
                    "CREATE TABLE positions(book INTEGER, chapter INTEGER, offset INTEGER, units INTEGER,PRIMARY KEY(book,chapter))"
                )
                it.executeUpdate(
                    """WITH RECURSIVE rows(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM rows WHERE n<30000)
                       INSERT INTO positions SELECT 1,n,0,CASE n WHEN 1 THEN 5 ELSE 1 END FROM rows"""
                )
                assertEquals(5.0 / 30004, lengths.progress(db, 1L, 30000, 2, 0, 1), 1e-9)
                it.executeUpdate(
                    "UPDATE positions SET units=CASE chapter WHEN 30000 THEN 5 ELSE 1 END"
                )
                lengths.invalidate()
                assertEquals(1.0 / 30004, lengths.progress(db, 1L, 30000, 2, 0, 1), 1e-9)
                db.rememberUnits(1L, 30001, 8)
                assertEquals(1.0 / 30012, lengths.progress(db, 1L, 30001, 2, 0, 1), 1e-9)
            }
        }
    }
}
