package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RevoiceTest {
    private val server = MockWebServer()
    private lateinit var db: Library
    private lateinit var studio: Studio
    private val actor = Actor("林夏", voice = "old", locked = true)
    private val cfg = Options(moss = "test", merge = false)

    @Before
    fun setup() {
        db = Library(RuntimeEnvironment.getApplication())
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val base = server.url("/").toString().trimEnd('/')
        studio = Studio(db, Cloud(ds = base, moss = base), { 2100L }, 0)
    }

    @After
    fun close() {
        db.close()
        server.shutdown()
    }

    private fun cached(ch: Chapter, id: Int, key: String): String {
        val hash = key.digest()
        val file = db.file(hash)
        file.parentFile!!.mkdirs()
        file.writeBytes(ByteArray(126) { 1 })
        db.clip(ch.id, id, hash, 900, file.length())
        return hash
    }

    private fun mp3() = server.enqueue(MockResponse().setBody("ID3" + "z".repeat(128)))

    private fun counts(book: Long) = db.revoiceCounts(book, false, db.cast(book))

    private fun prepare(): Long {
        val parts = listOf("灯塔", "渡口", "单音色", "未合成").map { Part(it, "谁在那？小船慢慢靠岸。") }
        val book = db.add(Manuscript("归途", "", "TXT", parts))
        db.actors(book, listOf(actor))
        db.chapters(book).forEach { ch ->
            if (ch.no == 3) db.ensureVoice(ch, cfg.copy(singleVoice = "fixed"), false)
            val cues =
                listOf(
                    Cue(1, "谁在那？", actor.name, start = 0),
                    Cue(2, "小船慢慢靠岸。", start = 4),
                    Cue(3, "没配过", actor.name),
                )
            db.append(ch, Page(emptyList(), cues), 3)
            db.edit(ch.id, cues.first().copy(speech = "改过的第${ch.no}句。"))
            if (ch.no < 4) cached(ch, 1, "saved-${ch.no}")
            cached(ch, 2, "shared")
        }
        return book
    }

    @Test
    fun onlyOldRoleClipsChangeAcrossChaptersAndRetryStartsAtFailure() = runBlocking {
        val book = prepare()
        val ch = db.chapters(book)
        val other = db.add(Importer.text("另一本", "测试文本"))
        db.append(
            db.chapters(other).single(),
            Page(listOf(actor), listOf(Cue(1, "测试文本", actor.name))),
            1,
        )
        cached(db.chapters(other).single(), 1, "saved-1")
        val initial = ch.map { db.lines(it.id) }
        db.enqueue(listOf(ch.last().id), 2)
        db.pauseAll()
        val jobs = db.jobs()
        db.changeActor(book, actor.copy(voice = "second"))
        db.changeActor(book, actor.copy(voice = "third"))
        db.prune()
        assertEquals(initial, ch.map { db.lines(it.id) })
        assertEquals(mapOf("林夏" to 2), counts(book))
        assertTrue(counts(other).isEmpty())
        assertTrue(db.file("saved-2".digest()).exists())
        val plan = db.revoicePlan(book, actor.name, cfg)
        assertEquals(ch.take(2).map { it.id }, plan.chapters)
        assertEquals(2, plan.count)
        assertTrue(plan.estimate > 0)
        assertEquals(0, server.requestCount)
        mp3()
        server.enqueue(MockResponse().setResponseCode(402))
        val result = runCatching { studio.revoice(book, actor.name, plan.signature, cfg) {} }
        assertEquals(result.toString(), 402, (result.exceptionOrNull() as? ServiceError)?.code)
        val updated = db.lines(ch[0].id).first()
        assertNotEquals(initial[0][0].clip, updated.clip)
        assertEquals(initial[0][0].speech, updated.speech)
        assertEquals(3000L, db.chapter(ch[0].id)!!.duration)
        assertEquals(initial[1], db.lines(ch[1].id))
        assertEquals(mapOf("林夏" to 1), counts(book))
        assertEquals(1, db.charges(book).size)
        db.recover()
        assertTrue(db.file("saved-2".digest()).exists())
        assertTrue(db.file("saved-1".digest()).exists())
        val resume = db.revoicePlan(book, actor.name, cfg)
        assertEquals(listOf(ch[1].id), resume.chapters)
        mp3()
        val progress = mutableListOf<Progress>()
        studio.revoice(book, actor.name, resume.signature, cfg) { progress += it }
        assertEquals(1, progress.last().done)
        assertTrue(counts(book).isEmpty())
        assertEquals(jobs, db.jobs())
        assertEquals(updated, db.lines(ch[0].id).first())
        assertEquals(3, server.requestCount)
        for (n in listOf(1, 2, 2)) {
            val body = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("third", body.getString("voice_id"))
            assertEquals("改过的第${n}句。", body.getString("input"))
        }
        assertEquals(plan.characters, db.charges(book).sumOf { it.charge.quantity })
        assertEquals(plan.estimate, db.bill(book).high, 1e-9)
        for (i in ch.indices) {
            val lines = db.lines(ch[i].id)
            assertEquals(initial[i].drop(1), lines.drop(1))
            if (i >= 2) assertEquals(initial[i], lines)
        }
        db.prune()
        assertFalse(db.file("saved-2".digest()).exists())
        assertTrue(db.file("saved-1".digest()).exists())
        Unit
    }

    @Test
    fun pauseThenSwitchBackOnlyReplacesTheAlreadyUpdatedChapter() = runBlocking {
        val book = prepare()
        val ch = db.chapters(book)
        val original = db.lines(ch[1].id)
        db.changeActor(book, actor.copy(voice = "second"))
        val plan = db.revoicePlan(book, actor.name, cfg)
        mp3()
        val task = launch {
            val running = coroutineContext.job
            studio.revoice(book, actor.name, plan.signature, cfg) {
                if (it.done == 1) running.cancel()
            }
        }
        task.join()
        assertTrue(task.isCancelled)
        assertEquals(1, server.requestCount)
        assertEquals(listOf(ch[1].id), db.revoicePlan(book, actor.name, cfg).chapters)
        db.changeActor(book, actor)
        val rollback = db.revoicePlan(book, actor.name, cfg)
        assertEquals(listOf(ch[0].id), rollback.chapters)
        mp3()
        studio.revoice(book, actor.name, rollback.signature, cfg) {}
        assertTrue(counts(book).isEmpty())
        assertEquals(original, db.lines(ch[1].id))
        assertEquals(2, server.requestCount)
        Unit
    }

    @Test
    fun switchingBackBudgetAndStaleConfirmationNeverDestroyOriginalClips() = runBlocking {
        val book = prepare()
        val snapshot = db.chapters(book).map { db.lines(it.id) }
        db.changeActor(book, actor.copy(priority = 1))
        assertTrue(counts(book).isEmpty())
        db.changeActor(book, actor.copy(voice = "new"))
        val plan = db.revoicePlan(book, actor.name, cfg)
        val limited = cfg.copy(allowance = Allowance(0.00000001))
        assertTrue(
            runCatching { studio.revoice(book, actor.name, plan.signature, limited) {} }.isFailure
        )
        db.changeActor(book, actor.copy(voice = "later"))
        assertTrue(
            runCatching { studio.revoice(book, actor.name, plan.signature, cfg) {} }.isFailure
        )
        db.changeActor(book, actor)
        assertTrue(counts(book).isEmpty())
        assertEquals(0, server.requestCount)
        assertEquals(snapshot, db.chapters(book).map { db.lines(it.id) })
        Unit
    }

    @Test
    fun narratorRevoiceSkipsSilenceAndRespectsMode() = runBlocking {
        val book = prepare()
        val ch = db.chapters(book)
        db.clip(ch[0].id, 2, SILENT_CLIP, 80, 120)
        db.changeActor(book, Actor(NARRATOR, voice = "narrator-2"))
        assertEquals(mapOf(NARRATOR to 2), counts(book))
        val plan = db.revoicePlan(book, NARRATOR, cfg)
        assertEquals(listOf(ch[1].id, ch[3].id), plan.chapters)
        mp3()
        studio.revoice(book, NARRATOR, plan.signature, cfg) {}
        assertEquals(1, server.requestCount)
        assertEquals(SILENT_CLIP, db.lines(ch[0].id)[1].clip)
        assertEquals(db.charges(book).last().charge.high, plan.estimate, 1e-9)
        assertEquals("shared".digest(), db.lines(ch[2].id)[1].clip)
        assertTrue(counts(book).isEmpty())
        Unit
    }
}
