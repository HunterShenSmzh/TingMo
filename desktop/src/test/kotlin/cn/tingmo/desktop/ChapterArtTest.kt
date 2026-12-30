package cn.tingmo.desktop

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChapterArtTest {
    @get:Rule val temp = TemporaryFolder()

    private fun png(width: Int = 140, height: Int = 80): ByteArray =
        ByteArrayOutputStream().use {
            ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", it)
            it.toByteArray()
        }

    private fun epub(marks: Boolean = true): File {
        val file = temp.newFile(if (marks) "illustrated.epub" else "plain.epub")
        ZipOutputStream(file.outputStream()).use { out ->
            fun add(name: String, bytes: ByteArray) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
            fun text(name: String, data: String) = add(name, data.toByteArray())
            text(
                "META-INF/container.xml",
                """<container><rootfiles><rootfile full-path="O/p.opf"/></rootfiles></container>""",
            )
            text(
                "O/p.opf",
                """<package><metadata><title>浮岛</title></metadata><manifest>
                <item id="first" href="a.xhtml" media-type="application/xhtml+xml"/>
                <item id="second" href="b.xhtml" media-type="application/xhtml+xml"/>
                </manifest><spine><itemref idref="first"/><itemref idref="second"/></spine></package>""",
            )
            val refs =
                if (marks)
                    """<a epub:type="noteref" href="#dock">①</a>近岸<a role="doc-noteref"
                       href="notes.xhtml#sea">[2]</a>"""
                else "①近岸[2]"
            val images =
                if (marks)
                    """<img src="i/sky%20blue.png" alt="海面"/><img src="i/sky%20blue.png"/>
                       <img src="i/bad.png"/><img src="i/large.png"/><img src="i/test.svg"/>
                       <img src="https://example.invalid/logo.png"/><img src="//example.invalid"/>
                       <img src="data:image/png;base64,AAAA"/>"""
                        .replace(Regex(">\\s+<"), "><")
                else ""
            val type = if (marks) """epub:type="footnote"""" else ""
            text(
                "O/a.xhtml",
                """<html><body><h1>灯塔</h1><p>🌊晨雾$refs$images。扬帆。</p><aside id="dock" $type>潮间带</aside><p><a href="https://example.invalid/">尾声</a>。</p></body></html>""",
            )
            text(
                "O/b.xhtml",
                """<html><body><aside role="doc-endnote">独立注释。</aside></body></html>""",
            )
            text(
                "O/notes.xhtml",
                """<html><body><p id="sea">深海<script>untrusted()</script>海沟</p></body></html>""",
            )
            add("O/i/sky blue.png", png())
            add("O/i/large.png", png(16385, 1))
            text("O/i/bad.png", "not an image")
            text("O/i/test.svg", """<svg><script>untrusted()</script></svg>""")
        }
        return file
    }

    private fun JSONArray.objects() = List(length()) { getJSONObject(it) }

    @Test
    fun imagesAndLocalFootnotesSurviveRemovingSourceAndAudioFreeBackup() {
        val root = temp.newFolder()
        val original = epub()
        val restored = temp.newFolder()
        val id =
            Library(root).use { db ->
                val book = db.importBook(original)
                assertEquals(book, db.importBook(original))
                val chapter = db.passage(book, 1)
                val src = chapter.body
                val draft = db.chapterArt.withoutNotes(book, 1, src)
                assertEquals(src.length, draft.length)
                assertEquals(src.indexOf("扬帆"), draft.indexOf("扬帆"))
                assertTrue(src.contains("🌊晨雾①近岸[2]。扬帆。"))
                assertEquals(src.indexOf("[2]"), db.journal.search(book, "[2]", 1).single().offset)
                assertEquals(src.indexOf("潮间带"), db.journal.search(book, "潮间带", 1).single().offset)
                val cues = db.cues(book, chapter)
                assertEquals(cues, db.cues(book, chapter))
                assertTrue(cues.none { "①" in it.text || "[2]" in it.text || "潮间带" in it.text })
                assertTrue(cues.any { it.text.contains("尾声") })
                assertTrue(db.cues(book, db.passage(book, 2)).single().text.isBlank())
                db.saveReading(book, 1, src.indexOf("扬帆"))
                db.snapshot(File(restored, "library.sqlite"), false)
                book
            }
        assertTrue(original.delete())
        DesktopApi(restored).use { api ->
            val scope = JSONObject().put("book", id)
            val section = api.call("open", scope)
            val body = section.getString("body")
            assertEquals(body.indexOf("扬帆"), section.getInt("offset"))
            val marks = section.getJSONArray("art").objects()
            assertEquals(4, marks.size)
            assertFalse(marks.toString().contains("example.invalid"))
            val photos = marks.filter { it.getString("kind") == "image" }
            assertEquals(2, photos.size)
            assertEquals(photos[0].getInt("id"), photos[1].getInt("id"))
            assertEquals(140, photos[0].getInt("w"))
            assertEquals("海面", photos[0].getString("label"))
            assertEquals(body.indexOf("。扬帆"), photos[0].getInt("anchor"))
            scope.put("id", photos[0].getInt("id"))
            val bytes =
                Base64.getDecoder().decode(api.call("inlineImage", scope).getString("image"))
            assertEquals(80, ImageIO.read(bytes.inputStream()).height)
            val notes = marks.filter { it.getString("kind") == "note" }
            assertEquals(body.indexOf("①"), notes[0].getInt("anchor"))
            assertEquals(3, notes[1].getInt("width"))
            fun note(i: Int): String =
                api.call("inlineNote", scope.put("id", notes[i].getInt("id"))).getString("note")
            assertEquals("潮间带", note(0))
            assertTrue(note(1).contains("海沟"))
            assertFalse(note(1).contains("untrusted"))
            assertTrue(api.call("inlineNote", scope.put("book", id + 1)).isNull("note"))
            assertTrue(api.call("inlineImage", scope.put("id", 1)).isNull("image"))
        }
    }

    @Test
    fun enrichingOldBookPreservesCueIdsAndManualSpeech() {
        Library(temp.newFolder()).use { db ->
            val book = db.importBook(epub(false))
            val passage = db.passage(book, 1)
            val old = db.cues(book, passage)
            val first = old.first { "①" in it.text }
            val edit = CueEdit(first.id, null, null, null, true, "我的朗读稿")
            db.updateCues(book, 1, listOf(edit))
            assertEquals(book, db.importBook(epub()))
            val loaded = db.cues(book, passage)
            assertEquals(old.map { it.id to it.start }, loaded.map { it.id to it.start })
            assertTrue(loaded.none { "①" in it.text || "潮间带" in it.text })
            val row = db.updateCues(book, 1, listOf(edit)).single()
            assertFalse(row.text.contains("①"))
            assertEquals("我的朗读稿", row.speech)
            assertEquals(4, db.chapterArt.marks(book, 1).length())
        }
    }
}
