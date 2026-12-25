package cn.tingmo.app

import android.app.Application
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SourceStoreTest {
    @Test
    fun insertMissingChaptersWithoutReplacingBooksOrInvalidatingProgress() {
        Library(RuntimeEnvironment.getApplication()).use { db ->
            val rule = fixtureSource()
            db.saveSourceProfiles(listOf(rule))
            val hit = SourceHit("https://books.example/book", "山河", "甲", "游记")
            val entries = (1..3).map { SourceEntry("https://books.example/c$it", "章节$it") }
            val order = entries.mapIndexed { index, entry -> entry.url to index }.toMap()
            val id = db.storeSourceEntry(rule, hit, entries[1], "渡河。", order)
            val middle = db.chapters(id).single()
            assertEquals(NARRATOR, db.cast(id).single().name)
            assertEquals("游记", db.description(id))
            db.readPosition(id, middle.id, 1)
            db.bookmark(Passage(middle.id, middle.title, 1, "河", "停留"))
            db.append(middle, Page(listOf(Actor(NARRATOR)), listOf(Cue(1, "渡河。", NARRATOR))), 1)
            db.clip(middle.id, 1, "cached".digest(), 1000L, 25L)
            db.editBook(id, "山河游记", "甲", "自定义简介")
            db.storeSourceEntry(rule, hit, entries.first(), "启程。", order)
            db.storeSourceEntry(rule, hit, entries.last(), "出发。".repeat(4000), order)
            db.storeSourceEntry(rule, hit, entries[1], "改写。", order)
            val rows = db.chapters(id)
            assertEquals(listOf(1, 2, 3, 4), rows.map { it.no })
            assertEquals(middle.id, rows[1].id)
            assertTrue(rows[1].done)
            assertEquals("渡河。", db.body(middle.id))
            assertEquals("cached".digest(), db.lines(middle.id).single().clip)
            assertEquals(middle.id, db.books().single().reading)
            assertEquals("停留", db.bookmarks(id).single().note)
            assertEquals("自定义简介", db.description(id))
            assertEquals("山河游记", db.books().single().name)
            assertEquals(order.keys, db.sourceDownloaded(rule, hit.url).second)
            db.setSource(rule.origin, false)
            assertFalse(db.sourceProfiles().single().enabled)
            db.setSource(rule.origin, null)
            assertTrue(db.sourceProfiles().isEmpty())
            assertEquals(SourceOrigin(rule.origin, hit.url), db.sourceOrigin(id))
            db.saveSourceProfiles(listOf(rule))
            assertEquals(id, db.sourceDownloaded(rule, hit.url).first)
            db.clear(id, true)
            assertNull(db.sourceOrigin(id))
            assertTrue(db.sourceDownloaded(rule, hit.url).second.isEmpty())
            assertTrue(db.sourceProfiles().single().enabled)
        }
    }
}
