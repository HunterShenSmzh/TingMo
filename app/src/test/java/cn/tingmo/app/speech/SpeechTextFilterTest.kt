package cn.tingmo.app

import org.junit.Assert.*
import org.junit.Test

class SpeechTextFilterTest {
    private val cfg = Options()

    @Test
    fun outerStopsBelongToDialogueAndNeverLeakToFollowingNarration() {
        for ((source, audio) in
            listOf(
                "「你好」。" to "你好。",
                "「你好。」。" to "你好。",
                "“早上好！”。" to "早上好！",
                "「早安」  。" to "早安。",
                "『慢点』，" to "慢点，",
                "「他叫『小明』。」" to "他叫小明。",
                "\"Hello\"." to "Hello.",
            )) {
            val body = source + "他点头。"
            val units = Script.segments(body)
            assertEquals(listOf(source, "他点头。"), units.map { it.text })
            assertEquals(listOf(true, false), units.map { it.quoted })
            assertEquals(source.length, units.last().start)
            val cue = Cue(1, source)
            assertEquals(audio, MossSpeech.input(cue, cfg))
            assertEquals(audio, HubSpeech.input(cue, cfg))
            assertEquals(source, cue.text)
        }
        val group = Script.segments("这叫「潮汐」。「走吧」。下雨了。")
        assertEquals(listOf(false, false, true, false), group.map { it.quoted })
        assertTrue(group[1].term)
        assertFalse(group[2].term)
        assertEquals("原文。", MossSpeech.input(Cue(1, "。原文。"), cfg))
    }

    @Test
    fun cleanRequestsKeepPausesPronunciationAndBillingAligned() {
        val source = "「（小声）单于，走吧！」。"
        val cue =
            Cue(
                1,
                source,
                hints =
                    LineHints(listOf((source.indexOf('，') + 1) to 4), listOf("单于" to "chan2 yu2")),
            )
        val moss = MossSpeech.render(cue, "v", cfg)
        val line = "小声 chan2 yu2，[pause 0.4s]走吧！"
        assertEquals(line, moss.body.getString("input"))
        assertEquals(line.length, moss.characters)
        val breeze = HubSpeech.render(cue, "compare", cfg)
        assertEquals("小声单于，走吧！", breeze.body.getString("text"))
        assertEquals(8, breeze.characters)
        assertEquals(listOf(5 to 4), breeze.pauses)
        assertTrue("chan2 yu2" in breeze.body.getJSONObject("options").getString("instruction"))
        val manual = cue.copy(speech = "“I’m fine.”")
        assertEquals("I’m fine.", MossSpeech.input(manual, cfg))
        assertEquals("I’m fine.", HubSpeech.input(manual, cfg))
        val merged =
            Takes.plan(listOf(Cue(1, "「走」！"), Cue(2, "“好。”。")), mapOf(NARRATOR to "v"), cfg)
        assertEquals("走！[pause 0.3s]好。", merged.single().request.body.getString("input"))
    }

    @Test
    fun paragraphBoundariesAndHardCutsKeepOriginalOffsets() {
        val body = "「晚安」。\n她看着窗外。\n" + "甲".repeat(180) + "。" + "乙".repeat(20)
        val units = Script.segments(body)
        assertEquals("「晚安」。", units.first().text)
        assertEquals("她看着窗外。", units[1].text)
        assertTrue(units[2].text.endsWith("。"))
        assertTrue(units[3].text.startsWith("乙"))
        for (u in units) assertEquals(u.text, body.substring(u.start, u.start + u.text.length))
        val filtered = Filtered(body, IntArray(body.length + 1) { it })
        val chunks = filtered.chunks(3, 40)
        assertTrue(chunks.all { !it.text.startsWith("。") && it.text.length <= 40 })
        assertEquals(
            body.spokenText().text.replace("\n", ""),
            chunks.joinToString("") { it.text }.replace("\n", ""),
        )
        assertEquals(
            listOf("我听见", "「嗯——」", "了一声。"),
            Script.segments("我听见「嗯——」了一声。").map { it.text },
        )
    }
}
