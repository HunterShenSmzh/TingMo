package cn.tingmo.app

import android.app.Application
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AnalysisRecoveryTest {
    private val cfg = Options()
    private val text = "「哇！」"
    private val batch = Script.segments(text)

    private fun page(name: String, cast: List<Actor> = emptyList(), rows: String = "[]") =
        Script.decode("""{"last":1,"r":$rows,"m":[[1,"$name",2,1,0]]}""", batch, cast, cfg)

    @Test
    fun recoveredRolePersistsAndHasAReviewableLine() = runBlocking {
        val original = Actor("领队", voice = "voice", locked = true)
        val p = page("守门兽", listOf(original))
        assertEquals(original, p.cast.single { it.name == original.name })
        assertEquals(Actor("守门兽"), p.cast.single { it.name == "守门兽" })
        val cue = p.lines.single()
        assertEquals(text, cue.text)
        assertEquals(2, cue.mood)
        assertEquals("守门兽", cue.hints.checkSpeaker)
        assertEquals(
            "LineHints(pauses=[], readings=[], rate=100)",
            LineHints.read("""{"p":[],"d":[]}""").toString(),
        )
        Library(RuntimeEnvironment.getApplication()).use { db ->
            val book = db.add(Importer.text("隔离校对", text))
            val ch = db.chapters(book).single()
            db.append(ch, p, 1)
            assertEquals("守门兽", db.lines(ch.id).single().hints.checkSpeaker)
            val item = db.proofList(book, ProofFilter.PEOPLE).rows.single()
            assertTrue(item.reason.contains("自动补建"))
            db.acceptProof(item, true)
            assertEquals(0, db.proofList(book).open)
            assertEquals(1, db.proofList(book, ProofFilter.CHECKED).matches)
            db.acceptProof(item, false)
            assertEquals(1, db.proofList(book).open)
        }
    }

    @Test
    fun aliasesReuseKnownPeopleButAmbiguityCannotBorrowAVoice() {
        val a = Actor("甲", aliases = listOf("队长"), locked = true, voice = "a")
        val b = Actor("乙", aliases = listOf("队长"), locked = true, voice = "b")
        val known = page("队长", listOf(a)).lines.single()
        assertEquals("甲", known.role)
        assertTrue(known.hints.checkSpeaker.isEmpty())
        for (name in listOf("队长", "未知", "", "长".repeat(50))) {
            val p = page(name, listOf(a, b))
            val c = p.lines.single()
            assertTrue(c.role.startsWith("未具名·"))
            assertTrue(c.role.length <= 32)
            assertTrue(CueReview.reasons(p.lines).getValue(1).contains("身份"))
            assertEquals("", p.cast.single { it.name == c.role }.voice)
            assertEquals(a, p.cast.single { it.name == "甲" })
            assertEquals(b, p.cast.single { it.name == "乙" })
        }
        val role = page("队长", listOf(a, b), """[["队长","male"]]""").lines.single().role
        assertTrue(role.startsWith("未具名·"))
    }

    @Test
    fun recoveryDoesNotRelaxLineValidationOrCreateActorsFromNarration() {
        val narrative =
            Script.decode(
                """{"last":1,"m":[[1,"龙",0,0,0]]}""",
                listOf(Segment(1, "龙飞走了。", false)),
                emptyList(),
                cfg,
            )
        assertEquals(NARRATOR, narrative.lines.single().role)
        assertFalse(narrative.cast.any { it.name == "龙" })
        val missing = Script.decode("""{"last":1,"m":[[1,"新人物",0,0,0]]}""", batch, emptyList(), cfg)
        assertEquals("新人物", missing.lines.single().role)
        for (m in
            listOf(
                """[2,"甲",0,0,0]""",
                """[1,"甲",0,0,0],[1,"甲",0,0,0]""",
                """[1,"甲",99,0,0]""",
                "",
            )) {
            assertThrows(MarkError::class.java) {
                Script.decode("""{"last":1,"r":[],"m":[$m]}""", batch, emptyList(), cfg)
            }
        }
    }

    @Test
    fun failedAnalysisKeepsPartialWorkAndDoesNotBlockLaterChapters() = runBlocking {
        Library(RuntimeEnvironment.getApplication()).use { db ->
            val id =
                db.add(Manuscript("队列测试", "", "TXT", (1..5).map { Part("第${it}章", "第一行。\n第二行。") }))
            val ids = db.chapters(id).map { it.id }
            val order = ids.take(4).reversed()
            db.enqueue(listOf(ids.last()), 1, start = false)
            db.enqueue(order, 1)
            val seen = mutableListOf<Long>()
            val n = db.processQueue { ch ->
                seen += ch.id
                if (ch.id == order[0]) {
                    db.append(ch, Page(emptyList(), listOf(Cue(1, "第一行。"))), 2)
                    throw MarkError("本章缺少标记")
                }
                if (ch.id == order[2]) throw ChapterInputError("本章无正文")
            }
            assertEquals(2, n)
            assertEquals(order, seen)
            assertNull(db.pending())
            val waiting = listOf(ids.last(), order[0], order[2])
            assertEquals(waiting, db.jobs().ids)
            assertEquals("本章缺少标记", db.chapter(order[0])!!.jobFailure)
            assertEquals("本章无正文", db.chapter(order[2])!!.jobFailure)
            assertEquals(1, db.chapter(order[0])!!.marked)
            val failed =
                db.jobs().ids.mapNotNull(db::chapter).filter { it.jobFailure != null }.map { it.id }
            db.enqueue(failed, 1)
            val again = mutableListOf<Long>()
            assertEquals(0, db.processQueue { again += it.id })
            assertEquals(listOf(order[0], order[2]), again)
            assertEquals(listOf(ids.last()), db.jobs().ids)
            assertTrue(db.chapter(order[0])!!.error.isBlank())
        }
    }

    @Test
    fun globalFailuresCancellationsAndAudioStillStop() = runBlocking {
        Library(RuntimeEnvironment.getApplication()).use { db ->
            val book =
                db.add(Manuscript("全局暂停", "", "TXT", listOf(Part("甲", "前。"), Part("乙", "后。"))))
            val ids = db.chapters(book).map { it.id }
            val errors =
                listOf(
                    IOException("offline"),
                    ServiceError(401, "auth"),
                    ServiceError(402, "balance"),
                    ServiceError(429, "limit"),
                    IllegalStateException("budget"),
                    CancellationException("stop"),
                    MarkError("audio"),
                )
            for (error in errors) {
                db.enqueue(ids, if (error is MarkError) 2 else 1)
                var calls = 0
                val caught = runCatching {
                    db.processQueue {
                        calls++
                        throw error
                    }
                }
                    .exceptionOrNull()
                assertSame(error, caught)
                assertEquals(1, calls)
                db.pauseAll()
                assertNull(db.pending())
                assertNull(db.chapter(ids.first())!!.jobFailure)
            }
        }
    }
}
