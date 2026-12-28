package cn.tingmo.app

import android.content.Intent
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackTest {
    @Test
    fun directReadCannotResumeTheBooksAutomaticAnalysisPlan() {
        val book = Book(1, "夜航", "", "TXT", 1, 2, 1, 1, 1, 0, "", 0)
        val chapter = Chapter(1, 1, 1, "渡口", 2, 1, 1, 1, 1500, 0, "")
        val lines = listOf(Cue(1, "走。", duration = 1500))
        val session = Listening(book, chapter, lines, starts(lines), playing = true)
        assertTrue(session.canPrefetch)
        assertFalse(session.copy(textOnly = true).copy(time = 100).canPrefetch)
        assertFalse(session.copy(sampleEnd = 1).canPrefetch)
    }

    @Test
    fun volumeKeyGuardReadsCurrentPlaybackBeforeRecomposition() {
        val book = Book(1, "夜航", "", "TXT", 1, 2, 1, 1, 1, 0, "", 0)
        val chapter = Chapter(1, 1, 1, "渡口", 2, 1, 1, 1, 1500, 0, "")
        val lines = listOf(Cue(1, "走。", duration = 1500))
        val active = Listening(book, chapter, lines, starts(lines), playing = true)
        val listening = mutableStateOf<Listening?>(null)
        val controls = ReadingPlayback(null, null, null, false, listening)

        assertFalse(controls.isPlaying)
        listening.value = active
        assertTrue(controls.isPlaying)
        listening.value = active.copy(playing = false)
        assertFalse(controls.isPlaying)
        listening.value = null
        assertFalse(controls.isPlaying)
    }

    @Test
    fun playerTracksMediaPositionAndKeepsShortCardsStill() {
        val app = RuntimeEnvironment.getApplication() as TingMo
        runBlocking { app.startup.await() }
        val db = app.db
        val id = db.add(Importer.text("小舟", "走。\n停一会。"))
        val ch = db.chapters(id).single()
        val lines = listOf(Cue(1, "走。", duration = 1500), Cue(2, "停一会。", duration = 5000))
        val s =
            Listening(
                db.books().single(),
                ch,
                lines,
                listOf(0L, 2000L, 7000L),
                index = 1,
                speed = 2f,
                edges = listOf(null, Edges(300, 700)),
            )
        assertEquals(0f, s.copy(time = 1700).speechFraction(), .001f)
        assertEquals(0f, s.copy(time = 2200).speechFraction(), .001f)
        assertEquals(.5f, s.copy(time = 4300).speechFraction(), .001f)
        assertEquals(1f, s.copy(time = 6600).speechFraction(), .001f)
        assertEquals(.5f, s.copy(time = 4500, edges = emptyList()).speechFraction(), .001f)
        assertEquals(
            .5f,
            s.copy(time = 4500, edges = listOf(null, Edges(3000, 3000))).speechFraction(),
            .001f,
        )
        assertEquals(transcriptTop(600, 300, 10f), transcriptTop(600, 300, 285f))
        assertEquals(0, transcriptTop(600, 2400, 60f))
        assertTrue(transcriptTop(600, 2400, 2100f) < transcriptTop(600, 2400, 1400f))
    }

    @Test
    fun autoAppendDoesNotSkipGapsOrOverridePause() {
        val app = RuntimeEnvironment.getApplication() as TingMo
        runBlocking { app.startup.await() }
        val db = app.db
        val book = db.add(Importer.text("春", "停。\n听。\n走。"))
        val ch = db.chapters(book).single()
        val cues = (1..3).map { Cue(it, "句$it") }
        db.append(ch, Page(db.cast(book), cues), 3)
        db.enqueue(listOf(ch.id), 2)
        val hash = "growing".digest()
        val file = db.file(hash)
        file.parentFile!!.mkdirs()
        file.writeBytes(javaClass.getResourceAsStream("/silence.mp3")!!.use { it.readBytes() })
        val ctrl = Robolectric.buildService(ListenService::class.java).create()
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        fun waitFor(ok: () -> Boolean) {
            val timeout = System.nanoTime() + 5_000_000_000L
            while (!ok() && System.nanoTime() < timeout) {
                looper.idle()
                Thread.sleep(10)
            }
            assertTrue(app.notice.value, ok())
        }
        try {
            val service = ctrl.get()
            service.onStartCommand(
                Intent(app, ListenService::class.java).setAction("follow").putExtra("ch", ch.id),
                0,
                1,
            )
            db.clip(ch.id, 3, hash, 1248, file.length())
            db.clip(ch.id, 1, hash, 1248, file.length())
            waitFor { app.listening.value != null }
            service.pause()
            assertEquals(listOf(1), app.listening.value!!.lines.map { it.id })
            service.pacing(3)
            db.clip(ch.id, 2, hash, 1248, file.length())
            db.finish(ch.id)
            waitFor { app.listening.value?.lines?.size == 3 }
            assertEquals(listOf(1, 2, 3), app.listening.value!!.lines.map { it.id })
            assertEquals(3, app.listening.value!!.pacing)
            val extended = app.listening.value!!
            assertEquals(Pacing.times(extended.lines, extended.edges, 3), extended.starts)
            assertFalse(app.listening.value!!.playing)
            assertTrue(app.listening.value!!.ch.done)
            service.close()
        } finally {
            ctrl.destroy()
        }
    }

    @Test
    fun listeningAnchorsHistoryAndReviewUseTheOriginalCue() {
        val app = RuntimeEnvironment.getApplication() as TingMo
        runBlocking { app.startup.await() }
        val db = app.db
        val book = db.add(Importer.text("海风", "桥边下雨。\n灯塔亮了。\n桥边下雨。"))
        val ch = db.chapters(book).single()
        val body = db.body(ch.id)
        val cues = listOf(Cue(1, "桥边下雨。"), Cue(2, "灯塔亮了。"), Cue(3, "桥边下雨。", speech = "短。"))
        db.append(ch, Page(emptyList(), cues), cues.size)
        db.readPosition(book, ch.id, 1)
        db.position(book, ch.id, 3, 500)
        db.clip(ch.id, 3, "rain".digest(), 1000, 12)
        val saved = db.books().single()
        assertEquals(body.lastIndexOf("桥边下雨。") + 2, db.listeningAnchor(saved))
        assertEquals(1, db.books().single().anchor)
        assertEquals(1, db.pageListenPlan(ch.id, saved.anchor).first)
        val lines = db.lines(ch.id)
        val state = Listening(saved, ch, lines, starts(lines), index = 2, speed = 2f)
        assertEquals(500L, state.remaining)
        repeat(HISTORY_LIMIT + 2) { db.rememberJump(state.copy(time = it.toLong())) }
        assertEquals(HISTORY_LIMIT, db.listeningPoints(book, false).size)
        assertEquals(HISTORY_LIMIT + 1L, db.listeningPoints(book, false).first().offset)
        repeat(2) { db.flagCue(ch.id, 3, true) }
        assertEquals(3, db.listeningPoints(book, true).single().line)
        db.reset(ch.id)
        assertTrue(db.listeningPoints(book, true).isEmpty())
        assertTrue(db.listeningPoints(book, false).isEmpty())
    }

    @Test
    fun realWavGapSeekingAndResume() {
        val app = RuntimeEnvironment.getApplication() as TingMo
        runBlocking { app.startup.await() }
        val db = app.db
        val book = db.add(Importer.text("桥", "桥边下雨。\n“走吧。”"))
        val ch = db.chapters(book).single()
        val lines = listOf(Cue(1, "桥边下雨。", start = 0), Cue(2, "“走吧。”", role = "甲", start = 6))
        db.append(ch, Page(db.cast(book), lines), 2)
        for (cue in lines) {
            val hash = "fixture-${cue.id}".digest()
            val parent = db.file(hash).parentFile!!
            parent.mkdirs()
            val file = java.io.File(parent, "$hash.wav")
            val raw = ByteArray(32000)
            java.util.Arrays.fill(raw, 1600, 28800, 1.toByte())
            file.writeBytes(Pcm(16000, raw, 0).wav())
            assertEquals(Edges(50, 100), AudioEdges.read(file, Long.MAX_VALUE))
            db.clip(ch.id, cue.id, hash, 1000, file.length())
        }
        val ctrl = Robolectric.buildService(ListenService::class.java).create()
        try {
            val service = ctrl.get()
            service.onStartCommand(
                Intent(app, ListenService::class.java).setAction("listen").putExtra("ch", ch.id),
                0,
                1,
            )
            val looper = Shadows.shadowOf(Looper.getMainLooper())
            val timeout = System.nanoTime() + 5_000_000_000L
            while (app.listening.value == null && System.nanoTime() < timeout) {
                looper.idle()
                Thread.sleep(10)
            }
            service.pause()
            val now = app.listening.value!!
            assertEquals(listOf(0L, 1330L, 2330L), now.starts)
            assertEquals(1 to 75L, now.seekPoint(1075))
            service.seek(1075)
            assertEquals(0, app.listening.value!!.index)
            service.pacing(1)
            assertFalse(app.listening.value!!.playing)
            service.pacing(Pacing.NORMAL)
            service.seek(1330)
            assertEquals(1, app.listening.value!!.index)
            service.seek(1450)
            service.pacing(0)
            assertEquals(1120L, app.listening.value!!.time)
            assertEquals(2000L, app.listening.value!!.total)
            service.minimumGap(400)
            assertEquals(1250L, app.listening.value!!.starts[1])
            service.speed(2f)
            assertEquals(1650L, app.listening.value!!.starts[1])
            assertEquals(120L, app.listening.value!!.time - app.listening.value!!.starts[1])
            service.minimumGap(0)
            service.speed(1f)
            assertFalse(app.listening.value!!.playing)
            val prefs = app.getSharedPreferences("listen", 0)
            prefs.edit().putInt("backSeconds", 5).putInt("forwardSeconds", 30).apply()
            val transport = service.transportPlayer
            assertEquals(5000L, transport.seekBackIncrement)
            assertEquals(30000L, transport.seekForwardIncrement)
            transport.seekBack()
            assertEquals(0L, app.listening.value!!.time)
            transport.seekToNext()
            assertEquals(1, app.listening.value!!.index)
            transport.seekToPrevious()
            assertEquals(0, app.listening.value!!.index)
            transport.seekForward()
            assertEquals(1, app.listening.value!!.index)
            assertFalse(app.listening.value!!.playing)
            service.onStartCommand(
                Intent(app, ListenService::class.java)
                    .setAction("listen")
                    .putExtra("ch", ch.id)
                    .putExtra("line", 2)
                    .putExtra("sampleEnd", 2),
                0,
                2,
            )
            val until = System.nanoTime() + 5_000_000_000L
            while (app.listening.value?.sampleEnd != 2 && System.nanoTime() < until) {
                looper.idle()
                Thread.sleep(10)
            }
            val sample = app.listening.value!!
            assertEquals(2, sample.lines.single().id)
            assertFalse(sample.canGrow)
            service.close()
        } finally {
            ctrl.destroy()
        }
    }

    @Test
    fun offlinePlaylistAndControls() {
        val app = RuntimeEnvironment.getApplication() as TingMo
        runBlocking { app.startup.await() }
        val db = app.db
        val book = db.add(Importer.text("山林", "林间。\n雨声。"))
        val ch = db.chapters(book).single()
        val cues = listOf(Cue(1, "林间。"), Cue(2, "雨声。", mood = 3))
        db.append(ch, Page(db.cast(book), cues), 2)
        val hash = "silence".digest()
        val file = db.file(hash)
        file.parentFile!!.mkdirs()
        file.writeBytes(javaClass.getResourceAsStream("/silence.mp3")!!.use { it.readBytes() })
        cues.forEach { db.clip(ch.id, it.id, hash, 1248, file.length()) }
        db.position(book, ch.id, 2, 200)
        val ctrl = Robolectric.buildService(ListenService::class.java).create()
        try {
            val service = ctrl.get()
            val command =
                Intent(app, ListenService::class.java).setAction("listen").putExtra("ch", ch.id)
            service.onStartCommand(command, 0, 1)
            val looper = Shadows.shadowOf(Looper.getMainLooper())
            val timeout = System.nanoTime() + 5_000_000_000L
            while (app.listening.value == null && System.nanoTime() < timeout) {
                looper.idle()
                Thread.sleep(10)
            }
            assertNotNull(app.notice.value, app.listening.value)
            service.pause()
            assertEquals(1, app.listening.value!!.index)
            val normal = app.listening.value!!
            assertTrue(normal.total >= 2496L)
            assertEquals(normal.starts[1] + 200, normal.time)
            service.pacing(0)
            assertEquals(2496L, app.listening.value!!.total)
            assertEquals(1448L, app.listening.value!!.time)
            service.pacing(3)
            assertFalse(app.listening.value!!.playing)
            assertEquals(1, app.listening.value!!.index)
            service.seek(500)
            assertEquals(0, app.listening.value!!.index)
            service.speed(1.25f)
            assertEquals(1.25f, app.listening.value!!.speed)
            service.sleep(-1)
            assertEquals(-1L, app.listening.value!!.sleep)
            service.close()
            assertNull(app.listening.value)
        } finally {
            ctrl.destroy()
        }
        assertNull(app.deck)
    }
}
