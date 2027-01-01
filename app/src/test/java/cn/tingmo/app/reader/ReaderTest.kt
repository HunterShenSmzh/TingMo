package cn.tingmo.app

import android.app.Application
import android.graphics.Typeface
import android.view.View
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    // Reproduce a schema from before v4, not a fresh database with just a changed version number.
    private fun android.database.sqlite.SQLiteDatabase.beforeAutoDesign() {
        execSQL("ALTER TABLE lines DROP COLUMN prior_voice")
        execSQL("ALTER TABLE roles DROP COLUMN breeze")
        execSQL("ALTER TABLE chapters DROP COLUMN breeze")
        execSQL("ALTER TABLE roles DROP COLUMN leadRole")
        execSQL("ALTER TABLE roles DROP COLUMN brief")
        execSQL("ALTER TABLE roles DROP COLUMN designPending")
    }

    private fun android.database.sqlite.SQLiteDatabase.beforeVoiceLab() {
        beforeAutoDesign()
        execSQL("DROP TABLE personal_voices")
        execSQL("DROP INDEX cast_count")
        execSQL("ALTER TABLE roles DROP COLUMN priority")
    }

    @Test
    fun inlineSoundsPreserveSelectionAndUseTheCorrectOccurrenceAcrossChapters() {
        val raw = "“谁呀？”\n“谁呀？”"
        val lines = listOf(Cue(1, "“谁呀？”", "阿青"), Cue(2, "“谁呀？”", "阿言"))
        val page = typeset("门外", raw, Typesetting(), 1f, 1f)
            .withSpeakers(raw, lines, 1)
        val original = page.text.toString()
        val offsets = page.source.copyOf()
        val sounds = mapOf(2 to listOf(SoundLabel(0.0, "轻笑"), SoundLabel(.4, "敲门")))
        page.withSoundLabels(raw, lines, sounds, false)
        assertEquals(original, page.text.toString())
        assertArrayEquals(offsets, page.source)
        val strip = ChapterStrip(listOf(1L to typeset("上", "风。", Typesetting(), 1f, 1f), 2L to page), true)
        val span = strip.merged.text as android.text.Spanned
        val speakers = span.getSpans(0, span.length, SpeakerSpan::class.java)
        assertNull(speakers.single { it.speaker == "阿青" }.sound)
        assertEquals("轻笑", speakers.single { it.speaker == "阿言" }.sound?.name)
        val tag = span.getSpans(0, span.length, SoundSpan::class.java).single()
        val position = span.getSpanStart(tag)
        assertEquals("敲门", tag.badge.name)
        assertEquals(2L, strip.at(position).id)
        assertEquals(raw.lastIndexOf('呀'), strip.at(position).original(position))
    }

    @Test
    fun migrationAndIndependentProgress() {
        val db = Library(app)
        val id = db.add(Importer.text("册", "第一章\n回声和回声。\n第二章\n另一个回声。"))
        val rows = db.chapters(id)
        db.position(id, rows.first().id, 3, 4000)
        db.writableDatabase.apply {
            execSQL("DROP TABLE chapter_notes")
            execSQL("DROP TABLE cue_meta")
            execSQL("DROP TABLE reading")
            execSQL("DROP TABLE bookmarks")
            beforeVoiceLab()
            version = 1
        }
        db.close()
        Library(app).use { upgraded ->
            assertEquals(Library.VERSION, upgraded.writableDatabase.version)
            upgraded.readPosition(id, rows.last().id, 2)
            val b = upgraded.books().single()
            assertEquals(rows.last().id, b.reading)
            assertEquals(2, b.anchor)
            assertEquals(rows.first().id, b.chapter)
            assertEquals(4000L, b.offset)
            val hits = upgraded.search(id, "回声")
            assertEquals(3, hits.size)
            assertEquals(listOf(0, 3, 3), hits.map { it.offset })
            upgraded.bookmark(hits.last().copy(note = "笔记"))
            upgraded.bookmark(hits.last().copy(note = "修改"))
            assertEquals("修改", upgraded.bookmarks(id).single().note)
            upgraded.clear(id)
            assertEquals(1, upgraded.bookmarks(id).size)
            upgraded.clear(id, true)
            assertTrue(upgraded.bookmarks(id).isEmpty())
            assertEquals(
                0,
                upgraded.readableDatabase.rawQuery("SELECT COUNT(*) FROM reading", null).use {
                    it.moveToFirst()
                    it.getInt(0)
                },
            )
        }
    }

    @Test
    fun upgradeFromTwoRetainsExistingAudioAndManualCast() {
        val db = Library(app)
        val book = db.add(Importer.text("旧版", "“再会。”"))
        val chapter = db.chapters(book).single()
        val actor = Actor("老周", voice = "user-choice", locked = true)
        val line = Cue(1, db.body(chapter.id), actor.name)
        db.append(chapter, Page(listOf(actor), listOf(line)), 1)
        db.clip(chapter.id, 1, "original".digest(), 1580L, 200L)
        db.readPosition(book, chapter.id, 2)
        db.bookmark(Passage(chapter.id, chapter.title, 2, "再会", "珍重"))
        db.writableDatabase.apply {
            execSQL("DROP TABLE cue_meta")
            execSQL("DROP TABLE chapter_notes")
            beforeVoiceLab()
            version = 2
        }
        db.close()
        Library(app).use { db3 ->
            assertEquals(Library.VERSION, db3.readableDatabase.version)
            assertTrue(db3.chapter(chapter.id)!!.done)
            assertEquals(
                actor.copy(appearances = 1),
                db3.cast(book).first { it.name == actor.name },
            )
            assertEquals(2, db3.books().first { it.id == book }.anchor)
            assertEquals("珍重", db3.bookmarks(book).single().note)
            val restored = db3.lines(chapter.id).single()
            assertEquals(-1, restored.start)
            assertEquals("original".digest(), restored.clip)
            assertEquals(LineHints(), restored.hints)
        }
    }

    @Test
    fun upgradeFromFourPreservesUnlockedPublicAndLockedPrivate() {
        val actors =
            listOf(
                Actor(NARRATOR, voice = "public"),
                Actor("小江", voice = "mine", priority = 1, locked = true),
            )
        val book =
            Library(app).use { db ->
                val id = db.add(Importer.text("渡口", "出发。"))
                db.actors(id, actors)
                db.writableDatabase.apply {
                    beforeAutoDesign()
                    version = 4
                }
                id
            }
        Library(app).use { db ->
            assertEquals(Library.VERSION, db.readableDatabase.version)
            assertEquals(actors, db.cast(book))
        }
    }

    @Test
    fun purificationPreservesOffsets() {
        val source = "请收藏本站\n小张走了。\n书签在这里。"
        val view = typeset("书名", source, Typesetting(rules = "请收藏本站=\n小张=小张同学"), 1f, 1f, "书签")
        assertEquals("书名\n小张同学走了。\n书签在这里。", view.text.toString())
        val pos = source.indexOf("书签")
        assertEquals(pos, view.original(view.displayed(pos)))
        assertEquals(source.length, view.original(view.text.length))
        assertTrue(view.source.asList().zipWithNext().all { (a, b) -> a <= b })
        assertThrows(IllegalArgumentException::class.java) { replacementRules("=empty") }
    }

    @Test
    fun conversionsAndSmartParagraphs() {
        val source = "繁體中文" + "晚霞漸淡。".repeat(80)
        val doc = typeset("標題", source, Typesetting(title = 2, transform = 1, split = true), 1f, 1f)
        assertTrue(doc.text.startsWith("繁体中文"))
        assertTrue(doc.text.contains('\n'))
        assertEquals(source.length, doc.text.count { it != '\n' })
        for (i in source.indices) assertEquals(i, doc.original(doc.displayed(i)))
    }

    @Test
    fun fiveModes() {
        val raw = (1..80).joinToString("\n") { "第 $it 段。落日沉入河中，来往的船还没有靠岸。" }
        val config = ReadingSettings(app)
        var pt = ReadingPoint()
        val view = PageSurface(app)
        view.point = { pt = it }
        val style = config.appearance(1)
        val text = typeset("第一章", raw, style.type, 1f, 1f)
        for (mode in Turn.entries) {
            view.bind(text, style.copy(turn = mode), Typeface.DEFAULT, 0)
            view.measure(
                View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(920, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 540, 920)
            assertTrue(pt.count > 1)
            val n = pt.count
            view.page(1)
            assertTrue(pt.offset > 0)
            view.locate(raw.length / 2)
            if (mode != Turn.Scroll) assertEquals(raw.length / 2, view.readingAnchor)
            view.locate(Int.MAX_VALUE)
            assertEquals(n - 1, pt.index)
            view.locate(0)
            assertEquals(0, pt.index)
        }
    }

    @Test
    fun themeAndSettingsRestore() {
        val a = ReadingSettings(app)
        a.put("size", 29)
        a.put("turn", Turn.Scroll.ordinal)
        a.put("rules.5", "广告=")
        a.theme(3)
        a.toggleNight()
        val b = ReadingSettings(app)
        assertEquals(5, b.theme)
        b.toggleNight()
        assertEquals(3, b.theme)
        assertEquals(29, b.appearance(1).type.size)
        assertEquals(Turn.Scroll, b.turn)
        b.put("shared", false)
        b.put(b.key("size"), 36)
        assertEquals(36, b.appearance(1).type.size)
        b.theme(1)
        assertEquals(21, b.appearance(1).type.size)
        b.clear()
        assertEquals("广告=", b.appearance(5).type.rules)
        assertEquals("", b.appearance(1).type.rules)
    }

    @Test
    fun chapterBoundaryAndExport() {
        val chapters =
            listOf(
                Chapter(4, 1, 1, "春", 200, 0, 0, 0, 0, 0, ""),
                Chapter(5, 1, 2, "夏", 300, 0, 0, 0, 0, 0, ""),
            )
        assertEquals(4L to 0, positionAt(chapters, 0.0))
        assertEquals(5L to 0, positionAt(chapters, .4))
        assertEquals(5L to 300, positionAt(chapters, 1.0))
        val notes = exportNotes("四季", listOf(Passage(4, "春", 20, "溪水", "注解")))
        assertTrue(notes.contains("第 21 字") && notes.contains("溪水") && notes.contains("注解"))
        val prefs = ReadingSettings(app)
        prefs.put("key100", 1)
        prefs.put("key101", 0)
        assertEquals(listOf(100, 101), prefs.boundKeys())
        assertEquals(ReadAction.Previous, prefs.hardware(101))
        assertNull(prefs.hardware(24))
        prefs.put("volume", true)
        assertEquals(ReadAction.Next, prefs.hardware(25))
    }

    @Test
    fun speakerBadgesKeepSourceOffsets() {
        val raw = "林夏说：“回家吧。”\n“好。”"
        val lines =
            Script.segments(raw).map {
                Cue(
                    it.id,
                    it.text,
                    if (it.quoted) (if (it.id == 2) "林夏" else "父亲") else NARRATOR,
                    start = it.start,
                )
            }
        for (mode in 0..2) {
            val doc = typeset("雨", raw, Typesetting(), 1f, 1f, "回家").withSpeakers(raw, lines, mode)
            val spans =
                (doc.text as android.text.Spanned).getSpans(
                    0,
                    doc.text.length,
                    SpeakerSpan::class.java,
                )
            assertEquals(listOf(0, 2, 3)[mode], spans.size)
            assertEquals(spans.size, spans.map { it.shade }.distinct().size)
            assertEquals("雨\n" + raw, doc.text.toString())
            for (i in raw.indices) assertEquals(i, doc.original(doc.displayed(i)))
        }
    }

    @Test
    fun speakerBadgesShareParagraphIndentWithoutAffectingInlineDialogue() {
        val raw = "「回来吧。」\n她说：「灯亮了。」\n「好。」"
        val lines =
            Script.segments(raw).map {
                Cue(
                    it.id,
                    it.text,
                    when {
                        !it.quoted -> NARRATOR
                        "回来" in it.text -> "林小夏"
                        else -> "程远"
                    },
                    start = it.start,
                )
            }
        val paint = android.text.TextPaint().apply { textSize = 30f }
        for (indent in listOf(0, 2, 4)) {
            val doc =
                typeset("灯", raw, Typesetting(indent = indent, size = 30), 1f, 1f)
                    .withSpeakers(raw, lines, 1)
            val text = doc.text as android.text.Spanned
            val margins =
                text.getSpans(0, text.length, android.text.style.LeadingMarginSpan::class.java)
            assertEquals(if (indent == 0) 0 else 1, margins.size)
            if (indent > 0) assertEquals(text.indexOf("她说"), text.getSpanStart(margins.single()))
            val tags = text.getSpans(0, text.length, SpeakerSpan::class.java)
            assertEquals(3, tags.size)
            for (tag in tags) {
                val pos = text.getSpanStart(tag)
                val added =
                    tag.getSize(paint, text, pos, pos + 1, null) -
                        paint.measureText(text, pos, pos + 1)
                if (text[pos - 1] == '\n' && indent > 0) assertEquals(indent * 30f, added, 1.01f)
                else assertTrue(added in 1f..85f)
            }
        }
    }

    @Test
    fun exactPageHeights() {
        assertArrayEquals(
            intArrayOf(0, 2, 4, 5),
            pageBreaks(intArrayOf(0, 32, 64, 96, 128, 160), 64),
        )
        assertArrayEquals(intArrayOf(0, 1, 2), pageBreaks(intArrayOf(0, 120, 175), 100))
    }
}
