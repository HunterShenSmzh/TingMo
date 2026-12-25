package cn.tingmo.app

import android.app.Application
import android.net.Uri
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ShelfTest {
    private lateinit var db: Library

    @Before
    fun setup() {
        db = Library(RuntimeEnvironment.getApplication())
    }

    @After
    fun close() {
        db.close()
    }

    @Test
    fun groupMembershipIsManyToManyAndPinsSurviveMetadataEdits() {
        val a = db.add(Importer.text("远山", "上山。"))
        val b = db.add(Importer.text("小河", "过河。"))
        val c = db.add(Importer.text("草地", "回家吧，我们还有很长的路。"))
        db.saveGroup(0, "  收藏  ")
        db.saveGroup(0, "A")
        assertThrows(IllegalArgumentException::class.java) { db.saveGroup(0, " a ") }
        assertThrows(IllegalArgumentException::class.java) { db.saveGroup(0, "未分组") }
        val (first, second) = db.shelfIndex().groups.keys.toList()
        db.assignGroup(setOf(a, b), first, true)
        db.assignGroup(setOf(b), second, true)
        db.assignGroup(setOf(a, b), first, true)
        db.saveGroup(second, "完结")
        db.pinBooks(setOf(a), true)
        val cover = "cover".digest()
        db.editBook(a, " 山 ", "Li", " 柔和的风。", cover)
        assertEquals("柔和的风。", db.description(a))
        assertEquals(cover, db.coverImage(a))
        assertThrows(IllegalArgumentException::class.java) {
            db.editBook(a, "错误", "", "", "../invalid")
        }
        val all = db.books()
        assertEquals("山", all.single { it.id == a }.name)
        val index = db.shelfIndex()
        assertEquals(setOf(first, second), index.labels[b])
        assertEquals("收藏", index.groups[first])
        assertEquals("完结", index.groups[second])
        fun list(group: Long, query: String = "", reverse: Boolean = false) =
            index.arrange(all, group, query, ShelfOrder.ADDED, reverse).map { it.id }
        assertEquals(listOf(a, c, b), list(0))
        assertEquals(listOf(a, b, c), list(0, reverse = true))
        assertEquals(listOf(a), list(first, "li"))
        assertEquals(listOf(c), list(-1))
        assertEquals(listOf(b), list(second))
        db.pinBooks(setOf(a), false)
        assertEquals(c, db.shelfIndex().arrange(all, 0, "", ShelfOrder.LENGTH, false).first().id)
        db.removeGroup(first)
        assertEquals(setOf(second), db.shelfIndex().labels[b])
        assertNull(db.shelfIndex().labels[a])
        db.assignGroup(setOf(b), second, false)
        assertTrue(db.shelfIndex().labels.isEmpty())
        db.editBook(a, "山", "Li", db.description(a), "")
        assertNull(db.coverImage(a))
        assertEquals(3, db.books().size)
    }

    @Test
    fun incrementalScanUsesMetadataAndEncodingAndForgetsDeletedBooks() {
        val book = db.add(Importer.text("来信", "一封信。"))
        val source = ShelfSource(Uri.parse("content://shelf/tree/a/document/b"), "b.txt", 100, 200)
        db.markScanned(source, "自动", book)
        assertEquals(book, db.scanMatch(source, "自动"))
        assertNull(db.scanMatch(source.copy(modified = 101), "自动"))
        assertNull(db.scanMatch(source.copy(bytes = 201), "自动"))
        assertNull(db.scanMatch(source, "GB18030"))
        assertNull(
            db.scanMatch(source.copy(uri = Uri.parse("content://shelf/tree/a/document/c")), "自动")
        )
        db.markScanned(source.copy(modified = 0), "自动", book)
        assertNull(db.scanMatch(source.copy(modified = 0), "自动"))
        db.clearShelfBooks(setOf(book), false)
        assertEquals(book, db.scanMatch(source, "自动"))
        db.clearShelfBooks(setOf(book), true)
        assertNull(db.scanMatch(source, "自动"))
    }

    @Test
    fun bulkAudioClearPreservesScriptsSharedClipsAndUnselectedBooks() {
        val hash = "shared".digest()
        fun prepare(text: String): Chapter {
            val id = db.add(Importer.text(text, text + "。"))
            val ch = db.chapters(id).single()
            db.append(
                ch,
                Page(listOf(Actor(NARRATOR)), listOf(Cue(1, db.body(ch.id), NARRATOR))),
                1,
            )
            db.clip(ch.id, 1, hash, 1200L, 100L)
            return ch
        }
        val a = prepare("晴天")
        val b = prepare("雨天")
        val c = prepare("雪天")
        val file = db.file(hash)
        file.parentFile!!.mkdirs()
        file.writeBytes(byteArrayOf(1, 2, 3))
        val ids = setOf(a.book, b.book)
        db.pinBooks(ids, true)
        db.clearShelfBooks(ids, false)
        assertTrue(file.exists())
        assertEquals("", db.lines(a.id).single().clip)
        assertFalse(db.chapter(b.id)!!.done)
        assertTrue(db.chapter(c.id)!!.done)
        assertEquals(ids, db.shelfIndex().pinned)
        db.clearShelfBooks(ids, true)
        assertEquals(c.book, db.books().single().id)
        assertTrue(db.shelfIndex().pinned.isEmpty())
        assertTrue(file.exists())
        db.clearShelfBooks(setOf(c.book), false)
        assertFalse(file.exists())
    }
}
