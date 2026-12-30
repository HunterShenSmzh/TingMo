package cn.tingmo.app

import org.junit.Assert.*
import org.junit.Test

class SceneTimelineTest {
    private val both = ImmersionSettings("auto", "auto")
    private val timeline = SceneTimeline()

    @Test
    fun defaultIsOffAndFixedTracksIgnoreStory() {
        val lines = listOf(Cue(1, "雨夜里，众人屏住呼吸。"))
        assertFalse(ImmersionSettings().enabled)
        assertEquals(SceneMix(), timeline.at(lines, 0, ImmersionSettings()))
        assertEquals(
            SceneMix("sea", "tender"),
            timeline.at(lines, 0, ImmersionSettings("sea", "tender")),
        )
        assertEquals(SceneMix("rain", "tense"), timeline.at(lines, 0, both))
        assertEquals(SceneMix("", "tense"), timeline.at(lines, 0, both.copy(scene = "")))
        assertEquals(SceneMix(), timeline.at(lines, 1, both))
    }

    @Test
    fun directReadingMovesIndoorsAndBackAndDoesNotChangeOnDialogue() {
        val lines =
            listOf(
                Cue(1, "深夜下起了雨。"),
                Cue(2, "“我听见了海浪。”"),
                Cue(3, "雨停了。", "阿诚"),
                Cue(4, "她走进小屋。"),
                Cue(5, "雨声越来越大。"),
                Cue(6, "两人冲进了雨幕。"),
                Cue(7, "雨终于停了。"),
            )
        val expected = listOf("rain", "rain", "rain", "window_rain", "window_rain", "rain", "")
        for (i in listOf(6, 0, 3, 5, 1, 2, 4)) assertEquals(
            expected[i],
            timeline.at(lines, i, both).scene,
        )
    }

    @Test
    fun onlyCurrentNarrationTriggersAnEffect() {
        val lines =
            listOf(
                    "没有下雨。",
                    "如果下起了雨怎么办？",
                    "她想起了那年的海浪。",
                    "「林中鸟鸣。」",
                    "虫鸣阵阵。",
                    "虫鸣渐渐消失。",
                    "他们来到海边。",
                    "第二天。",
                    "他们走进森林。",
                    "狂风呼啸。",
                )
                .mapIndexed { i, s -> Cue(i, s) }
        assertEquals(
            listOf("", "", "", "", "night", "", "sea", "", "forest", "wind"),
            lines.indices.map { timeline.at(lines, it, both).scene },
        )
    }

    @Test
    fun automaticScoreCanEndIndependentlyAndCarryIntoNewChapter() {
        val lines = listOf("窗外下着雨，气氛骤然紧张。", "他松了一口气。", "两人紧紧相拥。").mapIndexed { i, s -> Cue(i, s) }
        assertEquals(SceneMix("window_rain", "tense"), timeline.at(lines, 0, both))
        assertEquals(SceneMix("window_rain", ""), timeline.at(lines, 1, both))
        assertEquals(SceneMix("window_rain", "tender"), timeline.at(lines, 2, both))
        timeline.carry(timeline.last())
        val next = listOf(Cue(4, "他打开信封。"), Cue(5, "静谧的清晨，雨停了。"))
        assertEquals(SceneMix("window_rain", "tender"), timeline.at(next, 0, both))
        assertEquals(SceneMix("", "calm"), timeline.at(next, 1, both))
        timeline.clear()
        assertEquals(SceneMix(), timeline.at(next, 0, both))
    }

    @Test
    fun sparseModelDirectionsOverrideLocalGuessesPerLayer() {
        val first = Cue(1, "海浪拍打着船舷。", hints = LineHints(scene = "rain", score = "tender"))
        val line = Cue(2, "海浪拍打着船舷，气氛骤然紧张。", hints = LineHints(keepScene = true))
        val exit = Cue(3, "雨夜。", hints = LineHints(scene = "none", score = "none"))
        assertEquals(SceneMix("rain", "tense"), timeline.at(listOf(first, line), 1, both))
        val fixed = line.copy(hints = LineHints(keepScore = true))
        assertEquals(SceneMix("sea", "tender"), timeline.at(listOf(first, fixed), 1, both))
        assertEquals(SceneMix(), timeline.at(listOf(first, line, exit), 2, both))
    }

    @Test
    fun growingLiveQueueAndReplacementBothInvalidateTheRightSuffix() {
        val initial = listOf(Cue(1, "大雨倾盆。"))
        assertEquals("rain", timeline.at(initial, 0, both).scene)
        val more = initial + Cue(2, "他没有说话。")
        assertEquals("rain", timeline.at(more, 1, both).scene)
        val replaced = listOf(initial[0].copy(hints = LineHints(scene = "forest")), more[1])
        assertEquals("forest", timeline.at(replaced, 1, both).scene)
        assertEquals(
            SceneMix(),
            timeline.at(
                listOf(Cue(1, "一", hints = LineHints(scene = "../a", score = "https://invalid"))),
                0,
                both,
            ),
        )
    }
}
