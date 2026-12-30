package cn.tingmo.desktop

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookImportTest {
    @get:Rule val temp = TemporaryFolder()

    private fun zip(name: String, vararg items: Pair<String, String>): File {
        val file = temp.newFile(name)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, raw) in items) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(raw.toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }

    @Test
    fun zipSelectionReportsIndividualFailuresAndDeduplicatesContents() {
        val html =
            "<title>港口</title><meta name='author' content='小船'><p>远山。</p><script>bad()</script>"
        val zip =
            zip(
                "作品.zip",
                "甲/01.txt" to "海上。",
                "甲/02.html" to html,
                "乙/03.txt" to "海上。",
                "乙/损坏.epub" to "bad",
                "略过.zip" to "nested",
            )
        val root = temp.newFolder()
        DesktopApi(root).use { api ->
            val params = JSONObject().put("path", zip.path)
            val list = api.call("archiveEntries", params).getJSONArray("entries")
            assertEquals(4, list.length())
            assertEquals("甲/01.txt", list.getString(0))
            val one = api.call("importBook", params.put("selected", JSONArray().put(1)))
            assertEquals(1, one.getJSONArray("ids").length())
            val opened = api.call("open", JSONObject().put("book", one.getLong("id")))
            assertEquals("远山。", opened.getString("body"))
            assertEquals("小船", opened.getJSONObject("book").getString("author"))
            val all = api.call("importBook", JSONObject().put("path", zip.path))
            assertEquals(2, all.getJSONArray("ids").length())
            assertEquals(3, all.getJSONArray("entries").length())
            assertEquals(
                "乙/损坏.epub",
                all.getJSONArray("failures").getJSONObject(0).getString("name"),
            )
            assertEquals(2, api.call("library", JSONObject()).getJSONArray("books").length())
            assertThrows(IllegalArgumentException::class.java) {
                api.call("importBook", params.put("selected", JSONArray().put(4)))
            }
            assertTrue(root.listFiles().orEmpty().none { it.extension == "tmp" })
        }
    }

    @Test
    fun invalidArchiveNamesAndExcessEntriesAreRejectedBeforeAnyImport() {
        Library(temp.newFolder()).use { db ->
            val unsafe = zip("不安全.zip", "保留.txt" to "甲。", "../逸出.txt" to "乙。")
            assertThrows(IllegalArgumentException::class.java) { db.importBook(unsafe) }
            val many = zip("过多.zip", *Array(101) { "$it.txt" to "第 $it 册。" })
            assertThrows(IllegalArgumentException::class.java) { db.importBook(many) }
            assertTrue(db.books().isEmpty())
        }
    }

    @Test
    fun docxAndFictionBookHaveChaptersMetadataAndEmbeddedCover() {
        val document =
            zip(
                "记录.docx",
                "word/document.xml" to
                    """<w:document><w:body>
            <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>启程</w:t></w:r></w:p>
            <w:p><w:r><w:t>靠岸。</w:t></w:r></w:p></w:body></w:document>""",
            )
        val cover =
            ByteArrayOutputStream().also {
                ImageIO.write(BufferedImage(16, 20, BufferedImage.TYPE_INT_RGB), "png", it)
            }
        val fb = temp.newFile("档案.fb2")
        fb.writeText(
            """<FictionBook xmlns:l="http://www.w3.org/1999/xlink">
              <description><title-info><author><nickname>石头</nickname></author><book-title>灯塔</book-title>
              <coverpage><image l:href="#c"/></coverpage></title-info></description>
              <body><section><title><p>行船</p></title><p>晨光。</p></section></body>
              <binary id="c" content-type="image/png">${Base64.getEncoder().encodeToString(cover.toByteArray())}</binary></FictionBook>"""
        )
        Library(temp.newFolder()).use { db ->
            val docId = db.importBook(document)
            assertEquals("启程", db.chapters(docId).single().title)
            assertEquals("靠岸。", db.passage(docId, 1).body)
            val fbId = db.importBook(fb)
            val book = db.books(fbId).single()
            assertEquals("灯塔", book.title)
            assertEquals("石头", book.details.author)
            assertTrue(book.original)
            assertEquals("晨光。", db.passage(fbId, 1).body)
        }
    }

    @Test
    fun localPalmAndUmdSamplesUseSharedReaders() {
        val raw = "<html><p>码头。</p></html>".toByteArray()
        val mobi =
            ByteBuffer.allocate(134 + raw.size)
                .apply {
                    putLong(60, 0x424f4f4b4d4f4249L)
                    putShort(76, 2)
                    putInt(78, 94)
                    putInt(86, 134)
                    putShort(94, 1)
                    putInt(98, raw.size)
                    putShort(102, 1)
                    putInt(110, 0x4d4f4249)
                    putInt(114, 24)
                    putInt(122, 65001)
                    position(134)
                    put(raw)
                }
                .array()
        val payload =
            ByteArrayOutputStream()
                .apply {
                    DeflaterOutputStream(this).use {
                        it.write("月色。".toByteArray(Charsets.UTF_16LE))
                    }
                }
                .toByteArray()
        val umd =
            ByteBuffer.allocate(19 + payload.size)
                .order(ByteOrder.LITTLE_ENDIAN)
                .apply {
                    putInt(0xde9a9b89.toInt())
                    put(byteArrayOf(35, 1, 0, 1, 6, 1, 36))
                    putInt(1)
                    putInt(payload.size + 9)
                    put(payload)
                }
                .array()
        Library(temp.newFolder()).use { db ->
            for (ext in listOf("mobi", "azw3")) {
                val file = temp.newFile("行记.$ext").apply { writeBytes(mobi) }
                val id = db.importBook(file)
                assertEquals("码头。", db.passage(id, 1).body)
            }
            val id = db.importBook(temp.newFile("夜.umd").apply { writeBytes(umd) })
            assertEquals("月色。", db.passage(id, 1).body)
            val protected =
                temp.newFile("受保护.azw3").apply { writeBytes(mobi.clone().also { it[107] = 2 }) }
            assertThrows(IllegalArgumentException::class.java) { db.importBook(protected) }
        }
    }
}
