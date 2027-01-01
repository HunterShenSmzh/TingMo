package cn.tingmo.app

import org.junit.Assert.*
import org.junit.Test

class PacingTest {
    private val a = Cue(1, "下雨了。", duration = 2000, start = 0)
    private val b = Cue(2, "回家吧。", duration = 1600, start = 5)

    @Test
    fun inlineSoundPlaceholdersBelongToTheRightCueEvenInAPartialQueue() {
        val lines = listOf(a, a.copy(id = 7, text = "门响"), b.copy(id = 8, text = "轻笑。"))
        val plan = DirectorPlan(listOf(
            SoundEvent("shots", "laugh", 2, 0.0, 0, 0, 1),
            SoundEvent("stings", "door", 1, .5, 80, 0, 1),
            SoundEvent("music", "theme", 1, 0.0, 0, 0, 1),
            SoundEvent("beds", "wind", 1, 0.0, 0, 5000, 1),
            SoundEvent("shots", "missing", 1, 0.0, 0, 0, 1),
            SoundEvent("shots", "old", 5, 0.0, 0, 0, 1),
        ))
        val labels = plan.labels(lines) { it.takeUnless { it == "missing" } }
        val block = TranscriptBlock(3, lines.drop(1), labels)
        assertEquals("门响轻笑。", block.text)
        assertEquals(listOf(1 to "door", 2 to "laugh"), block.marks)
        assertEquals(listOf(3, 3, 3, 4, 4, 4, 4, 4), (0..7).map(block::indexAt))
        assertEquals(1, SoundLabel(.5, "响").anchor("门🎐响"))
        assertEquals(2, SoundLabel(.25, "响").anchor("门 响。"))
    }

    @Test
    fun sliderMeasuresRealTimeAndLeavesContinuationsIntact() {
        assertTrue(Pacing.canShorten(400, 2f, true))
        assertTrue(Pacing.canShorten(1000, 1f, true))
        assertFalse(Pacing.canShorten(550, 2f, false))
        assertFalse(Pacing.canShorten(1000, 2f, true))
        val pair = listOf(a, b)
        val edges = listOf(Edges(15, 60), Edges(40, 10))
        for (speed in listOf(.75f, 1f, 1.5f, 2f)) {
            val start = Pacing.times(pair, edges, 2, 400, speed, true)[1]
            assertEquals(400.0, (start - a.duration + 100) / speed.toDouble(), .01)
        }
        assertEquals(2000L, Pacing.times(pair, edges, 2, 0, 2f)[1])
        assertEquals(2000L, Pacing.times(pair, edges, 3, 25, 2f)[1])
        assertEquals(0L, Pacing.minimumPadding(a.copy(text = "没有说完的"), b, null, null, 800, 2f, true))
        assertEquals(0L, Pacing.minimumPadding(a.copy(pause = 5), b, null, null, 800, 2f, true))
        val extra = Pacing.minimumPadding(a.copy(mood = 3), b.copy(mood = 2), edges[0], edges[1], 400, 2f, true)
        assertEquals(400.0, 60 / 1.88 + (extra + 40) / 2.1, .5)
    }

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
    fun keepAnInlineTermTogetherEvenWhenThePrecedingTakeIsAlmostFull() {
        val header = Cue(1, "序".repeat(150), start = 0)
        val left = Cue(2, "他走到", start = 151)
        val term = Cue(3, "「白塔」", start = 154)
        val right = Cue(4, "的入口旁。", start = 158)
        val lines = listOf(header, left, term, right)
        val voices = mapOf(NARRATOR to "v")
        val plan = Takes.plan(lines, voices, Options())
        assertEquals(listOf(listOf(1), listOf(2, 3, 4)), plan.map { t -> t.cues.map { it.id } })
        val joined = plan.last()
        assertEquals("他走到白塔的入口旁。", joined.request.body.getString("input"))
        assertEquals(listOf(3, 2, 4), joined.weights)
        assertEquals(3, joined.hashes.distinct().size)
        assertEquals(4, Takes.plan(lines, voices, Options(merge = false)).size)
        val blocks = transcriptBlocks(lines)
        assertEquals(2, blocks.size)
        assertEquals("他走到「白塔」的入口旁。", blocks.last().text)
        assertEquals(listOf(1, 2, 2, 3, 3), listOf(0, 3, 6, 7, 12).map(blocks.last()::indexAt))
    }

    @Test
    fun inlineSpeechStopsAtEditsAndBreaksAndKeepsPunctuationAndSentenceLimits() {
        val one = Cue(1, "他说", start = 0)
        val two = Cue(2, "「再见」", start = 2)
        assertTrue(Pacing.continues(one, two))
        for (other in
            listOf(
                two.copy(id = 3),
                two.copy(start = 3),
                two.copy(role = "甲"),
                two.copy(mood = 1),
                two.copy(lang = "English"),
                two.copy(clip = SILENT_CLIP),
            )) {
            assertFalse(Pacing.continues(one, other))
        }
        assertFalse(Pacing.continues(one.copy(text = "说："), two))
        assertFalse(Pacing.continues(one.copy(speech = "他说完了。"), two))
        assertFalse(Pacing.continues(one.copy(pause = 5), two))
        val voices = mapOf(NARRATOR to "v")
        val paused = Takes.plan(listOf(one.copy(pause = 5), two), voices, Options())
        assertEquals("他说[pause 0.5s]再见", paused.single().request.body.getString("input"))
        val more = (3..6).map { Cue(it, "停。", start = 10 + it * 2) }
        val combined = Takes.plan(listOf(one, two) + more, voices, Options())
        assertEquals(
            "他说再见[pause 0.3s]停。[pause 0.3s]停。",
            combined.first().request.body.getString("input"),
        )
        assertEquals(2, combined.size)
    }

    @Test
    fun inlineCutsStayNearTheWordAndPreserveEverySample() {
        val data = ByteArray(32000) { if (it / 2 in 4800..6000 || it % 2 == 0) 0 else 10 }
        val audio = Pcm(16000, data, 0)
        val clips = audio.split(listOf(2, 1, 7)) { true }
        assertTrue(clips.first().ms in 170..230)
        assertTrue(clips[1].ms >= 80)
        assertArrayEquals(data, clips.fold(byteArrayOf()) { before, clip -> before + clip.bytes })
    }

    @Test
    fun designUsesAttributesAndOmitsNames() {
        val prompt = Actor("某甲", "male", "middle", "低沉温和").designPrompt()
        assertTrue("男声" in prompt && "中年" in prompt && "低沉温和" in prompt)
        assertFalse("某甲" in prompt)
        assertTrue("旁白" in Actor(NARRATOR).designPrompt())
    }
}
