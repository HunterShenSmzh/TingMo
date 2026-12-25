package cn.tingmo.app

import java.io.File
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImportEdgeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun txtSupportsBomAndManualBig5() {
        val text = "序章\r\n繁體測試。\r\n第一章\r\n山色清亮。"
        val expected = listOf(Part("序章", "繁體測試。"), Part("第一章", "山色清亮。"))
        for (encoding in listOf("UTF-8", "UTF-16LE", "UTF-16BE", "GB18030", "Big5")) {
            val document = temp.newFile("$encoding.txt")
            val utf = encoding.startsWith("UTF-")
            document.writeText(if (utf) "\uFEFF$text" else text, charset(encoding))
            val selected = if (encoding == "Big5") encoding else "自动"
            assertEquals(
                encoding,
                expected,
                Importer.fromFile(document, document.name, selected).parts,
            )
        }
    }

    @Test
    fun txtBeginningWithPkRemainsText() {
        val document = temp.newFile("book.txt")
        val text = "PK 赛制说明\n该文件是正文。"
        document.writeText(text)
        assertEquals(text, Importer.fromFile(document, document.name).parts.single().body)
    }

    @Test
    fun unsupportedFileNamesHaveAnActionableError() {
        for (extension in listOf("doc", "docx", "pdf", "rar", "zip")) {
            val document = temp.newFile("book.$extension")
            document.writeText("可读文本。")
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    Importer.fromFile(document, document.name)
                }
            assertTrue(error.message.orEmpty().contains("转换"))
        }
    }

    @Test
    fun longSectionCanBreakBeforeOpenDialogue() {
        val narrative = "海".repeat(5000) + "。"
        val dialogue = "“" + "岸".repeat(1200) + "。" + "鸟".repeat(1000) + "”"
        val second = dialogue + "浪".repeat(4000)
        assertEquals(
            listOf(narrative, second),
            Importer.text("长章", narrative + second).parts.map { it.body },
        )
    }

    @Test
    fun epubPreservesInlineSpacesAndLinkLabels() {
        val document =
            epub(
                chapter =
                    """
                    <p><b>One</b> <i>two</i> <span>three</span>.</p>
                    <p><a href="https://example.invalid/source">外链文字</a> <a href="#note">站内文字</a> https://example.invalid/plain</p>
                    <p id="note"><ruby>銀<rp>（</rp><rt>ぎん</rt><rp>）</rp></ruby>行<!--评论--><br/>下一行</p>
                    <p>插图前<img src="cover.png" alt="本地图说明"/><img src="https://example.invalid/image.png" alt="远程图说明"/>插图后</p>
                    <script src="https://example.invalid/script.js">脚本内容</script>
                    <style>样式内容</style><p hidden="hidden">隐藏内容</p>
                    """
                        .trimIndent(),
                image = true,
            )
        assertEquals(
            "One two three.\n外链文字 站内文字 https://example.invalid/plain\n銀行\n下一行\n插图前插图后",
            Importer.fromFile(document, document.name).parts.single().body,
        )
    }

    @Test
    fun imageOnlyEpubHasReadableError() {
        val pages =
            listOf(
                """<img src="cover.png" alt="图注"/>""",
                """<h1>封面</h1><img src="cover.png" alt="图注"/>""",
                """<h1>封面</h1><svg xmlns="http://www.w3.org/2000/svg"><image href="cover.png"/></svg>""",
                """<h1>封面</h1><object type="image/png" data="cover.png"></object>""",
            )
        for (page in pages) {
            val document = epub(chapter = page, image = true)
            val error =
                assertThrows(IllegalArgumentException::class.java) {
                    Importer.fromFile(document, document.name)
                }
            assertTrue(
                error.message.orEmpty().contains("可读") || error.message.orEmpty().contains("图片")
            )
        }
    }

    @Test
    fun epubKeepsFootnoteLabelsAndVisibleFootnoteText() {
        val document =
            epub(
                chapter =
                    """
                    <p>正文<a href="#note" epub:type="noteref">[1]</a>。</p>
                    <aside id="note" epub:type="footnote"><p>[1] 出处说明。</p></aside>
                    """
                        .trimIndent()
            )
        assertEquals(
            "正文[1]。\n[1] 出处说明。",
            Importer.fromFile(document, document.name).parts.single().body,
        )
    }

    @Test
    fun unusableTocLinksDoNotDiscardOtherEntries() {
        val document =
            epub(
                chapter = """<p id="first">第一个段落。</p><p id="second">第二个段落。</p>""",
                nav =
                    """
                    <a href="chapter.xhtml#first">甲</a>
                    <a href="mailto:reader@example.invalid">邮件</a>
                    <a href="//example.invalid/toc">远端</a>
                    <a href="bad[.xhtml">无效目录链接</a>
                    <a href="chapter.xhtml#second">乙</a>
                    """
                        .trimIndent(),
            )
        assertEquals(
            listOf(Part("甲", "第一个段落。"), Part("乙", "第二个段落。")),
            Importer.fromFile(document, document.name).parts,
        )
    }

    @Test
    fun brokenNavFallsBackToNcx() {
        val document =
            epub(
                chapter = """<p id="first">第一个段落。</p>""",
                missingNav = true,
                ncx =
                    """
                    <navPoint id="one" playOrder="1">
                        <navLabel><text>旧目录</text></navLabel><content src="chapter.xhtml#first"/>
                    </navPoint>
                    """
                        .trimIndent(),
            )
        assertEquals(
            listOf(Part("旧目录", "第一个段落。")),
            Importer.fromFile(document, document.name).parts,
        )
    }

    @Test
    fun encodedFilePathAndAnchorRemainDistinct() {
        val document =
            epub(
                chapter = """<p id="anchor星">标点与空格。</p>""",
                entryPath = "chapter# 星.xhtml",
                chapterHref = "chapter%23%20%E6%98%9F.xhtml",
                nav = """<a href="chapter%23%20%E6%98%9F.xhtml#anchor%E6%98%9F">星空</a>""",
            )
        assertEquals(listOf(Part("星空", "标点与空格。")), Importer.fromFile(document, document.name).parts)
    }

    private fun epub(
        chapter: String,
        entryPath: String = "chapter.xhtml",
        chapterHref: String = "chapter.xhtml",
        nav: String? = null,
        ncx: String? = null,
        missingNav: Boolean = false,
        image: Boolean = false,
    ): File {
        val file = File(temp.newFolder(), "book.epub")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun put(path: String, content: ByteArray, stored: Boolean = false) {
                val entry = ZipEntry(path)
                if (stored) {
                    entry.method = ZipEntry.STORED
                    entry.size = content.size.toLong()
                    entry.crc = CRC32().apply { update(content) }.value
                }
                zip.putNextEntry(entry)
                zip.write(content)
                zip.closeEntry()
            }

            put("mimetype", "application/epub+zip".toByteArray(), stored = true)
            put(
                "META-INF/container.xml",
                """
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                    <rootfiles><rootfile full-path="O/book.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
                """
                    .trimIndent()
                    .toByteArray(),
            )

            val navItem =
                if (nav != null || missingNav)
                    """<item id="nav" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/>"""
                else ""
            val ncxItem =
                if (ncx != null)
                    """<item id="toc" href="toc.ncx" media-type="application/x-dtbncx+xml"/>"""
                else ""
            val imageItem =
                if (image) """<item id="cover" href="cover.png" media-type="image/png"/>""" else ""
            put(
                "O/book.opf",
                """
                <package version="3.0" unique-identifier="id" xmlns="http://www.idpf.org/2007/opf">
                    <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="id">urn:tingmo:import-edge</dc:identifier>
                        <dc:title>测试小书</dc:title><dc:language>zh</dc:language>
                    </metadata>
                    <manifest>
                        <item id="chapter" href="$chapterHref" media-type="application/xhtml+xml"/>
                        $navItem$ncxItem$imageItem
                    </manifest>
                    <spine><itemref idref="chapter"/></spine>
                </package>
            """
                    .trimIndent()
                    .toByteArray(),
            )

            put("O/$entryPath", xhtml(chapter).toByteArray())
            if (nav != null)
                put("O/nav.xhtml", xhtml("""<nav epub:type="toc">$nav</nav>""").toByteArray())
            if (ncx != null)
                put(
                    "O/toc.ncx",
                    """<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/"><navMap>$ncx</navMap></ncx>"""
                        .toByteArray(),
                )
            if (image)
                put(
                    "O/cover.png",
                    Base64.getDecoder()
                        .decode(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jF9sAAAAASUVORK5CYII="
                        ),
                )
        }
        return file
    }

    private fun xhtml(body: String) =
        """
        <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
            <head><title>测试小书</title></head><body>$body</body>
        </html>
    """
            .trimIndent()
}
