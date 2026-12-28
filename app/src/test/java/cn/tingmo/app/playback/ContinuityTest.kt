package cn.tingmo.app

import android.content.Intent
import android.os.Looper
import androidx.media3.common.Player
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContinuityTest {
    private lateinit var app: TingMo
    private val db get() = app.db
    private val on = ListeningPlan(generate = true)

    @Before
    fun ready() {
        app = RuntimeEnvironment.getApplication() as TingMo
        runBlocking { app.startup.await() }
    }

    @After
    fun closeLibrary() {
        if (::app.isInitialized) db.close()
    }

    private fun book(title: String, count: Int = 3) =
        db.add(Manuscript(title, "", "TXT", (1..count).map { Part("第 $it 章", "$title 的第 $it 天。") }))

    private fun record(c: Chapter, key: String = "shared"): Chapter {
        val hash = key.digest()
        val file = db.file(hash)
        file.parentFile!!.mkdirs()
        file.writeBytes(javaClass.getResourceAsStream("/silence.mp3")!!.use { it.readBytes() })
        db.append(c, Page(db.cast(c.book), listOf(Cue(1, db.body(c.id)))), 1)
        db.clip(c.id, 1, hash, 1248, file.length())
        return db.chapter(c.id)!!
    }

    @Test
    fun spendingRequiresAPositiveAmountOrExplicitUnlimitedSelection() {
        for (amount in listOf("", " ", "0", "0.0", "-1", "NaN", "Inf", "1e2", "10000.1"))
            assertNull(listeningCap(amount, unlimited = false))
        assertEquals(2.5, listeningCap("2.5", false)!!, 0.0)
        assertEquals(10000.0, listeningCap("10000", false)!!, 0.0)
        assertEquals(0.0, listeningCap("", true)!!, 0.0)
        assertEquals("仅本书 · 上限 ¥0.00001", on.copy(cap = 0.00001).authorizationLabel())
        assertEquals("全系列 · 不限额", on.copy(series = true).authorizationLabel())
    }

    @Test
    fun rollingWindowCountsCachedChaptersAndFollowsVolumeOrderOnlyWhenAllowed() {
        val a = book("早春")
        val b = book("深秋")
        db.saveSeries(Series(0, "四季", listOf(a, b)))
        val (first, mid, last) = db.chapters(a)
        val point = AutoCursor(first.id)
        assertNull(db.bufferTarget(point, ListeningPlan()))
        assertEquals(first, db.bufferTarget(point, on)!!.chapter)
        record(first)
        assertNull(db.bufferTarget(point.copy(limit = 0), on))
        assertEquals(mid, db.bufferTarget(point, on)!!.chapter)
        record(mid)
        assertNull(db.bufferTarget(point, on.copy(ahead = 1)))
        assertEquals(last, db.bufferTarget(point, on)!!.chapter)
        record(last)
        val next = db.chapters(b).first()
        assertEquals(next, db.following(last, on).list.first())
        assertTrue(db.following(last, on.copy(volumes = false)).list.isEmpty())
        assertNull(db.bufferTarget(AutoCursor(last.id), on))
        assertNull(db.bufferTarget(point, on.copy(series = true)))
        assertEquals(next, db.bufferTarget(point, on.copy(ahead = ALL_AHEAD, series = true))!!.chapter)
        db.playlist(a, listOf(last.id, mid.id))
        assertEquals(mid.id, db.following(last, on).list.single().id)
        assertTrue(db.following(mid, on).list.isEmpty())
        assertNull(db.bufferTarget(AutoCursor(last.id), on.copy(series = true)))
    }

    @Test
    fun sharedAllowanceSurvivesReopenAndDoesNotFollowDetachedVolumes() {
        val a = book("河岸")
        val b = book("海边")
        db.saveSeries(Series(0, "水", listOf(a, b)))
        app.plans.save(a, on.copy(cap = 1.0))
        assertFalse(app.plans.read(b).enabled)
        app.plans.allowance(a).reserve(.6)
        app.plans.save(a, on.copy(cap = 1.0, series = true))
        val again = ListeningPlans(app, db)
        assertTrue(again.read(b).across)
        assertEquals(.6, again.read(b).spent, .00001)
        assertThrows(IllegalStateException::class.java) { again.allowance(b).reserve(.5) }
        again.allowance(b).reserve(.4)
        assertEquals(1.0, app.plans.read(a).spent, .00001)
        db.dissolveSeries(db.seriesId(a)!!)
        assertFalse(again.read(b).enabled)
        assertFalse(again.read(a).across)
        again.save(a, on, reset = true)
        assertEquals(0.0, again.read(a).spent, .00001)
    }

    @Test
    fun retryCompletesOnceWithoutTouchingPausedManualQueueOrEditedText() = runBlocking {
        val b = book("归途")
        val (ch, manual) = db.chapters(b)
        db.enqueue(listOf(manual.id), 1, start = false)
        val jobs = db.jobs()
        val line = Cue(1, db.body(ch.id), speech = "沿着小路。")
        db.append(ch, Page(db.cast(b), listOf(line.copy(speech = ""))), 1)
        db.edit(ch.id, line)
        db.changeActor(b, Actor(NARRATOR, voice = "fixed", locked = true))
        var calls = 0
        val fake = object : SpeechProvider by MossSpeech {
            override val pcm: StreamingSpeech? = null
            override suspend fun synthesize(
                api: Cloud, request: SpeechRequest, options: Options, gate: RequestGate?,
            ): ByteArray {
                assertTrue(request.body.getString("input").contains("沿着小路"))
                if (++calls == 1) throw NetworkDrop("测试", java.net.ConnectException("offline"))
                return javaClass.getResourceAsStream("/silence.mp3")!!.use { it.readBytes() }
            }
        }
        val studio = Studio(db, Cloud(), { 1248L }, 0)
        val config = Options(moss = "local", provider = fake)
        val target = AutoTarget(ch, 1)
        studio.bufferChapter(db, target, config, listOf(0L)) {}
        studio.bufferChapter(db, target, config) {}
        assertEquals(2, calls)
        assertEquals(jobs, db.jobs())
        assertTrue(db.chapter(ch.id)!!.done)
        assertEquals(line.speech, db.lines(ch.id).single().speech)
        assertEquals(0, db.chapter(ch.id)!!.queue)
    }

    @Test
    fun lostResponseAndLocalWriteFailuresNeverSubmitTheSameLineTwice() = runBlocking {
        for (error in listOf(IOException("write"), NetworkDrop("测试", java.net.SocketTimeoutException()))) {
            val b = book("回应丢失 ${error.message}")
            val ch = db.chapters(b).first()
            db.append(ch, Page(listOf(Actor(NARRATOR, voice = "v")), listOf(Cue(1, db.body(ch.id)))), 1)
            var calls = 0
            val fake = object : SpeechProvider by MossSpeech {
                override val pcm: StreamingSpeech? = null
                override suspend fun synthesize(
                    api: Cloud, request: SpeechRequest, options: Options, gate: RequestGate?,
                ): ByteArray {
                    calls++
                    throw error
                }
            }
            val cfg = Options(provider = fake, moss = "local", allowance = Allowance(1.0))
            val failure = runCatching {
                Studio(db, Cloud(), interval = 0).bufferChapter(db, AutoTarget(ch, 1), cfg, listOf(0L, 0L)) {}
            }.exceptionOrNull()
            // Coroutine stack trace recovery may copy an IOException.
            assertEquals(error.javaClass, failure?.javaClass)
            assertEquals(error.message, failure?.message)
            assertEquals(1, calls)
            assertEquals(0, db.chapter(ch.id)!!.queue)
            assertTrue(checkNotNull(cfg.allowance).total > 0.0)
        }
    }

    @Test
    fun staleBudgetAndDetachedVolumeCannotSpendAfterSettingsChange() {
        val first = book("山前")
        val second = book("山后")
        db.saveSeries(Series(0, "山", listOf(first, second)))
        val plan = on.copy(series = true, cap = 1.0)
        app.plans.save(first, plan)
        val stale = app.plans.allowance(first, second)
        stale.reserve(.8)
        app.plans.save(second, plan.copy(series = false))
        assertEquals(.8, app.plans.read(second).spent, .00001)
        assertThrows(IllegalStateException::class.java) { stale.reserve(.1) }
        assertThrows(IllegalStateException::class.java) { app.plans.allowance(first, second) }
        assertThrows(IllegalStateException::class.java) { app.plans.allowance(second).reserve(.3) }
        val local = app.plans.allowance(second)
        app.plans.save(second, plan.copy(series = false, generate = false))
        assertThrows(IllegalStateException::class.java) { local.reserve(.1) }
    }

    @Test
    fun cancelledAutomaticWorkKeepsSavedCueAndResumesAtMissingAudio() = runBlocking {
        val b = book("灯塔")
        val ch = db.chapters(b).first()
        val lines = listOf(Cue(1, "第一段。"), Cue(2, "第二段。"))
        db.append(ch, Page(db.cast(b), lines), lines.size)
        db.changeActor(b, Actor(NARRATOR, voice = "fixed", locked = true))
        val calls = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        val fake = object : SpeechProvider by MossSpeech {
            override val pcm: StreamingSpeech? = null
            override suspend fun synthesize(
                api: Cloud, request: SpeechRequest, options: Options, gate: RequestGate?,
            ): ByteArray {
                calls.add(request.body.getString("input"))
                if (calls.size == 2) {
                    started.complete(Unit)
                    awaitCancellation()
                }
                return javaClass.getResourceAsStream("/silence.mp3")!!.use { it.readBytes() }
            }
        }
        val studio = Studio(db, Cloud(), { 1248L }, 0)
        val cfg = Options(moss = "local", provider = fake)
        val target = AutoTarget(ch, 1)
        val job = launch { studio.bufferChapter(db, target, cfg) {} }
        withTimeout(5000L) { started.await() }
        job.cancelAndJoin()
        assertEquals(0, db.chapter(ch.id)!!.queue)
        assertEquals(1, db.chapter(ch.id)!!.ready)
        assertTrue(db.playableCue(ch.id, 1))
        assertFalse(db.playableCue(ch.id, 2))
        studio.bufferChapter(db, target, cfg) {}
        assertEquals(3, calls.size)
        assertEquals(calls[1], calls[2])
        assertTrue(db.chapter(ch.id)!!.done)
    }

    @Test
    fun storageRemovalPreservesSharedAudioAndUnselectedChapters() {
        val b = book("轻舟")
        val (first, last) = db.chapters(b).map { record(it) }
        val cue = db.lines(first.id).single()
        val id = "other".digest()
        db.file(cue.clip).copyTo(db.file(id))
        db.commitClips(first.id, listOf(Library.Saved(1, id, 1248L, cue.size)), replacing = mapOf(1 to cue.clip))
        assertEquals(cue.size, db.cacheBytes(listOf(b), 1..2, true))
        assertEquals(2 * cue.size, db.cacheBytes(listOf(b), 1..2))
        db.clearAudioRange(b, 1..1, true)
        assertEquals(0L, db.cacheBytes(listOf(b), 1..2, true))
        assertTrue(db.chapter(first.id)!!.done)
        db.clearAudioRange(b, 1..1, false)
        db.prune()
        assertTrue(db.chapter(first.id)!!.scripted)
        assertFalse(db.chapter(first.id)!!.done)
        assertTrue(db.playableCue(last.id, 1))
        assertFalse(db.file(id).exists())
        assertEquals(2496L, db.remainingAudio(db.books().single()))
    }

    @Test
    fun mediaSessionAdvancesOnceAndStopsAfterTwoChapters() {
        val book = book("小城")
        val chapters = db.chapters(book).map { record(it) }
        val ctrl = Robolectric.buildService(ListenService::class.java).create()
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        fun waitFor(ok: () -> Boolean) {
            val until = System.nanoTime() + 7_000_000_000L
            while (!ok() && System.nanoTime() < until) {
                looper.idle()
                Thread.sleep(10)
            }
            assertTrue(app.notice.value, ok())
        }
        try {
            val service = ctrl.get()
            val transport = service.transportPlayer
            service.onStartCommand(
                Intent(app, ListenService::class.java).setAction("listen").putExtra("ch", chapters.first().id),
                0, 1,
            )
            waitFor { app.listening.value?.ch?.id == chapters.first().id }
            assertTrue(transport.playWhenReady)
            service.sleep(-2)
            // Clearing an active queue gives Media3 the same STATE_ENDED event as the last clip.
            transport.clearMediaItems()
            waitFor { app.listening.value?.ch?.id == chapters[1].id }
            assertEquals(-1L, app.listening.value!!.sleep)
            transport.clearMediaItems()
            waitFor { !transport.playWhenReady && transport.playbackState == Player.STATE_ENDED }
            assertEquals(chapters[1].id, app.listening.value!!.ch.id)
            assertEquals(0L, app.listening.value!!.sleep)
            assertEquals(1f, sleepGain(0, false), .01f)
            assertEquals(.5f, sleepGain(5000, true), .01f)
            assertEquals(1f, sleepGain(15000, true), .01f)
        } finally {
            ctrl.destroy()
        }
    }
}
