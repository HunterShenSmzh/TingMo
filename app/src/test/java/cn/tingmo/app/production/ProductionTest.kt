package cn.tingmo.app

import android.app.Application
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProductionTest {
    private fun shelf() = Library(RuntimeEnvironment.getApplication())

    @Test
    fun budgetIsAtomicAndSettles() {
        val limit = Allowance(1.0)
        val count = AtomicInteger()
        val jobs =
            List(4) {
                Thread {
                    repeat(15) {
                        if (runCatching { limit.reserve(.04) }.isSuccess) count.incrementAndGet()
                    }
                }
            }
        jobs.forEach { it.start() }
        jobs.forEach { it.join() }
        assertEquals(25, count.get())
        limit.settle(.04, .01)
        assertEquals(.97, limit.total, .0001)
        val hold =
            DeepSeekBilling.reservation(
                FLASH,
                PriceBook.defaults,
                JSONObject().put("max_tokens", 6144),
            )
        assertTrue(runCatching { limit.reserve(hold) }.isFailure)
    }

    @Test
    fun waitListSurvivesPauseAndRespectsExplicitOrder() {
        shelf().use { db ->
            val book =
                db.add(Manuscript("顺序", "", "TXT", (1..5).map { Part("第${it}章", "正文第${it}句。") }))
            val all = db.chapters(book)
            val plan = Production(2, .8).expand(all.take(1), all)
            assertEquals(3, plan.size)
            assertEquals(1, Production().expand(all.take(1), all).size)
            val ids = plan.map { it.id }
            db.enqueue(ids, 2)
            db.finish(ids.first())
            db.pauseAll()
            assertNull(db.pending())
            assertEquals(ids.drop(1), db.jobs().ids)
            db.reorderJobs(ids.drop(1).reversed())
            db.enqueue(db.jobs().ids, 2)
            assertEquals(ids.last(), db.pending()?.id)
            db.finish(ids.last())
            assertEquals(ids[1], db.pending()?.id)
            db.pauseAll()
            db.reorderJobs(emptyList())
            assertTrue(db.jobs().ids.isEmpty())
            for (c in plan) {
                db.append(c, Page(emptyList(), listOf(Cue(1, db.body(c.id)))), 1)
                db.clip(c.id, 1, "0".repeat(64), 500, 30)
            }
            db.playlist(book, ids.reversed())
            assertEquals(ids[1], db.nextPlayable(plan[2])?.id)
            assertNull(db.nextPlayable(plan[0]))
            db.playlist(book, emptyList())
            assertEquals(ids[1], db.nextPlayable(plan[0])?.id)
        }
    }

    @Test
    fun soloMakesNoModelCallAndStopsBeforeOverspend() = runBlocking {
        shelf().use { db ->
            val book = db.add(Importer.text("朗读", "一片寂静。\n山谷里起了风。"))
            val ch = db.chapters(book).single()
            val requests = mutableListOf<JSONObject>()
            val fake =
                object : SpeechProvider by MossSpeech {
                    override suspend fun synthesize(
                        api: Cloud,
                        request: SpeechRequest,
                        options: Options,
                        gate: RequestGate?,
                    ): ByteArray {
                        requests += request.body
                        return ByteArray(1024)
                    }
                }
            val cfg =
                Options(
                    merge = false,
                    provider = fake,
                    singleVoice = "solo1",
                    allowance = Allowance(.00001),
                )
            val studio = Studio(db, Cloud(), { 1000L }, 0)
            assertTrue(
                runCatching { studio.produce(ch, cfg) {} }
                    .exceptionOrNull()
                    ?.message
                    ?.contains("预算") == true
            )
            assertTrue(requests.isEmpty())
            assertTrue(db.lines(ch.id).size >= 2)
            studio.produce(db.chapter(ch.id)!!, cfg.copy(allowance = Allowance(.3))) {}
            assertEquals(db.lines(ch.id).size, requests.size)
            assertTrue(requests.all { it.toString().contains("solo1") })
            assertTrue(db.cast(book).single().voice.isEmpty())
            db.reset(ch.id)
            assertNull(db.soloInfo(ch.id))
        }
    }
}
