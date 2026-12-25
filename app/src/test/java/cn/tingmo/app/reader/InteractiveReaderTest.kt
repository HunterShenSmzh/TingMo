package cn.tingmo.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.widget.ScrollView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InteractiveReaderTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private val style
        get() = ReadingSettings(app).appearance(1)

    private fun section(id: Int) =
        typeset(
            "第 $id 章",
            (1..90).joinToString("\n") { "第 $it 段。落日沉入河中，来往的船还没有靠岸。" },
            style.type,
            1f,
            1f,
        )

    private fun PageSurface.frame(w: Int = 800, h: Int = 500) {
        measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        layout(0, 0, w, h)
    }

    @Test
    fun mappedSpeechSkipsTitlesAndTargetsTheCorrectRepeatedSentence() {
        val words = "「等一下。」"
        val body = "$words\n她摆了摆手。\n$words"
        val rule = TextRule(1, "她", "站在桥上的她", DISPLAY)
        val page = typesetFiltered("标题", body, style.type, 1f, 1f, "", listOf(rule))
        val cues = listOf(Cue(1, words), Cue(2, words))
        val starts = cuePositions(body, cues)
        val a = cues.first().spokenSpan(1, body, cues, starts)!!
        val b = cues.last().spokenSpan(1, body, cues, starts)!!
        assertEquals(page.contentStart, a.displayed(page, null, 1)!!.first)
        assertEquals(page.text.toString().lastIndexOf(words), b.displayed(page, null, 1)!!.first)
        assertNull(a.displayed(page, null, 2))
        val strip = ChapterStrip(listOf(1L to page, 2L to page), true)
        assertEquals(
            strip[2L]!!.start + page.contentStart,
            a.copy(chapter = 2).displayed(strip.merged, strip, 1)!!.first,
        )
        assertNull(a.copy(chapter = 3).displayed(strip.merged, strip, 1))
        val deleted =
            typesetFiltered(
                "题",
                body,
                style.type,
                1f,
                1f,
                "",
                listOf(rule.copy(pattern = words, replacement = "")),
            )
        assertNull(a.displayed(deleted, null, 1))
    }

    @Test
    fun speechRulePaintsWithoutRelayoutAndClearsOnBothLeaves() {
        val look =
            style.copy(
                turn = Turn.Instant,
                type = style.type.copy(select = false, bottomAlign = true),
            )
        val page = section(1)
        val surface = PageSurface(app)
        surface.bind(page, look, Typeface.DEFAULT, 0, true, chapter = 1)
        surface.frame(1000)
        val right = (surface.getChildAt(1) as PageSurface).readingAnchor
        val leftText =
            (surface.getChildAt(0) as ScrollView).getChildAt(0) as android.widget.TextView
        val layout = leftText.layout
        val tint = 0xffff00ff.toInt()
        fun rulePixels(clip: SpokenSpan?, side: Int): Int {
            surface.underline(clip, tint)
            val pixels = Bitmap.createBitmap(1000, 500, Bitmap.Config.ARGB_8888)
            surface.draw(Canvas(pixels))
            val data = IntArray(500 * 500)
            pixels.getPixels(data, 0, 500, side * 500, 0, 500, 500)
            pixels.recycle()
            return data.count { it and 0xffffff == 0xff00ff }
        }
        val sentence = SpokenSpan(1, 0, 9)
        assertTrue(rulePixels(sentence, 0) > 0)
        assertEquals(0, rulePixels(sentence, 1))
        val other = SpokenSpan(1, right, right + 24)
        assertTrue(rulePixels(other, 1) > 0)
        assertEquals(0, rulePixels(other, 0))
        assertEquals(0, rulePixels(null, 1))
        assertSame(layout, leftText.layout)
        val last = page.source.last()
        surface.reveal(SpokenSpan(1, last - 20, last))
        assertEquals(last - 20, surface.readingAnchor)
    }

    @Test
    fun followingMovesInsideOneOversizedCueInScrollAndPageModes() {
        val body = "桥边传来一阵脚步声，河水轻轻拍打着岸边。".repeat(60)
        val page = typeset("标题", body, style.type, 1f, 1f)
        val speech = SpokenSpan(1, 0, body.length)
        for (mode in listOf(Turn.Scroll, Turn.Instant)) {
            val view = PageSurface(app)
            view.bind(page, style.copy(turn = mode), Typeface.DEFAULT, 0, chapter = 1)
            view.frame(460, 300)
            view.reveal(speech, 0)
            val start = view.readingAnchor
            view.reveal(speech, body.length / 2)
            val mid = view.readingAnchor
            assertTrue("$mode $start -> $mid", mid > start)
            view.reveal(speech, body.length - 1)
            assertTrue(view.readingAnchor > mid)
            view.reveal(speech, 0)
            assertEquals(start, view.readingAnchor)
        }
    }

    @Test
    fun spreadPairsTheNextTwoLeavesAndKeepsTheRequestedOffset() {
        val page = section(1)
        val surface = PageSurface(app)
        var point = ReadingPoint()
        surface.point = { point = it }
        val look = style.copy(turn = Turn.Instant)
        val gap = (app.resources.displayMetrics.density * 24 + .5f).toInt()
        surface.bind(page, look, Typeface.DEFAULT, 0)
        surface.frame((1000 - gap) / 2)
        val total = point.count
        surface.page(2)
        val third = point.offset
        surface.bind(page, look, Typeface.DEFAULT, 0, spread = true)
        surface.frame(1000)
        assertEquals(2, surface.childCount)
        assertEquals((total + 1) / 2, point.count)
        surface.turn(1)
        assertEquals(third, point.offset)
        assertTrue((surface.getChildAt(1) as PageSurface).readingAnchor > third)
        surface.locate(page.source.last() / 2)
        assertEquals(page.source.last() / 2, surface.readingAnchor)
        surface.bind(page, look, Typeface.DEFAULT, surface.readingAnchor, spread = false)
        surface.frame(1000)
        assertEquals(1, surface.childCount)
        assertEquals(page.source.last() / 2, surface.readingAnchor)
    }

    @Test
    fun scrollAcrossBoundaryThenRecentreWithoutLosingLine() {
        val pages = (1..5).map { it.toLong() to section(it) }
        val first = ChapterStrip(pages.take(4), false)
        val next = ChapterStrip(pages.drop(1), true)
        assertTrue(first.merged.source.asList().zipWithNext().all { (a, b) -> a <= b })
        assertEquals(3L, first.at(first[3L]!!.displayed(60)).id)
        assertEquals(60, first[3L]!!.original(first[3L]!!.displayed(60)))
        val surface = PageSurface(app)
        val look = style.copy(turn = Turn.Scroll)
        surface.bind(first.merged, look, Typeface.DEFAULT, 0, pages = first, chapter = 2L)
        surface.frame()
        assertEquals(2L, surface.activeChapter)
        val scroll = surface.getChildAt(0) as ScrollView
        var steps = 0
        while (surface.activeChapter == 2L && steps++ < 500) surface.drift(120)
        assertEquals(3L, surface.activeChapter)
        surface.drift(120)
        val before = surface.readingAnchor
        val y = scroll.scrollY
        surface.bind(next.merged, look, Typeface.DEFAULT, before, pages = next, chapter = 3L)
        surface.frame()
        assertTrue(scroll.scrollY < y)
        assertEquals(before, surface.readingAnchor)
        assertEquals(3L, surface.activeChapter)
        surface.locate(0, 2L)
        assertEquals(2L, surface.activeChapter)
        assertEquals(0, surface.readingAnchor)
    }

    @Test
    fun curlFollowsPointerButReportsOnlyCommittedTurns() {
        val surface = PageSurface(app)
        var point = ReadingPoint()
        surface.point = { point = it }
        surface.bind(section(1), style.copy(turn = Turn.Curl), Typeface.DEFAULT, 0)
        surface.frame()
        fun touch(action: Int, x: Float, t: Long) {
            val event = MotionEvent.obtain(0L, t, action, x, 380f, 0)
            surface.dispatchTouchEvent(event)
            event.recycle()
        }
        touch(MotionEvent.ACTION_DOWN, 720f, 10)
        touch(MotionEvent.ACTION_MOVE, 260f, 100)
        surface.draw(Canvas(Bitmap.createBitmap(800, 500, Bitmap.Config.ARGB_8888)))
        assertEquals(0, point.index)
        assertEquals(0, surface.readingAnchor)
        touch(MotionEvent.ACTION_CANCEL, 260f, 120)
        assertEquals(0, point.index)
        touch(MotionEvent.ACTION_DOWN, 720f, 210)
        touch(MotionEvent.ACTION_MOVE, 200f, 310)
        touch(MotionEvent.ACTION_UP, 120f, 350)
        assertEquals(1, point.index)
        assertTrue(surface.readingAnchor > 0)
    }
}
