package cn.tingmo.app

import android.app.Application
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class JournalTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun splitAcrossLocalMidnightAndFilterByBook() {
        Library(app).use { db ->
            val a = db.add(Importer.text("甲", "甲的正文"))
            val b = db.add(Importer.text("乙", "乙的正文"))
            val zone = ZoneId.of("Asia/Shanghai")
            val today = LocalDate.of(2024, 3, 1)
            val end = today.atTime(LocalTime.of(0, 0, 12)).atZone(zone).toInstant().toEpochMilli()
            db.recordTime(a, false, 20000, end, zone)
            db.recordTime(b, true, 10000, end, zone)
            db.recordTime(b, true, 1500, end, zone)
            db.recordTime(a, true, 0, end, zone)
            assertEquals(
                listOf(JournalDay(today.minusDays(1), 8000, 0), JournalDay(today, 12000, 0)),
                db.days(a),
            )
            val all = db.days()
            assertEquals(JournalDay(today, 12000, 11500), all.last())
            val month = journalSummary(all, 1, 0, today)
            assertEquals(12000L, month.reading)
            assertEquals(1, month.active)
            assertEquals(31, month.buckets.size)
            assertEquals(29, journalSummary(all, 1, -1, today).buckets.size)
            val week = journalSummary(all, 0, 0, today)
            assertEquals(2, week.active)
            assertEquals(20000L, week.reading)
            assertEquals(11500L, week.listening)
            assertEquals(7, week.buckets.size)
            db.clear(b, true)
            db.recordTime(b, true, 1000, end, zone)
            assertEquals(db.days(a), db.days())
        }
    }

    @Test
    fun daylightSavingAndAggregateBucketsConserveTime() {
        Library(app).use { db ->
            val book = db.add(Importer.text("时区", "跨日测试"))
            val zone = ZoneId.of("America/New_York")
            val date = LocalDate.of(2024, 3, 10)
            val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            db.recordTime(book, true, 86400000L, end, zone)
            val all = db.days()
            assertEquals(3600000L, all.first().listening)
            assertEquals(23 * 3600000L, all.last().listening)
            val summary = journalSummary(all, 2, 0, date.plusYears(2))
            assertEquals(86400000L, summary.listening)
            assertTrue(summary.buckets.size <= 12)
            assertEquals(2, summary.active)
            assertEquals("1 小时 2 分", journalTime(3720000))
        }
    }

    @Test
    fun globalNotesUseLiteralSearchPersistEditsAndExportFilteredMarkdown() {
        Library(app).use { db ->
            val a = db.add(Importer.text("甲书", "第一章\n甲的段落\n第二章\n甲的尾声"))
            val b = db.add(Importer.text("乙书", "乙的段落"))
            val (a1, a2) = db.chapters(a)
            val b1 = db.chapters(b).single()
            db.bookmark(Passage(a2.id, a2.title, 1, "尾声"))
            db.bookmark(Passage(a1.id, a1.title, 0, "甲的\n段落", "100% Nice"))
            db.bookmark(Passage(b1.id, b1.title, 2, "另一段", "记录"))
            assertEquals(3, db.globalNotes(JournalQuery(), 100).size)
            val item = db.globalNotes(JournalQuery(text = "% nice"), 100).single()
            assertEquals(a, item.book)
            assertEquals(b, db.globalNotes(JournalQuery(text = "乙书"), 100).single().book)
            assertEquals(2, db.globalNotes(JournalQuery(mode = 1), 100).size)
            assertEquals(
                a2.id,
                db.globalNotes(JournalQuery(mode = 2), 100).single().passage.chapter,
            )
            db.bookmark(item.passage.copy(note = "![图](https://example.invalid/)\n<mark>"))
            val output = StringBuilder()
            assertEquals(2, db.exportMarkdown(JournalQuery(book = a), output))
            assertTrue(output.indexOf("第一章") < output.indexOf("第二章"))
            assertTrue(output.contains("> 甲的  \n> 段落"))
            assertTrue(output.contains("&lt;mark&gt;"))
            assertFalse(output.contains("![图]"))
            assertFalse(output.contains("乙书"))
            val changed = db.globalNotes(JournalQuery(text = "mark"), 100).single()
            db.removeBookmark(changed.passage.id)
            assertEquals(1, db.globalNotes(JournalQuery(book = a), 100).size)
        }
    }
}
