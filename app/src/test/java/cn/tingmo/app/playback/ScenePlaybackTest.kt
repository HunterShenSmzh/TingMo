package cn.tingmo.app

import android.os.Looper
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.io.File
import java.time.Duration
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScenePlaybackTest {
    private val auto = ImmersionSettings(scene = "auto", score = "auto")

    @Test
    fun onlyTheNightRecordingGetsExtraAttenuation() {
        assertEquals(auto.sceneVolume * .5f, SceneMix("rain").sceneGain(auto, .5f), .0001f)
        assertEquals(auto.sceneVolume * .5f * .65f, SceneMix("night").sceneGain(auto, .5f), .0001f)
    }

    @Test
    fun cachedSelectionUsesUnrecordedContextAndCanSeekAcrossAppendedLines() {
        val timeline = SceneTimeline()
        val intro = Cue(1, "街角。", hints = LineHints(scene = "rain", score = "tense"))
        val sheet = SceneChapter(prefix = listOf(intro))
        val queue = listOf(Cue(2, "出发。", role = "行人"))
        val first = SceneMix("rain", "tense")
        assertEquals(first, sheet.at(timeline, queue, 0, 0, auto))
        val next = queue + Cue(3, "结束。", hints = LineHints(scene = "none", score = "none"))
        assertEquals(SceneMix(), sheet.at(timeline, next, 1, 0, auto))
        assertEquals(first, sheet.at(timeline, next, 0, 0, auto))
        val retake = listOf(queue.first().copy(hints = LineHints(scene = "sea")))
        assertEquals(SceneMix("sea", "tense"), sheet.at(timeline, retake, 0, 0, auto))
        assertEquals(1, queue.size)
    }

    @Test
    fun liveAndSystemReadingUseTheCurrentSpokenStepAcrossRequests() {
        val a = "雨夜。"
        val b = "气氛骤然紧张。"
        val c = "雨停了。"
        val left = SpeechStep(a.length, SpokenSpan(8, 0, a.length))
        val right = SpeechStep((a + b).length, SpokenSpan(8, a.length, (a + b).length))
        val first = EngineChunk(a + b, listOf(left, right))
        val second =
            EngineChunk(
                c,
                listOf(SpeechStep(c.length, SpokenSpan(8, right.end, right.end + c.length))),
            )
        val sheet = SceneChapter(chunks = listOf(first, second))
        assertEquals(8L, sheet.chapterId)
        val timeline = SceneTimeline()
        fun at(chunk: Int, step: Int) = sheet.at(timeline, emptyList(), chunk, step, auto)
        assertEquals(SceneMix("rain", ""), at(0, 0))
        assertEquals(SceneMix("rain", "tense"), at(0, 1))
        assertEquals(SceneMix("", "tense"), at(1, 0))
        assertEquals(SceneMix("rain", ""), at(0, 0))
    }

    @Test
    fun onlyAutomaticAdjacentChaptersCanReuseTheCurrentLocalScene() {
        val start = Chapter(8, 2, 1, "出发", 10, 1, 1, 1, 800, 0, "")
        val from = SceneChapter(start)
        val next = start.copy(id = 9, no = 2)
        assertTrue(SceneChapter(next, continued = true).follows(from))
        assertFalse(SceneChapter(next).follows(from))
        assertFalse(SceneChapter(next.copy(no = 3), continued = true).follows(from))
        assertFalse(SceneChapter(next.copy(book = 3), continued = true).follows(from))
        assertFalse(SceneChapter(next, continued = true).follows(null))
        assertFalse(SceneChapter().follows(from))
    }

    private class Loop(val file: File, val fail: () -> Unit) : SceneLoop {
        override var remaining = Long.MAX_VALUE
        var gain = 0f
        var playing = false
        var closed = false

        override fun volume(level: Float) {
            gain = level
        }

        override fun play() {
            playing = true
        }

        override fun pause() {
            playing = false
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun tappingTheSameOrPreviousLineReplaysItsHitWithoutRetriggeringThePriorLine() {
        val app = RuntimeEnvironment.getApplication() as TingMo
        val manager = app.immersion
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val main = shadowOf(Looper.getMainLooper())
        val player = ExoPlayer.Builder(app).setUsePlatformDiagnostics(false).build()
        val owner = object : ForwardingPlayer(player) {
            override fun isPlaying() = true
            override fun getPlayWhenReady() = true
        }
        val lines = listOf(
            Cue(1, "他关上门。", duration = 3000),
            Cue(2, "铃声响起。", duration = 3000),
            Cue(3, "他走远了。", duration = 3000),
        )
        val chapter = Chapter(87, 9, 1, "听声", 15, 3, 3, 3, 9000, 0, "")
        val plans = ChapterSoundPlans(app.noBackupFilesDir)
        val library = DirectorLibrary(manager.music, manager.effects, manager.installedScenes())
        val plan = DirectorPlan(listOf(
            SoundEvent("shots", "door", 0, .8, 0, 0, 2),
            SoundEvent("shots", "bell", 1, .35, 0, 0, 2),
        ))
        val key = plans.key(chapter, lines, library, PlanSource.MODEL)
        plans.write(chapter.id, PlanSource.MODEL, key, plan)
        val opened = mutableListOf<String>()
        var preload = false
        val scenes = ScenePlayback(app, owner, scope, resolve = { id ->
            when {
                // Observe the upcoming hit without opening a real background decoder.
                id == "bell" && preload -> { preload = false; null }
                id == "door" || id == "bell" -> File(id)
                else -> null
            }
        }, openAction = { file, _, _ ->
            opened += file.name
            object : ActionClip {
                override fun volume(level: Float) {}
                override fun close() {}
            }
        })
        fun await(condition: () -> Boolean) {
            val until = System.nanoTime() + 5_000_000_000L
            while (!condition() && System.nanoTime() < until) {
                main.idle()
                Thread.sleep(5)
            }
            assertTrue("Opened $opened", condition())
        }
        try {
            manager.select(SoundPack.EFFECTS, "auto")
            manager.direct(true)
            scenes.open(SceneChapter(chapter, script = lines))
            scenes.point(lines, 1, elapsed = 1050)
            await { opened.size == 1 }
            for (from in listOf(1, 2)) {
                scenes.point(lines, from, elapsed = 2400)
                scenes.beginSeek()
                preload = true
                scenes.point(lines, 1)
                await { !preload }
                assertEquals(List(from) { "bell" }, opened)
                scenes.point(lines, 1, elapsed = 1050)
                await { opened.size > from }
                assertEquals(List(from + 1) { "bell" }, opened)
            }
        } finally {
            scenes.close()
            player.release()
            scope.cancel()
            manager.select(SoundPack.EFFECTS, "")
            manager.direct(false)
        }
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun loopsFollowOwnerFocusVolumeBufferingAndSettings() {
        val app = RuntimeEnvironment.getApplication() as TingMo
        val manager = app.immersion
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val main = shadowOf(Looper.getMainLooper())
        val player = ExoPlayer.Builder(app).setUsePlatformDiagnostics(false).build()
        val owner =
            object : ForwardingPlayer(player) {
                var ready = true
                var focus = true
                var buffering = false

                override fun getPlayWhenReady() = ready

                override fun isPlaying() = ready && focus && !buffering

                override fun getPlaybackSuppressionReason() =
                    if (focus) Player.PLAYBACK_SUPPRESSION_REASON_NONE
                    else Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
            }
        val activity = VoiceActivity()
        val files = mapOf("rain" to File("rain"), "tense" to File("tense"))
        val opened = mutableListOf<Loop>()
        val scenes =
            ScenePlayback(app, owner, scope, files::get, activity = activity) { file, fail ->
                Loop(file, fail).also(opened::add)
            }
        fun await(condition: () -> Boolean) {
            val until = System.nanoTime() + 5_000_000_000L
            while (!condition() && System.nanoTime() < until) {
                main.idle()
                Thread.sleep(10)
            }
            assertTrue(condition())
        }
        // Real Media3 volume events also cause the listener to re-read the transport state.
        fun update(level: Float) {
            player.volume = level
            main.idle()
        }
        try {
            scenes.open(SceneChapter())
            val cue = Cue(1, "街角。", hints = LineHints(scene = "rain", score = "tense"))
            scenes.point(listOf(cue), 0)
            main.idle()
            assertTrue(opened.isEmpty())
            manager.select(SoundPack.AMBIENCE, "auto")
            manager.select(SoundPack.MUSIC, "auto")
            await { manager.nowPlaying.value == SceneMix("rain", "tense") }
            main.idleFor(Duration.ofSeconds(1))
            val rain = opened.single { it.file == files["rain"] }
            update(.5f)
            assertEquals(manager.settings.value.sceneVolume * .5f, rain.gain, .001f)
            val song = opened.single { it.file == files["tense"] }
            manager.duck(3)
            await { activity.enabled }
            val samples = java.nio.ByteBuffer.wrap(ByteArray(960) { 20 })
            activity.scan(samples, 0, 48000, 1)
            activity.position(0)
            main.idleFor(Duration.ofMillis(350))
            assertEquals(manager.settings.value.sceneVolume * .5f * .4f, rain.gain, .001f)
            assertEquals(manager.settings.value.scoreVolume * .5f * .4f, song.gain, .001f)
            activity.position(500000)
            main.idleFor(Duration.ofMillis(250))
            assertEquals(manager.settings.value.sceneVolume * .5f * .4f, rain.gain, .001f)
            main.idleFor(Duration.ofSeconds(2))
            assertEquals(manager.settings.value.sceneVolume * .5f, rain.gain, .001f)
            manager.duck(0)
            await { !activity.enabled }
            assertEquals(2, opened.size)
            assertTrue(rain.playing && song.playing)
            owner.focus = false
            update(.6f)
            assertFalse(rain.playing)
            assertEquals(SceneMix(), manager.nowPlaying.value)
            owner.focus = true
            update(.7f)
            assertTrue(rain.playing)
            owner.ready = false
            update(.8f)
            assertFalse(rain.playing)
            owner.ready = true
            update(.9f)
            main.idleFor(Duration.ofSeconds(1))
            owner.buffering = true
            update(1f)
            main.idleFor(Duration.ofMillis(250))
            assertTrue(rain.playing)
            main.idleFor(Duration.ofSeconds(1))
            assertTrue(rain.closed)
            assertEquals(SceneMix(), manager.nowPlaying.value)
            owner.buffering = false
            update(.9f)
            assertEquals(SceneMix("rain", "tense"), manager.nowPlaying.value)
            manager.select(SoundPack.AMBIENCE, "")
            await { manager.nowPlaying.value == SceneMix("", "tense") }
            manager.select(SoundPack.EFFECTS, "auto")
            manager.duck(2)
            await { activity.enabled }
            manager.select(SoundPack.MUSIC, "")
            await { manager.nowPlaying.value == SceneMix() && !activity.enabled }
            assertTrue(manager.settings.value.effects)
            manager.duck(0)
            manager.select(SoundPack.EFFECTS, "")
            scenes.open(null)
            assertEquals(SceneMix(), manager.nowPlaying.value)
            assertTrue(opened.all { it.closed })
        } finally {
            scenes.close()
            player.release()
            scope.cancel()
            manager.select(SoundPack.AMBIENCE, "")
            manager.select(SoundPack.MUSIC, "")
        }
    }

    @Test
    fun separateTracksFadePauseResumeAndHandleDeletion() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val main = shadowOf(Looper.getMainLooper())
        val opened = mutableListOf<Loop>()
        fun layer() = SceneLayer(scope) { file, fail -> Loop(file, fail).also(opened::add) }
        val background = layer()
        val music = layer()
        val rain = File("rain")
        val score = File("tense")
        try {
            background.select(null, .2f)
            assertTrue(opened.isEmpty())
            background.select(rain, .2f)
            music.select(score, .1f)
            main.idleFor(Duration.ofMillis(450))
            val (a, b) = opened
            assertTrue(a.gain > 0 && a.gain < .2f)
            assertTrue(b.gain > 0 && b.gain < .1f)
            main.idleFor(Duration.ofSeconds(1))
            assertEquals(.2f, a.gain, .001f)
            assertEquals(.1f, b.gain, .001f)
            background.select(rain, .05f)
            assertEquals(.05f, a.gain, .001f)
            assertEquals(.1f, b.gain, .001f)
            background.pause()
            assertTrue(!a.playing && a.gain == 0f)
            background.select(rain, .15f)
            assertTrue(a.playing)
            assertEquals(2, opened.size)
            main.idleFor(Duration.ofSeconds(1))
            background.select(File("sea"), .15f)
            main.idleFor(Duration.ofMillis(160))
            assertTrue(a.gain > 0 && a.gain < .15f)
            background.select(rain, .15f)
            main.idleFor(Duration.ofSeconds(1))
            assertEquals(2, opened.size)
            background.refresh(null)
            music.refresh(score)
            assertTrue(a.closed)
            assertFalse(b.closed)
            assertTrue(music.playing)
            music.clear()
            assertTrue(b.closed)
        } finally {
            background.clear()
            music.clear()
            scope.cancel()
        }
    }

    @Test
    fun songRestartsBeforeTheTailEndsAndReleasesBothDecksOnStop() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val main = shadowOf(Looper.getMainLooper())
        val opened = mutableListOf<Loop>()
        val layer = MusicLayer(scope, {}) { file, fail -> Loop(file, fail).also(opened::add) }
        try {
            layer.select(File("calm"), .2f)
            main.idleFor(Duration.ofSeconds(1))
            opened.single().remaining = 1450
            main.idleFor(Duration.ofMillis(1200))
            val (first, second) = opened
            assertEquals(first.file, second.file)
            assertTrue(first.playing && second.playing && first.gain > 0 && second.gain > 0)
            assertEquals(.2f, first.gain + second.gain, .001f)
            main.idleFor(Duration.ofSeconds(2))
            assertTrue(first.closed)
            assertEquals(.2f, second.gain, .001f)
            layer.clear()
            assertTrue(second.closed)
            main.idleFor(Duration.ofSeconds(2))
            assertEquals(2, opened.size)
        } finally {
            layer.clear()
            scope.cancel()
        }
    }

    @Test
    fun musicCrossfadesWithBothDecodersAndDoesNotRestartOnEveryCue() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val main = shadowOf(Looper.getMainLooper())
        val opened = mutableListOf<Loop>()
        val layer = MusicLayer(scope, {}) { file, fail -> Loop(file, fail).also(opened::add) }
        try {
            layer.select(File("calm"), .1f)
            main.idleFor(Duration.ofSeconds(1))
            layer.select(File("tense"), .1f)
            main.idleFor(Duration.ofMillis(550))
            val (a, b) = opened
            assertTrue(a.playing && b.playing && a.gain > 0f && b.gain > 0f)
            assertEquals(.1f, a.gain + b.gain, .001f)
            layer.select(File("tense"), .2f)
            main.idleFor(Duration.ofSeconds(1))
            assertTrue(a.closed)
            assertEquals(2, opened.size)
            assertEquals(.2f, b.gain, .001f)
            layer.pause()
            assertFalse(b.playing)
            layer.select(File("tense"), .1f)
            assertTrue(b.playing)
        } finally {
            layer.clear()
            scope.cancel()
        }
        assertTrue(opened.all { it.closed })
    }

    @Test
    fun aBrokenAssetStaysSilentUntilItIsReplaced() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val main = shadowOf(Looper.getMainLooper())
        val opened = mutableListOf<Loop>()
        val layer =
            SceneLayer(scope) { file, fail ->
                if (file.name == "broken") error("Cannot open")
                Loop(file, fail).also(opened::add)
            }
        try {
            layer.select(File("broken"), 1f)
            assertFalse(layer.playing)
            val file = File("rain")
            layer.select(file, 1f)
            main.idle()
            opened.single().fail()
            assertTrue(opened.single().closed)
            assertFalse(layer.playing)
            layer.select(file, 1f)
            assertEquals(1, opened.size)
            layer.refresh(File("rain"))
            layer.select(file, 1f)
            main.idle()
            assertEquals(2, opened.size)
            opened.first().fail()
            assertFalse(opened.last().closed)
            assertTrue(layer.playing)
        } finally {
            layer.clear()
            scope.cancel()
        }
    }
}
