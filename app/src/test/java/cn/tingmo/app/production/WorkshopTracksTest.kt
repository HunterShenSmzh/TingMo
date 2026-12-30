package cn.tingmo.app

import org.junit.Assert.*
import org.junit.Test

class WorkshopTracksTest {
    private val music = SoundEvent("music", "calm", 0, 0.0, 0, 0, 2)
    private val rain = SoundEvent("beds", "rain", 1, 0.0, 0, 85000, 3)
    private val draw = SoundEvent("shots", "wx_draw", 1, .25, 100, 0, 1)
    private val accent = SoundEvent("stings", "mx_drum", 1, .75, -200, 0, 2)
    private val lines = listOf(Cue(1, "风起。", duration = 2000), Cue(2, "他拔出剑。", duration = 4000))

    @Test
    fun insertingAndMovingOneSoundPreservesTheOtherLanes() {
        val before = listOf(music, rain, accent)
        val withAction = replaceSound(before, null, draw)
        assertEquals(listOf(music, rain, draw, accent), withAction.events)
        assertEquals(listOf(music, rain, accent), before)
        val moved = draw.copy(line = 0, fraction = .5, depth = 3)
        val edited = replaceSound(withAction.events, draw, moved)
        assertEquals(listOf(music, moved, rain, accent), edited.events)
        val timeline = DirectorTimeline(edited, lines)
        val enabled = ImmersionSettings("auto", "auto", effects = true)
        assertEquals("", timeline.at(0, 1050, enabled).shot)
        assertEquals(draw.id, timeline.at(0, 1100, enabled).shot)
        assertEquals(moved.level, timeline.at(0, 1100, enabled).shotLevel, .001f)
        val mix = timeline.at(1, 2800, enabled)
        assertEquals(music.id, mix.score)
        assertEquals(rain.id, mix.scene)
        assertEquals(accent.id, mix.shot)
    }

    @Test
    fun removingTheLastEventLeavesAValidEmptyPlan() {
        val empty = replaceSound(listOf(rain), rain, null)
        val restored = DirectorPlan.decode(empty.encode("chapter"), "chapter")
        assertTrue(checkNotNull(restored).events.isEmpty())
        assertEquals(listOf(draw), replaceSound(empty.events, null, draw).events)
    }

    @Test
    fun staleSelectionCannotReplaceAnotherEvent() {
        val restored = listOf(draw.copy(depth = 2))
        assertThrows(IllegalStateException::class.java) { replaceSound(restored, draw, accent) }
        assertEquals(2, restored.single().depth)
    }
}
