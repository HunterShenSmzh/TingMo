package cn.tingmo.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Typeface
import android.text.Spanned
import android.view.View
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArtTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun platesStayVisibleAfterCacheEvictionAndReleaseWhenTurning() {
        val pixel = Bitmap.createBitmap(960, 960, Bitmap.Config.ARGB_8888)
        val ids =
            (1..7).map { n ->
                pixel.eraseColor(android.graphics.Color.rgb(20 * n, 30, 40))
                val bytes = java.io.ByteArrayOutputStream()
                pixel.compress(Bitmap.CompressFormat.PNG, 100, bytes)
                checkNotNull(storeBookImage(app, bytes.toByteArray().inputStream()))
            }
        val marks = ids.map { ArtMark(0, 0, "image", it, plate = true) }
        val style = ReadingSettings(app).appearance(1L).copy(turn = Turn.Instant)
        val sheet = typeset("图册", "开始。", style.type, 1f, 1f).withArt(app, marks)
        val text = sheet.text as Spanned
        val spans =
            text.getSpans(0, text.length, ArtSpan::class.java).sortedBy { text.getSpanStart(it) }
        val surface = PageSurface(app)
        fun layout(spread: Boolean) {
            surface.bind(sheet, style, Typeface.DEFAULT, 0, spread)
            surface.measure(
                View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(920, View.MeasureSpec.EXACTLY),
            )
            surface.layout(0, 0, 540, 920)
        }
        val first = checkNotNull(ArtBitmaps.decode(app, ids.first(), 1200))
        layout(false)
        assertSame(first, spans.first().bitmap)
        ids.drop(1).forEach { checkNotNull(ArtBitmaps.decode(app, it, 1200)) }
        assertNull(ArtBitmaps.find(ids.first(), 1200))
        val canvas = android.graphics.Canvas(Bitmap.createBitmap(540, 920, Bitmap.Config.ARGB_8888))
        repeat(4) {
            surface.draw(canvas)
            assertSame(first, spans.first().bitmap)
            assertTrue(spans.drop(1).all { it.bitmap == null })
        }
        val second = checkNotNull(ArtBitmaps.decode(app, ids[1], 1200))
        surface.page(1)
        assertNull(spans.first().bitmap)
        assertSame(second, spans[1].bitmap)
        checkNotNull(ArtBitmaps.decode(app, ids.first(), 1200))
        layout(true)
        assertEquals(ids.take(2), spans.filter { it.bitmap != null }.map { it.entry.target })
    }

    @Test
    fun chapterRuleReplacesAutodetection() {
        val txt = "场 A\n第一章\n第一章的内容\n场 B\n正文场 C"
        val rule = Regex("场 [A-Z]")
        val file = File(app.cacheDir, "chapters.txt").apply { writeText(txt) }
        val expected = listOf(Part("场 A", "第一章\n第一章的内容"), Part("场 B", "正文场 C"))
        assertEquals(expected, Importer.text("场记", txt, custom = rule).parts)
        assertEquals(expected, Importer.fromFile(file, file.name, custom = rule).parts)
    }

    private fun book(first: String, second: String, partialNav: Boolean = false): File {
        val file = File(app.cacheDir, "art.epub")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun put(path: String, text: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            put(
                "META-INF/container.xml",
                """<container><rootfile full-path="OPS/book.opf"/></container>""",
            )
            put(
                "OPS/book.opf",
                """<package><metadata><title>图册</title></metadata><manifest>
                <item id="pic" href="pic%20a.png" media-type="image/png" properties="cover-image"/>
                <item id="plate" href="plate.html" media-type="text/html"/>
                <item id="a" href="a.html" media-type="text/html"/>
                <item id="b" href="b.html" media-type="text/html"/>
                ${if(partialNav) """<item id="nav" href="toc.html" properties="nav" media-type="text/html"/>""" else ""}
                </manifest><spine><itemref idref="plate"/><itemref idref="a"/><itemref idref="b"/></spine></package>""",
            )
            if (partialNav)
                put("OPS/toc.html", """<nav epub:type="toc"><a href="a.html">正篇</a></nav>""")
            put("OPS/plate.html", """<body><svg><image xlink:href="pic%20a.png"/></svg></body>""")
            put("OPS/a.html", "<body>$first</body>")
            put("OPS/b.html", "<body>$second</body>")
            put("OPS/notes.html", """<body><aside id="x">补充说明。</aside></body>""")
            zip.putNextEntry(ZipEntry("OPS/pic a.png"))
            Bitmap.createBitmap(40, 50, Bitmap.Config.ARGB_8888)
                .compress(Bitmap.CompressFormat.PNG, 100, zip)
            zip.closeEntry()
        }
        return file
    }

    @Test
    fun incompleteTocSeparatesAfterwordButKeepsOrdinaryContinuations() {
        val first = """<p>正文<a href="b.html#next">后面</a></p>"""
        val file = book(first, """<h2>后记 · 致读者</h2><p id="next">补充。</p>""", true)
        val m = Importer.fromFile(file, file.name)
        assertEquals(listOf("正篇", "后记 · 致读者"), m.parts.map { it.name })
        assertFalse("补充" in m.parts.first().body)
        val dest = m.art!!.chapters.getValue(1).single { it.kind == "jump" }.target
        assertEquals("2:${m.parts.last().body.indexOf("补充")}", dest)
        val plain = book(first, """<p id="next">继续正文。</p>""", true)
        assertTrue("继续正文" in Importer.fromFile(plain, plain.name).parts.single().body)
    }

    @Test
    fun noteBodyNeedsAVisibleReferenceAndAnExactMatch() {
        val raw = "参考①。说明。保留。"
        val silent = ArtMark(4, 3, "silent")
        val note = ArtMark(2, 1, "note", "说明。")
        assertEquals(raw, listOf(silent).readingBody(raw))
        assertEquals(raw, listOf(silent, note.copy(target = "不同。")).readingBody(raw))
        assertEquals("参考①。\n\n\n保留。", listOf(silent, note).readingBody(raw))
    }

    @Test
    fun tappingThePaintedNoteDoesNotTurnThePage() {
        val raw = "题注①，后文。"
        val style = ReadingSettings(app).appearance(1L).copy(turn = Turn.Instant)
        val note = ArtMark(2, 1, "note", "解释。")
        val sheet = typeset("正文", raw, style.type, 1f, 1f).withArt(app, listOf(note))
        val text = sheet.text as Spanned
        val tap = text.getSpans(0, text.length, ArtTap::class.java).single()
        val surface = PageSurface(app)
        var opened: ArtMark? = null
        surface.article = { opened = it }
        surface.tapped = { fail("标号触发了翻页") }
        surface.bind(sheet, style, Typeface.DEFAULT, 0)
        surface.measure(
            View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(920, View.MeasureSpec.EXACTLY),
        )
        surface.layout(0, 0, 540, 920)
        val bitmap = Bitmap.createBitmap(540, 920, Bitmap.Config.ARGB_8888)
        surface.draw(android.graphics.Canvas(bitmap))
        val rect = checkNotNull(tap.bounds)
        for (action in
            listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
            val event =
                android.view.MotionEvent.obtain(
                    0,
                    action.toLong() * 60,
                    action,
                    rect.centerX(),
                    rect.centerY(),
                    0,
                )
            try {
                surface.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
        assertEquals(note, opened)
    }

    @Test
    fun illustrationsAndNotesSurviveImportWithoutChangingSpeechOffsets() {
        val file =
            book(
                """
            <p>图前<img src="pic%20a.png" alt="说明"/>图后<a epub:type="noteref" href="#n">[1]</a>。</p>
            <img src="https://example.invalid/remote.jpg"/>
            <a href="b.html#dest">下一段</a><a href="https://example.invalid/">链接</a><a href="javascript:alert(0)">保留标签</a>
            <aside id="n" epub:type="footnote">出处说明。</aside>
        """,
                """<p id="dest">终点<a role="doc-noteref" href="notes.html#x">①</a>。</p>""",
            )
        val m = Importer.fromFile(file, file.name)
        assertEquals(2, m.parts.size)
        assertEquals("OPS/pic a.png", m.art!!.cover)
        Library(app).use { db ->
            val id = db.add(m)
            assertEquals(id, db.add(m))
            val (ch, next) = db.chapters(id)
            val digest = db.coverImage(id)!!
            assertTrue(digest.matches(Regex("[a-f0-9]{64}")))
            assertEquals(40 to 50, imageSize(artFile(app, digest)!!))
            val marks = db.chapterArt(ch.id)
            val images = marks.filter { it.kind == "image" }
            assertEquals(listOf(true, false), images.map { it.plate })
            assertTrue(images.all { it.target == digest })
            assertEquals("2:0", marks.single { it.kind == "jump" }.target)
            assertEquals("https://example.invalid/", marks.single { it.kind == "web" }.target)
            assertEquals("出处说明。", marks.single { it.kind == "note" }.target)
            assertEquals("补充说明。", db.chapterArt(next.id).single { it.kind == "note" }.target)
            val raw = db.body(ch.id)
            val spoken = db.withoutNotes(ch.id, raw)
            val reading = marks.readingBody(raw)
            assertEquals(raw.length, reading.length)
            assertTrue("[1]" in reading)
            assertFalse("出处说明" in reading)
            assertFalse(spoken.contains("[1]"))
            assertFalse(spoken.contains("说明"))
            assertTrue(spoken.startsWith("图前图后   。"))
            assertTrue(spoken.contains("保留标签"))
            assertEquals(raw.length, spoken.length)
            assertEquals(raw.indexOf("下一段"), spoken.indexOf("下一段"))
            val style = ReadingSettings(app).appearance(id)
            val sheet = typeset(ch.title, raw, style.type, 1f, 1f).withArt(app, marks)
            assertEquals(raw.length, sheet.original(sheet.text.length))
            assertEquals(raw.indexOf("图后"), sheet.original(sheet.text.indexOf("图后")))
            assertTrue(sheet.source.asList().zipWithNext().all { (a, b) -> a <= b })
            val spans = sheet.text as Spanned
            assertEquals(2, spans.getSpans(0, spans.length, ArtSpan::class.java).size)
            val click =
                spans.getSpans(0, spans.length, ArtTap::class.java).single {
                    it.entry.kind == "note"
                }
            assertEquals(
                "[1]",
                spans.subSequence(spans.getSpanStart(click), spans.getSpanEnd(click)).toString(),
            )
            var pt = ReadingPoint()
            val surface = PageSurface(app)
            surface.point = { pt = it }
            surface.bind(sheet, style.copy(turn = Turn.Instant), Typeface.DEFAULT, 0)
            surface.measure(
                View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(920, View.MeasureSpec.EXACTLY),
            )
            surface.layout(0, 0, 540, 920)
            assertTrue(pt.count >= 2)
            db.clear(id, true)
            assertNull(db.coverImage(id))
            assertTrue(db.chapterArt(ch.id).isEmpty())
        }
    }

    @Test
    fun longChapterWithPlateAndAnchorMapsToRightFragment() {
        val file =
            book(
                "山".repeat(7000) + """<p>甲<img src="pic%20a.png"/>乙</p>""" + "河".repeat(1900),
                "<p>结束</p>",
            )
        val m = Importer.fromFile(file, file.name)
        assertEquals(3, m.parts.size)
        val mark = m.art!!.chapters.getValue(2).single { it.kind == "image" }
        assertEquals("乙", m.parts[1].body.substring(mark.anchor, mark.anchor + 1))
        assertArrayEquals(
            intArrayOf(0, 1, 2, 4),
            pageBreaks(intArrayOf(0, 15, 50, 60, 70), 100, setOf(1)),
        )
    }

    @Test
    fun untrustedLinksRemainInert() {
        val body = "链接 https://example.invalid/read?x=1&y=2。"
        val page = typeset("标题", body, Typesetting(), 1f, 1f).withArt(app, emptyList())
        val rendered = page.text as Spanned
        val target = rendered.getSpans(0, rendered.length, ArtTap::class.java).single().entry
        assertEquals("https://example.invalid/read?x=1&y=2", target.target)
        assertEquals(body.indexOf("https"), target.anchor)
        assertTrue(httpLink("https://example.invalid/#title"))
        for (url in
            listOf(
                "file:///etc",
                "intent://example",
                "javascript:alert(1)",
                "https://user@example.invalid/",
                "http://",
                "https://example.invalid/\nother",
                "https://example.invalid\\@elsewhere.invalid",
            )) assertFalse(httpLink(url))
        assertNull(artFile(app, "../bad"))
    }
}
