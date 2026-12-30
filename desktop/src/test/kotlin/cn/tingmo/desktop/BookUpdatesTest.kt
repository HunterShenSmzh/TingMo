package cn.tingmo.desktop

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookUpdatesTest {
    @get:Rule val temp = TemporaryFolder()
    private val version = "a".repeat(64)
    private val previous = "c".repeat(64)

    private fun annotate(db: Library, book: Long, n: Int) {
        val first = db.cues(book, db.passage(book, n)).first()
        db.saveReading(book, n, 1)
        db.bookmark(book, n, 1, "标记", "码头")
        db.journal.saveStudio(book, Selection(n, first.id))
        db.updateCues(book, n, listOf(CueEdit(first.id, "船长", "自然", 0.6, true, "手写稿")))
        db.setRecording(book, n, first.id, null, previous, 1200)
        db.setRecording(book, n, first.id, previous, version, 950)
        db.journal.saveListening(book, n, first.id, 100, first.start, version, true)
        db.journal.flagCue(book, n, first.id, "停顿")
    }

    private fun assertRetained(db: Library, book: Long, n: Int) {
        val rows = db.cues(book, db.passage(book, n))
        assertEquals("手写稿", rows.first().speech)
        assertEquals("船长", rows.first().role)
        assertEquals(Reading(n, 1), db.reading(book))
        assertEquals(n, db.books(book).single().listening?.chapter)
        assertEquals(n, db.journal.history(book).first().chapter)
        assertEquals(Selection(n, 1), db.journal.studio(book, n))
        assertEquals(Bookmark(n, 1, "标记", "码头"), db.bookmarks(book).single())
        assertEquals(n, db.journal.flags(book).single().chapter)
        assertEquals(version, db.recording(book, n, 1).current)
        assertEquals(previous, db.recording(book, n, 1).previous)
        assertEquals(950L, db.recordings(book, n)[1]?.durationMs)
    }

    private fun remote(book: Long, order: List<Int>, vararg indices: Int): JSONObject {
        val list = JSONArray()
        for (i in indices) list.put(
            JSONObject()
                .put("index", i)
                .put("title", "第" + order[i] + "章")
                .put("body", "行船" + order[i] + "。")
        )
        return JSONObject()
            .put("action", "network")
            .put("host", "books.example")
            .put("url", "https://books.example/novel")
            .put("book", book)
            .put("title", "夜航")
            .put("author", "舟")
            .put("order", JSONArray(order.map { "https://books.example/c/$it" }))
            .put("entries", list)
    }

    @Test
    fun fillingRemoteGapsRemapsAllReferencesAndNeverOverwritesStoredText() {
        val dir = temp.newFolder()
        val id =
            Library(dir).use { db ->
                val order = listOf(1, 2, 3, 4, 5)
                val id = db.sourceUpdate(remote(0, order, 1, 3)).getLong("id")
                assertEquals(2, db.chapters(id).size)
                annotate(db, id, 2)
                db.sourceUpdate(remote(id, order, 0, 2, 4))
                assertEquals((1..5).map { "第" + it + "章" }, db.chapters(id).map { it.title })
                assertRetained(db, id, 4)
                val replacement = remote(id, order, 3)
                replacement.getJSONArray("entries").getJSONObject(0).put("body", "原文被覆盖。")
                assertFalse(db.sourceUpdate(replacement).getBoolean("changed"))
                assertEquals("行船4。", db.passage(id, 4).body)
                assertThrows(IllegalArgumentException::class.java) {
                    db.sourceUpdate(remote(id, listOf(1, 4, 3, 7), 3))
                }
                assertEquals(5, db.chapters(id).size)
                db.snapshot(File(temp.newFolder(), "copy.sqlite"), true)
                id
            }
        Library(dir).use { db ->
            assertRetained(db, id, 4)
            val origin = db.sourceUpdate(JSONObject().put("action", "origin").put("book", id))
            assertEquals(5, origin.getJSONArray("links").length())
            assertEquals("https://books.example/novel", origin.getString("url"))
        }
    }

    @Test
    fun sourceUpdateRejectsOffSiteAndPartialBatches() {
        Library(temp.newFolder()).use { db ->
            val input = remote(0, listOf(1, 2), 0, 1)
            input.getJSONArray("order").put(1, "https://other.example/c/2")
            assertThrows(IllegalArgumentException::class.java) { db.sourceUpdate(input) }
            assertTrue(db.books().isEmpty())
        }
    }

    private fun inspect(db: Library, id: Long, file: File): JSONObject {
        val request = JSONObject().put("action", "inspect").put("book", id).put("path", file.path)
        val preview = db.sourceUpdate(request)
        return preview.put("action", "merge").put("book", id).put("path", file.path)
    }

    @Test
    fun remoteReorderIsExplicitAndKeepsManualIntroductionAndNotes() {
        Library(temp.newFolder()).use { db ->
            val initial = remote(0, listOf(1, 2, 3), 0, 1, 2).put("intro", "海上探险")
            val book = db.sourceUpdate(initial).getLong("id")
            assertEquals("海上探险", db.books(book).single().details.description)
            annotate(db, book, 2)
            val order = listOf(2, 3, 1)
            val shuffled = remote(book, order).put("intro", "覆盖旧简介")
            assertThrows(IllegalArgumentException::class.java) { db.sourceUpdate(shuffled) }
            assertRetained(db, book, 2)
            db.sourceUpdate(shuffled.put("allowReorder", true))
            assertEquals(order.map { "第" + it + "章" }, db.chapters(book).map { it.title })
            assertRetained(db, book, 1)
            assertEquals("海上探险", db.books(book).single().details.description)
            val ambiguous = remote(book, listOf(3, 2, 4), 2).put("allowReorder", true)
            assertThrows(IllegalArgumentException::class.java) { db.sourceUpdate(ambiguous) }
            assertRetained(db, book, 1)
        }
    }

    @Test
    fun reorderByBodyRetainsRepeatedTitlesSceneAndCompressionQueueButRejectsAmbiguousCopies() {
        val file = temp.newFile("重复标题.txt")
        Library(temp.newFolder()).use { db ->
            val first = "第一章 港口\n星光。"
            val second = "第一章 港口\n归航。"
            val book = db.importText("航船", first + "\n" + second)
            annotate(db, book, 2)
            val operation = JSONObject().put("action", "compression").put("book", book)
            db.manageAudio(operation.put("operation", "enqueue").put("chapter", 2))
            db.state("language", """{"books":{"$book":{"scenes":[{"chapter":2,"event":"归航"}]}}}""")
            file.writeText(second + "\n" + first)
            val update = inspect(db, book, file)
            assertTrue(update.getBoolean("displaced"))
            db.sourceUpdate(update)
            assertRetained(db, book, 1)
            assertEquals("归航。", db.passage(book, 1).body)
            val scenes =
                JSONObject(db.state("language"))
                    .getJSONObject("books")
                    .getJSONObject(book.toString())
                    .getJSONArray("scenes")
            assertEquals(1, scenes.getJSONObject(0).getInt("chapter"))
            val pending =
                db.manageAudio(operation.put("operation", "pending").put("enabled", true))
                    .getJSONArray("pending")
            assertEquals(1, pending.getJSONObject(0).getInt("chapter"))
            file.writeText(second + "\n" + first + "\n" + second)
            val ambiguous = inspect(db, book, file)
            assertTrue(ambiguous.getString("reason").isNotEmpty())
            assertThrows(IllegalArgumentException::class.java) { db.sourceUpdate(ambiguous) }
            assertRetained(db, book, 1)
        }
    }

    @Test
    fun localRevisionRequiresSameSnapshotAndUnambiguousText() {
        val original = "第一章 出航\n海上。\n第三章 码头\n夜幕。"
        val file = temp.newFile("海湾.txt")
        Library(temp.newFolder()).use { db ->
            val id = db.importText("海湾", original)
            annotate(db, id, 2)
            file.writeText(original.replace("第三章", "第二章 暴雨\n暴雨。\n第三章"))
            val update = inspect(db, id, file)
            assertEquals("", update.getString("reason"))
            assertTrue(update.getBoolean("reorders"))
            assertEquals(2, db.chapters(id).size)
            db.sourceUpdate(update)
            assertEquals(3, db.chapters(id).size)
            assertRetained(db, id, 3)
            assertEquals(id, db.importBook(file))
            val stale = inspect(db, id, file)
            file.writeText(original.replace("夜幕", "星河"))
            assertThrows(IllegalArgumentException::class.java) { db.sourceUpdate(stale) }
            val conflict = inspect(db, id, file)
            assertTrue(conflict.getString("reason").isNotEmpty())
            assertThrows(IllegalArgumentException::class.java) { db.sourceUpdate(conflict) }
            val copy = db.sourceUpdate(conflict.put("action", "copy")).getLong("id")
            assertNotEquals(id, copy)
            assertRetained(db, id, 3)
            assertEquals(2, db.chapters(copy).size)
            assertEquals("星河。", db.passage(copy, 2).body)
        }
    }

    private fun illustrated(name: String, extra: Boolean): File {
        val file = temp.newFile(name)
        ZipOutputStream(file.outputStream()).use { zip ->
            fun entry(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            entry(
                "META-INF/container.xml",
                """<container><rootfile full-path="main.opf"/></container>""",
            )
            val ref = if (extra) """<itemref idref="pre"/>""" else ""
            entry(
                "main.opf",
                """<package><manifest><item id="pre" href="p.html" media-type="text/html"/><item id="main" href="c.html" media-type="text/html"/></manifest><spine>$ref<itemref idref="main"/></spine></package>""",
            )
            entry("p.html", "<body><p>插入序章。</p></body>")
            entry(
                "c.html",
                """<body><p>海上星空<a epub:type="noteref" href="#n">①</a>。</p><aside epub:type="footnote" id="n">注释。</aside></body>""",
            )
        }
        return file
    }

    @Test
    fun epubFootnoteRetainsLocalIdentityAcrossInsertion() {
        Library(temp.newFolder()).use { db ->
            val id = db.importBook(illustrated("first.epub", false))
            val mark = db.chapterArt.marks(id, 1).getJSONObject(0)
            annotate(db, id, 1)
            db.sourceUpdate(inspect(db, id, illustrated("expanded.epub", true)))
            assertRetained(db, id, 2)
            assertEquals(0, db.chapterArt.marks(id, 1).length())
            val after = db.chapterArt.marks(id, 2)
            assertEquals(1, after.length())
            assertEquals(mark.getInt("id"), after.getJSONObject(0).getInt("id"))
            assertEquals("注释。", db.chapterArt.note(id, mark.getInt("id")))
        }
    }
}
