package cn.tingmo.app

import org.junit.Assert.*
import org.junit.Test

class PacingTest {
    private val a = Cue(1, "下雨了。", duration = 2000, start = 0)
    private val b = Cue(2, "回家吧。", duration = 1600, start = 5)

    @Test
    fun naturalJoinsRespectSource() {
        val silent = Edges(250, 300)
        val tight = Edges(10, 15)
        assertEquals(0L, Pacing.padding(a, b, silent, silent, 2))
        assertEquals(395L, Pacing.padding(a, b, tight, tight, 2))
        assertEquals(455L, Pacing.padding(a, b.copy(role = "来人"), tight, tight, 2))
        assertEquals(0L, Pacing.padding(a.copy(pause = 4), b, tight, tight, 2))
        assertEquals(0L, Pacing.padding(a, b, tight, tight, 0))
        assertEquals(0L, Pacing.padding(a.copy(text = "还没说完"), b.copy(start = 4), tight, tight, 2))
        assertEquals(135L, Pacing.padding(a.copy(text = "下雨了，"), b, tight, tight, 2))
        assertEquals(235L, Pacing.padding(a.copy(text = "他说："), b, tight, tight, 2))
        assertTrue(Pacing.padding(a, b, tight, tight, 3) > Pacing.padding(a, b, tight, tight, 1))
        assertEquals(listOf(0L, 2000L), Pacing.times(listOf(a), listOf(tight), 2))
    }

    @Test
    fun mergeDefaultAndBoundaryRules() {
        val cfg = Options()
        assertTrue(cfg.merge)
        val voices = mapOf(NARRATOR to "n", "甲" to "v")
        assertEquals(1, Takes.plan(listOf(a, b), voices, cfg).size)
        assertEquals(2, Takes.plan(listOf(a, b), voices, cfg.copy(merge = false)).size)
        for (next in
            listOf(
                b.copy(role = "甲"),
                b.copy(mood = 1),
                b.copy(lang = "English"),
                b.copy(id = 4),
            )) assertEquals(2, Takes.plan(listOf(a, next), voices, cfg).size)
        assertEquals(
            "下雨了。[pause 0.5s]回家吧。",
            Takes.plan(listOf(a.copy(pause = 5), b), voices, cfg)
                .single()
                .request
                .body
                .getString("input"),
        )
    }

    @Test
    fun designUsesAttributesAndOmitsNames() {
        val prompt = Actor("某甲", "male", "middle", "低沉温和").designPrompt()
        assertTrue("男声" in prompt && "中年" in prompt && "低沉温和" in prompt)
        assertFalse("某甲" in prompt)
        assertTrue("旁白" in Actor(NARRATOR).designPrompt())
    }
}
