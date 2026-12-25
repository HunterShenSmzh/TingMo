package cn.tingmo.app

import android.app.Application
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ExtraFormatsTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private fun temp(bytes: ByteArray) =
        File.createTempFile("format-", ".tmp", app.cacheDir).apply { writeBytes(bytes) }

    private fun file(text: String) = temp(text.toByteArray())

    private fun zip(vararg entries: Pair<String, ByteArray>): File {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { archive ->
            for ((name, data) in entries) {
                archive.putNextEntry(ZipEntry(name))
                archive.write(data)
                archive.closeEntry()
            }
        }
        return temp(out.toByteArray())
    }

    private fun parse(file: File, name: String) = requireNotNull(ExtraFormats.read(file, name))

    @Test
    fun htmlParsesVisibleBodyAndPreservesSafeLinks() {
        val html =
            file(
                """<html><head><title>春天</title><meta name="author" content="阿文"></head>
            <body><h1>起风</h1><p>风吹过<a href="https://example.org/a">原野</a>。</p>
            <script>bad()</script><aside hidden>隐藏</aside>
            <h2>落雨</h2><p>下雨了。<a href="javascript:alert(1)">别去</a></p></body></html>"""
            )
        val m = parse(html, "小说.Html")
        assertEquals("春天", m.title)
        assertEquals("阿文", m.author)
        assertEquals(listOf("起风", "落雨"), m.parts.map { it.name })
        assertEquals("风吹过原野。", m.parts.first().body)
        assertEquals("下雨了。别去", m.parts.last().body)
        val link = m.art!!.chapters.getValue(1).single()
        assertEquals("web", link.kind)
        assertEquals(3, link.anchor)
        assertEquals(2, link.width)
        Library(app).use { db ->
            val id = db.add(m)
            assertEquals(link, db.chapterArt(db.chapters(id).first().id).single())
        }
    }

    @Test
    fun fictionBookUsesBodyMetadataImagesAndNotes() {
        val fb =
            file(
                """<?xml version="1.0" encoding="utf-8"?>
            <FictionBook xmlns:l="http://www.w3.org/1999/xlink">
            <description><title-info><author><nickname>墨</nickname></author><book-title>晨雾</book-title>
            <coverpage><image l:href="#pic"/></coverpage></title-info></description>
            <body><section><title><p>江边</p></title><p>入梦<a type="note" l:href="#n">1</a></p>
            <image l:href="#pic"/></section></body>
            <body name="notes"><section id="n"><p>释义</p></section></body>
            <binary id="pic" content-type="image/png">AQID</binary></FictionBook>"""
            )
        val m = parse(fb, "test.fb2")
        assertEquals("晨雾", m.title)
        assertEquals("墨", m.author)
        assertEquals("江边", m.parts.single().name)
        assertEquals("入梦1", m.parts.single().body)
        val art = m.art!!
        assertEquals("pic", art.cover)
        assertEquals(listOf("note", "image"), art.chapters.getValue(1).map { it.kind })
        assertEquals("释义", art.chapters.getValue(1).first().target)
        assertArrayEquals(byteArrayOf(1, 2, 3), art.embedded!!["pic"])
    }

    @Test
    fun docxPreservesHeadingsRunsFootnotesAndHyperlinks() {
        val doc =
            zip(
                "docProps/core.xml" to
                    "<cp:coreProperties><dc:title>散记</dc:title><dc:creator>陈</dc:creator></cp:coreProperties>"
                        .toByteArray(),
                "word/document.xml" to
                    """<w:document><w:body>
                <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>启程</w:t></w:r></w:p>
                <w:p><w:r><w:t>从</w:t></w:r><w:hyperlink r:id="r1"><w:r><w:t>这里</w:t></w:r></w:hyperlink>
                <w:r><w:footnoteReference w:id="2"/></w:r><w:r><w:t>出发。</w:t></w:r></w:p>
                </w:body></w:document>"""
                        .toByteArray(),
                "word/_rels/document.xml.rels" to
                    """<Relationships><Relationship Id="r1" Target="https://example.org"/></Relationships>"""
                        .toByteArray(),
                "word/footnotes.xml" to
                    """<w:footnotes><w:footnote w:id="2"><w:p><w:r><w:t>江口</w:t></w:r></w:p></w:footnote></w:footnotes>"""
                        .toByteArray(),
            )
        val m = parse(doc, "档案.docx")
        assertEquals("散记", m.title)
        assertEquals("陈", m.author)
        assertEquals("启程", m.parts.single().name)
        assertEquals("从这里〔2〕出发。", m.parts.single().body)
        assertEquals(listOf("web", "note"), m.art!!.chapters.getValue(1).map { it.kind })
    }

    @Test
    fun zipExpansionIsBoundedAndRetainsFilesUntilConsumerReturns() {
        val source =
            zip(
                "书/甲.txt" to "内容".toByteArray(),
                "乙.epub" to byteArrayOf(50),
                "__MACOSX/._乙.epub" to byteArrayOf(1),
                "ignore.bin" to byteArrayOf(2),
            )
        assertEquals(listOf("书/甲.txt", "乙.epub"), ExtraFormats.entries(source, "books.zip"))
        val files = mutableListOf<File>()
        assertTrue(
            ExtraFormats.expand(source, "books.zip") { f, name ->
                files += f
                assertTrue(f.isFile)
                assertFalse('/' in name)
                if (name == "甲.txt") assertEquals("内容", f.readText())
            }
        )
        assertEquals(2, files.size)
        assertTrue(files.none { it.exists() })
        val seen = mutableListOf<String>()
        ExtraFormats.expand(source, "books.zip", selected = setOf(1)) { _, entry -> seen += entry }
        assertEquals(listOf("乙.epub"), seen)
        ExtraFormats.expand(source, "books.zip", cancel = { true }) { _, _ -> fail("取消后不应解包") }
        val failures = mutableListOf<String>()
        ExtraFormats.expand(source, "books.zip", fail = { n, _ -> failures += n }) { _, name ->
            if (name == "甲.txt") error("无效的书")
            seen += name
        }
        assertEquals(listOf("书/甲.txt"), failures)
        assertEquals(2, seen.size)
        val oversized = zip("big.txt" to ByteArray(2 * 1024 * 1024))
        assertTrue(runCatching { ExtraFormats.entries(oversized, "bad.zip") }.isFailure)
        assertTrue(
            runCatching { ExtraFormats.entries(zip("../bad.txt" to byteArrayOf(1)), "bad.zip") }
                .isFailure
        )
        val epub = zip("META-INF/container.xml" to "<xml/>".toByteArray())
        assertTrue(ExtraFormats.entries(epub, "renamed.zip").isEmpty())
    }

    @Test
    fun largeWordFormattingDoesNotRequireOneDomNodePerRun() {
        val line =
            "<w:p><w:r><w:rPr><w:b/></w:rPr><w:t>风声</w:t></w:r><w:del><w:r><w:t>旧字</w:t></w:r></w:del></w:p>"
        val xml = "<w:document><w:body>" + line.repeat(19000) + "</w:body></w:document>"
        val text =
            parse(zip("word/document.xml" to xml.toByteArray()), "长文.docx").parts.joinToString("") {
                it.body
            }
        assertEquals(19000, text.count { it == '风' })
        assertFalse(text.contains("旧字"))
        val dtd = "<!DOCTYPE x [<!ENTITY y 'X'>]><w:p><w:t>&y;</w:t></w:p>"
        assertTrue(
            runCatching { parse(zip("word/document.xml" to dtd.toByteArray()), "错误.docx") }
                .isFailure
        )
    }

    @Test
    fun textUmdReadsChapterByteOffsetsAcrossCompressedBlocks() {
        fun num(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
        fun utf(s: String) = s.toByteArray(Charsets.UTF_16LE)
        val output = ByteArrayOutputStream()
        output.write(num(0xde9a9b89.toInt()))
        fun section(id: Int, data: ByteArray) {
            output.write(byteArrayOf(35, id.toByte(), 0, 1, (data.size + 5).toByte()))
            output.write(data)
        }
        fun data(bytes: ByteArray) {
            output.write(36)
            output.write(num(1))
            output.write(num(bytes.size + 9))
            output.write(bytes)
        }
        val a = utf("一段。\u2029接上。")
        val b = utf("另一段。")
        section(1, byteArrayOf(1, 1, 1))
        section(2, utf("题名"))
        section(3, utf("作者"))
        section(11, num(a.size + b.size))
        section(0x83, num(1))
        data(num(0) + num(a.size))
        section(0x84, num(1))
        data(byteArrayOf(2) + utf("甲") + byteArrayOf(2) + utf("乙"))
        for (chunk in listOf(a + b.copyOfRange(0, 2), b.copyOfRange(2, b.size))) {
            val z = ByteArrayOutputStream()
            DeflaterOutputStream(z).use { it.write(chunk) }
            data(z.toByteArray())
        }
        section(12, num(0))
        val m = parse(temp(output.toByteArray()), "小说.umd")
        assertEquals("题名", m.title)
        assertEquals("作者", m.author)
        assertEquals(listOf(Part("甲", "一段。\n接上。"), Part("乙", "另一段。")), m.parts)
        val comic = output.toByteArray().also { it[9] = 2 }
        assertTrue(runCatching { parse(temp(comic), "漫画.umd") }.isFailure)
    }

    private fun mobi(codec: Int, encrypted: Boolean = false): File {
        val title = "清风".toByteArray()
        val text = "<html><body><h1>开篇</h1><p>春天来了。</p></body></html>".toByteArray()
        val header = ByteBuffer.allocate(272 + title.size)
        header
            .putShort(0, codec.toShort())
            .putInt(4, text.size)
            .putShort(8, 1)
            .putShort(10, 4096)
            .putShort(12, if (encrypted) 2 else 0)
            .putInt(16, 0x4d4f4249)
            .putInt(20, 256)
            .putInt(28, 65001)
            .putInt(36, 8)
            .putInt(84, 272)
            .putInt(88, title.size)
            .putShort(242, 2)
        header.position(272)
        header.put(title)
        val records = mutableListOf(header.array())
        when (codec) {
            1 -> records += text
            2 -> {
                val compressed = ByteArrayOutputStream()
                for (i in text.indices step 8) {
                    val len = minOf(8, text.size - i)
                    compressed.write(len)
                    compressed.write(text, i, len)
                }
                records += compressed.toByteArray()
            }
            17480 -> {
                header.putInt(112, 2).putInt(116, 2)
                records += byteArrayOf(0)
                val huff = ByteBuffer.allocate(24 + 1024 + 256)
                huff.putInt(0x48554646).putInt(24).putInt(24).putInt(24 + 1024)
                for (i in 0..255) huff.putInt(24 + i * 4, 0x88)
                records += huff.array()
                val dic = ByteBuffer.allocate(20 + text.size)
                dic.putInt(0x43444943)
                    .putInt(16)
                    .putInt(1)
                    .putInt(0)
                    .putShort(2)
                    .putShort((0x8000 or text.size).toShort())
                    .put(text)
                records += dic.array()
            }
        }
        records[1] = records[1] + byteArrayOf(0x11, 0x82.toByte())
        var pos = 78 + 8 * records.size
        val bytes = ByteBuffer.allocate(pos + records.sumOf { it.size })
        bytes.putLong(60, 0x424f4f4b4d4f4249L).putShort(76, records.size.toShort())
        records.forEachIndexed { i, data ->
            bytes.putInt(78 + 8 * i, pos)
            bytes.position(pos)
            bytes.put(data)
            pos += data.size
        }
        return temp(bytes.array())
    }

    @Test
    fun palmTextSupportsRawLzAndHuffmanAndRejectsProtectedBooks() {
        for (codec in listOf(1, 2, 17480)) {
            val m = parse(mobi(codec), if (codec == 2) "sample.mobi" else "sample.azw3")
            assertEquals("清风", m.title)
            assertEquals(Part("开篇", "春天来了。"), m.parts.single())
        }
        assertTrue(runCatching { parse(mobi(1, true), "sample.azw3") }.isFailure)
        assertArrayEquals(
            "abcabcabc A".toByteArray(),
            ExtraPalm.palmDoc(byteArrayOf(97, 98, 99, 0x80.toByte(), 27, 0xc1.toByte())),
        )
        assertTrue(runCatching { ExtraPalm.palmDoc(byteArrayOf(0x80.toByte(), 0)) }.isFailure)
    }
}
