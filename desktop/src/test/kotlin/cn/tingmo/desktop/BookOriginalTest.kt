package cn.tingmo.desktop

import java.io.File
import java.sql.DriverManager
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookOriginalTest {
    @get:Rule val temp = TemporaryFolder()

    private val chapter = "第一章 启程\n云朵在水面上。"

    private fun Library.add(file: File, inode: Long = 2L): Long =
        importBooks(file, originStamp = "1:" + inode + ":" + file.length() + ":3:4:5")
            .entries
            .single()
            .id

    private fun request(vararg ids: Long) =
        JSONObject().put("action", "inspect").put("books", JSONArray(ids.toList()))

    private fun Library.origin(book: Long) =
        bookOriginals(request(book)).getJSONArray("items").getJSONObject(0)

    @Test
    fun onlyFreshSingleDocumentsGetAuthority() {
        val file = temp.newFile("云.txt").apply { writeText(chapter) }
        val other = temp.newFile("夜色.txt").apply { writeText(chapter) }
        Library(temp.newFolder()).use { db ->
            val id = db.add(file)
            assertEquals(file.path, db.origin(id).getString("path"))
            assertEquals(64, db.origin(id).getString("hash").length)
            val scan = db.origin(id).put("action", "match").put("encoding", "自动")
            assertEquals(id, db.bookOriginals(scan).getLong("id"))
            assertFalse(db.bookOriginals(scan.put("encoding", "GB18030")).has("id"))
            assertEquals(id, db.add(file))
            assertTrue(db.origin(id).has("path"))
            assertEquals(id, db.add(other, 3))
            assertFalse(db.bookOriginals(scan.put("encoding", "自动")).has("id"))
            assertFalse(db.origin(id).has("path"))
            assertEquals(id, db.add(file))
            assertFalse(db.origin(id).has("path"))
            other.writeText("第一章 风\n改变的正文。")
            assertFalse(db.origin(db.add(other, 7)).has("path"))
        }
        Library(temp.newFolder()).use { db ->
            val id = db.importBook(file)
            assertEquals(id, db.add(file))
            assertFalse(db.origin(id).has("path"))
        }
        Library(temp.newFolder()).use { db ->
            val id = db.add(file)
            assertEquals(id, db.importText("云", chapter))
            assertFalse(db.origin(id).has("path"))
        }
    }

    @Test
    fun archiveAndBackupNeverGrantFileAccess() {
        val original = temp.newFile("云.txt").apply { writeText(chapter) }
        val archive = temp.newFile("远航.zip")
        ZipOutputStream(archive.outputStream()).use {
            it.putNextEntry(ZipEntry("云.txt"))
            it.write(chapter.toByteArray())
            it.closeEntry()
        }
        val backup = File(temp.newFolder(), "books.sqlite")
        Library(temp.newFolder()).use { db ->
            val id = db.add(original)
            assertTrue(db.origin(id).has("path"))
            db.snapshot(backup, true)
            DriverManager.getConnection("jdbc:sqlite:" + backup.absolutePath).use { copy ->
                copy.createStatement().use { statement ->
                    statement.executeQuery("SELECT * FROM shelf_original").use {
                        assertFalse(it.next())
                    }
                    statement.executeUpdate(
                        "INSERT INTO shelf_original VALUES($id,'a','b','c','d',0)"
                    )
                }
            }
            assertThrows(IllegalArgumentException::class.java) { verifySnapshot(backup) }
            assertEquals(id, db.add(archive))
            assertFalse(db.origin(id).has("path"))
        }
    }

    @Test
    fun removalGroupsSharedTakesAndProtectsAnotherBooksPreviousVersion() {
        Library(temp.newFolder()).use { db ->
            val ids = (1..3).map { db.importText("第${it}册", "第一章\n港口的第${it}艘船。") }
            for (book in ids) db.cues(book, db.openPassage(book, 1))
            val repeated = "a".repeat(64)
            val shared = "b".repeat(64)
            val other = "c".repeat(64)
            db.setRecording(ids[0], 1, 1, null, repeated, 100)
            db.setRecording(ids[1], 1, 1, null, repeated, 100)
            db.setRecording(ids[1], 1, 1, repeated, shared, 100)
            db.setRecording(ids[2], 1, 1, null, shared, 100)
            db.setRecording(ids[2], 1, 1, shared, other, 100)
            val query = request(ids[0], ids[1]).put("includeAudio", true)
            val preview = db.bookOriginals(query)
            val entries = preview.getJSONObject("audio").getJSONArray("entries")
            assertEquals(3, entries.length())
            assertEquals(repeated, entries.getJSONArray(0).getString(0))
            assertEquals(0, entries.getJSONArray(0).getInt(3))
            assertEquals(1, entries.getJSONArray(1).getInt(3))
            query.put("action", "remove").put("revision", preview.getString("revision"))
            assertEquals(2, db.bookOriginals(query).getInt("removed"))
            assertEquals(shared, db.recording(ids[2], 1, 1).previous)
            assertEquals(other, db.recording(ids[2], 1, 1).current)
        }
    }

    @Test
    fun removalIsAtomicAndCannotRecycleAnOldId() {
        val source = temp.newFile("水面.txt").apply { writeText(chapter) }
        Library(temp.newFolder()).use { db ->
            val kept = db.importText("另一册", "第一章 启程\n天空飘过一片云。")
            val id = db.add(source)
            db.openPassage(id, 1)
            db.bookmark(id, 1, 0, "测试", "备注")
            db.bookmark(kept, 1, 0, "保留", "笔记")
            db.state("text-filters-" + id, """{"enabled":true}""")
            val stale = db.bookOriginals(request(kept, id)).getString("revision")
            db.updateBook(id, "新书名", BookDetails())
            assertThrows(IllegalArgumentException::class.java) {
                db.bookOriginals(request(kept, id).put("action", "remove").put("revision", stale))
            }
            assertEquals(2, db.books().size)
            val revision = db.bookOriginals(request(id)).getString("revision")
            val result =
                db.bookOriginals(request(id).put("action", "remove").put("revision", revision))
            assertEquals(1, result.getInt("removed"))
            assertEquals(kept, db.books().single().id)
            assertEquals(1, db.bookmarks(kept).size)
            assertTrue(db.bookmarks(id).isEmpty())
            assertEquals("{}", db.state("text-filters-" + id))
            assertEquals(chapter, source.readText())
            assertTrue(db.add(source) > id)
        }
    }
}
