package cn.tingmo.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ActionPlayerTest {
    private class Clip(var gain: Float, val end: () -> Unit) : ActionClip {
        var closed = false

        override fun volume(level: Float) {
            gain = level
        }

        override fun close() {
            closed = true
        }
    }

    private var time = 0L
    private val opened = mutableListOf<Clip>()
    private val file = File("wx_draw_sword.mp3")
    private val player = ActionPlayer({ time }) { _, gain, end ->
        Clip(gain, end).also(opened::add)
    }

    @Test
    fun refreshingTheQueueOrResumingWithinOneLineDoesNotRepeatTheAction() {
        val sheet = SceneChapter()
        val cue = Cue(7, "长剑出鞘。")
        val first = ScenePosition(sheet, listOf(cue), 0, 0)
        val updated = listOf(Cue(6, "他站起身。"), cue.copy(duration = 900), Cue(8, "走吧。"))
        val rebuilt = ScenePosition(sheet, updated, 1, 0)
        player.play(first.action, file, .1f)
        time += 4_000
        player.play(rebuilt.action, file, .2f)
        assertEquals(.2f, opened.single().gain, .001f)
        player.stop()
        assertTrue(opened.single().closed)
        player.play(rebuilt.action, file, .3f)
        assertEquals(1, opened.size)
    }

    @Test
    fun distinctManualCuesCanPlayInsideTheAutomaticCooldown() {
        val point = ActionPoint(2, -1, 0)
        repeat(3) { index ->
            time += 450L
            repeat(2) { player.play(point.copy(step = index), file, .5f, manual = true) }
            assertEquals(index + 1, opened.size)
        }
        assertTrue(opened.dropLast(1).all { it.closed })
    }

    @Test
    fun rapidStepsAreSkippedWithoutDelayedPlaybackOrOverlappingDecoders() {
        val a = ActionPoint(9, 2, 0)
        val b = a.copy(step = 1)
        player.play(a, file, .2f)
        time += 250
        player.play(b, file, .2f)
        assertTrue(opened.single().closed)
        time += 2_000
        player.play(b, file, .2f)
        assertEquals(1, opened.size)
        player.play(a, file, .2f)
        assertEquals(2, opened.size)
        opened.first().end()
        assertFalse(opened.last().closed)
        opened.last().end()
        assertTrue(opened.last().closed)
        time += 2_000
        player.play(a, file, .2f)
        assertEquals(2, opened.size)
        player.play(a.copy(chapter = 10), file, .2f)
        assertEquals(3, opened.size)
    }

    @Test
    fun silentLinesMutedActionsAndDeletedAssetsNeverStackOrReplay() {
        val line = ActionPoint(7, 1, 0)
        player.play(line, file, .1f)
        player.play(line.copy(line = 2), null, .1f)
        assertTrue(opened.single().closed)
        time += 2_000
        val muted = line.copy(line = 3)
        player.play(muted, file, 0f)
        player.play(muted, file, .2f)
        player.play(line.copy(line = 4), file, Float.NaN)
        assertEquals(1, opened.size)
        player.play(line, file, .1f)
        player.play(line, null, .1f)
        assertTrue(opened.last().closed)
    }

    @Test
    fun failedOpenAndImmediateCompletionDoNotLeakOrRetry() {
        var opens = 0
        val actions = ActionPlayer({ time }) { _, gain, end ->
            opens++
            if (opens == 1) error("Unreadable clip")
            end()
            Clip(gain, end).also(opened::add)
        }
        val line = ActionPoint(1, 1, 0)
        actions.play(line, file, .2f)
        time += 2_000
        actions.play(line, file, .4f)
        assertEquals(1, opens)
        actions.play(line.copy(line = 2), file, .2f)
        assertTrue(opened.single().closed)
    }

    private fun withEffects(): SceneTimeline {
        val hash = "a".repeat(64)
        val timeline = SceneTimeline()
        timeline.useEffects(
            EffectLibrary.parse(
                "wx_draw_sword\t$hash\tshot\t拔剑\t拔出长剑\n" +
                    "nt_fire\t$hash\tloop\t篝火\t篝火噼啪\n"
            )
        )
        return timeline
    }

    @Test
    fun silenceBeforeAPartialQueueKeepsAmbienceWithoutPlayingAnUnrecordedAction() {
        val intro = Cue(1, "篝火噼啪，他拔出长剑。")
        val sheet = SceneChapter(prefix = listOf(intro))
        val settings = ImmersionSettings(effects = true)
        val queue = listOf(Cue(2, "他停下来。"))
        val timeline = withEffects()
        assertEquals(SceneMix("nt_fire"), sheet.at(timeline, queue, -1, 0, settings))
        assertEquals(SceneMix("nt_fire"), sheet.at(timeline, queue, 0, 0, settings))
    }

    @Test
    fun liveReadingUsesStepBoundariesAndQuietAmbienceIsIndependentOfHitVolume() {
        val timeline = withEffects()
        val a = "篝火噼啪。"
        val b = "他拔出长剑。"
        val end = a.length + b.length
        val steps =
            listOf(
                SpeechStep(a.length, SpokenSpan(9, 0, a.length)),
                SpeechStep(end, SpokenSpan(9, a.length, end)),
            )
        val source = SceneChapter(chunks = listOf(EngineChunk(a + b, steps)))
        val settings = ImmersionSettings(effects = true, effectsVolume = .32f)
        val first = ScenePosition(source, emptyList(), 0, 0)
        val second = ScenePosition(source, emptyList(), 0, 1)
        assertNotEquals(first.action, second.action)
        assertEquals(SceneMix("nt_fire"), source.at(timeline, emptyList(), 0, 0, settings))
        val next = source.at(timeline, emptyList(), 0, 1, settings)
        assertEquals(SceneMix("nt_fire", shot = "wx_draw_sword"), next)
        assertTrue(next.sceneEnabled(settings))
        assertFalse(next.sceneEnabled(ImmersionSettings(scene = "auto")))
        assertFalse(SceneMix("rain").sceneEnabled(settings))
        assertEquals(.07f, next.sceneGain(settings, .5f), .001f)
    }

    @Test fun seekingBackRearmsTheSameSoundEvenWithinTheCooldown() {
        val point = ActionPoint(3, -1, 5)
        assertEquals(.5f, ImmersionSettings().effectsVolume, .001f)
        repeat(5) {
            player.reset()
            time += 200
            player.play(point, file, .5f)
            player.play(point, file, .4f)
            assertEquals(it + 1, opened.size)
            assertTrue(opened.dropLast(1).all { clip -> clip.closed })
        }
    }
}
