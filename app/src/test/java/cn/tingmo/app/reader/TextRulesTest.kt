package cn.tingmo.app

import android.app.Application
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TextRulesTest {
    private val context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun mapsToSourceAndAppliesStages() {
        val rules =
            listOf(
                TextRule(0, "广告", "", DISPLAY + VOICE),
                TextRule(0, "(今天)下雨", "$1晴", REGEX + DISPLAY),
                TextRule(0, "晴", "雨", VOICE + DISABLED),
            )
        val clean = rules.transform("广告今天下雨。", DISPLAY)
        assertEquals("今天晴。", clean.text)
        assertEquals(2, clean.source.first())
        assertEquals(6, clean.source[3])
        assertEquals(7, clean.source.last())
        assertEquals("广告今天下雨。", rules.clean("广告今天下雨。", ANALYSIS))
        assertEquals("今天下雨。", rules.forSpeech(Cue(1, "广告今天下雨。")).speech)
        assertEquals("手动指定", rules.forSpeech(Cue(1, "广告今天", speech = "手动指定")).speech)
        assertTrue(runCatching { safePattern("(a+)+") }.isFailure)
        assertTrue(runCatching { safePattern(".*") }.isFailure)
        val same = listOf(Cue(1, "好。"), Cue(2, "好。"))
        assertEquals(2, selectedCue("好。\n好。", same, 4, 1)?.id)
        assertNull(selectedCue("好。\n好。", same, 2, 1))
    }

    @Test
    fun recutAndRulesAreScoped() {
        val src = "甲卷\n清晨到了。\n乙卷\n夜幕降临。".toByteArray(charset("GB18030"))
        val tmp = File.createTempFile("raw", ".txt", context.cacheDir)
        try {
            Library(context).use { db ->
                tmp.writeBytes(src)
                val id = db.add(Importer.fromFile(tmp, "分卷.txt", "GB18030"), src)
                val m = db.refine(db.books().single(), tmp, "GB18030", "[甲乙]卷")
                assertEquals(listOf("甲卷", "乙卷"), m.materialize().parts.map { it.name })
                val other = db.add(m)
                assertNotEquals(id, other)
                db.saveRule(TextRule(0, "到", "去", ANALYSIS))
                db.saveRule(TextRule(id, "去", "来", ANALYSIS))
                assertEquals("来", db.filters(id).clean("到", ANALYSIS))
                assertEquals("去", db.filters(other).clean("到", ANALYSIS))
                db.clear(id, true)
                assertEquals(1, db.filters(id).size)
                assertEquals(2, db.chapters(other).size)
            }
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun streamingStoresRawBytesOnceAndRollsBackCancelledWrites() {
        val file = File.createTempFile("raw", ".txt", context.cacheDir)
        try {
            val first = "第三章 雨\n" + "屋檐。".repeat(9000)
            val raw = first + "\n第三章 雨\n风声。\n第一章 天晴\n回家。"
            file.writeText(raw, charset("GB18030"))
            Library(context).use { db ->
                val input = Importer.open(file, file.name)
                var chunks = 0
                assertThrows(java.util.concurrent.CancellationException::class.java) {
                    db.add(input) { ++chunks == 2 }
                }
                assertTrue(db.books().isEmpty())
                val id = db.add(input)
                val chapters = db.chapters(id)
                assertEquals((1..chapters.size).toList(), chapters.map { it.no })
                assertEquals(listOf("第三章 雨", "第一章 天晴"), chapters.takeLast(2).map { it.title })
                db.readPosition(id, chapters.last().id, 1)
                file.writeText(raw)
                assertEquals(id, db.add(Importer.open(file, "另一个版本.txt")))
                val book = db.books().single()
                assertEquals(chapters.last().id, book.reading)
                val again = db.refine(book, file, "自动", "")
                assertEquals(raw, file.readText(charset("GB18030")))
                assertEquals(id, db.add(again))
                assertEquals(chapters, db.chapters(id))
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun localRetakeReplacesOnlyOnSuccess() = runBlocking {
        Library(context).use { db ->
            val id = db.add(Importer.text("重录", "快走。\n好了。"))
            val ch = db.chapters(id).single()
            val actor = Actor(NARRATOR, voice = "test", locked = true)
            val lines = listOf(Cue(1, "快走。"), Cue(2, "好了。"))
            db.append(ch, Page(listOf(actor), lines), 2)
            val calls = mutableListOf<String>()
            var failNow = false
            val fake =
                object : SpeechProvider by MossSpeech {
                    override suspend fun synthesize(
                        api: Cloud,
                        request: SpeechRequest,
                        options: Options,
                        gate: RequestGate?,
                    ): ByteArray {
                        calls += request.body.toString()
                        check(!failNow)
                        return ByteArray(1024) { 1 }
                    }
                }
            val studio = Studio(db, Cloud(), { 1234L }, 0)
            val cfg = Options(provider = fake, merge = false)
            studio.produce(db.chapter(ch.id)!!, cfg) {}
            val before = db.lines(ch.id)
            assertEquals(2, calls.size)
            failNow = true
            assertTrue(runCatching { studio.produce(db.chapter(ch.id)!!, cfg, 2) {} }.isFailure)
            assertEquals(before, db.lines(ch.id))
            failNow = false
            db.saveRule(TextRule(id, "好了", "到了", VOICE))
            studio.produce(db.chapter(ch.id)!!, cfg, 2) {}
            assertEquals(4, calls.size)
            assertTrue(calls.last().contains("到了"))
            val after = db.lines(ch.id)
            assertEquals(before.first(), after.first())
            assertNotEquals(before.last().clip, after.last().clip)
            assertEquals("好了。", after.last().text)
        }
    }
}
