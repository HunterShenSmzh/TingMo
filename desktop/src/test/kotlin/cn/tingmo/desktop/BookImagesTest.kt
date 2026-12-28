package cn.tingmo.desktop

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookImagesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun png() =
        ByteArrayOutputStream().use {
            ImageIO.write(BufferedImage(200, 300, BufferedImage.TYPE_INT_RGB), "png", it)
            it.toByteArray()
        }

    private fun epub(cover: ByteArray, legacy: Boolean = false): File {
        val file = temp.newFile("灯塔.epub")
        ZipOutputStream(file.outputStream()).use { out ->
            fun entry(path: String, bytes: ByteArray) {
                out.putNextEntry(ZipEntry(path))
                out.write(bytes)
                out.closeEntry()
            }
            entry(
                "META-INF/container.xml",
                """<container><rootfiles><rootfile full-path="OPS/book.opf"/></rootfiles></container>"""
                    .toByteArray(),
            )
            val meta = if (legacy) """<meta name="cover" content="jacket"/>""" else ""
            val property = if (legacy) "" else """properties="cover-image""""
            entry(
                "OPS/book.opf",
                """<package><metadata><title>岸上</title>$meta</metadata>
              <manifest><item id="jacket" href="Images/front%20page.png" media-type="image/png" $property/>
              <item id="body" href="c.xhtml" media-type="application/xhtml+xml"/></manifest>
              <spine><itemref idref="body"/></spine></package>"""
                    .toByteArray(),
            )
            entry("OPS/Images/front page.png", cover)
            entry(
                "OPS/c.xhtml",
                """<html><body><h1>港口</h1><p>岸边有一座灯塔。</p><script>bad()</script></body></html>"""
                    .toByteArray(),
            )
        }
        return file
    }

    @Test
    fun epubAndCoverSurviveReopenAndUserOverrides() {
        val root = temp.newFolder()
        val file = epub(png())
        val id =
            Library(root).use { library ->
                val id = library.importBook(file)
                assertEquals("EPUB", library.books().single().format)
                assertEquals("岸上", library.books().single().title)
                val body = library.passage(id, 1).body
                assertTrue(body.contains("岸边有一座灯塔。"))
                assertFalse(body.contains("bad()"))
                val image = requireNotNull(library.image(id, "original"))
                assertEquals(200, ImageIO.read(image.inputStream()).width)
                library.updateImages(id, mapOf("cover" to image, "banner" to image))
                assertEquals(id, library.importBook(file))
                id
            }
        assertTrue(file.delete())
        Library(root).use { library ->
            val book = library.books().single()
            assertTrue(book.original && book.cover && book.banner)
            library.updateImages(id, mapOf("cover" to null, "banner" to null))
            val restored = library.books().single()
            assertFalse(restored.cover || restored.banner)
            assertNotNull(library.image(id, "original"))
        }
    }

    @Test
    fun legacyCoverMetadataWorks() {
        Library(temp.newFolder()).use { library ->
            val id = library.importBook(epub(png(), true))
            assertNotNull(library.image(id, "original"))
        }
    }

    @Test
    fun malformedCoverDoesNotBlockText() {
        Library(temp.newFolder()).use { library ->
            val id = library.importBook(epub("not an image".toByteArray()))
            assertNull(library.image(id, "original"))
            assertTrue(library.passage(id, 1).body.isNotBlank())
        }
    }
}
