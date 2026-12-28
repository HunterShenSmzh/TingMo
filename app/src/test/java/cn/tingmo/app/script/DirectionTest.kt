package cn.tingmo.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DirectionTest {
    private val actor = Actor("林夏", "female", "adult", "沉稳", listOf("小夏"), "keep", true)

    @Test
    fun designUsesSceneForCharacterButNotForMandarinReferenceAudio() {
        val line = "「……那天，你为什么不告诉我呢……？」"
        val scene = listOf(Cue(1, "林夏有些犹豫。"), Cue(2, line, actor.name))
        val ctx = VoiceDirector.context(actor, scene)
        assertEquals(listOf(line), ctx.examples)
        assertTrue("林夏有些犹豫" in ctx.excerpts.single())
        assertEquals(VoiceDirector.sample(false), ctx.sample())
        assertFalse("……" in ctx.sample())
        assertNotEquals(ctx.sample(), VoiceDirector.context(Actor(NARRATOR), scene).sample())
        assertTrue(ctx.sample().length in 1..VoiceDirector.SAMPLE_LIMIT)
        val req =
            VoiceDirector.request(
                listOf(ctx),
                emptyList(),
                Options(casting = VoicePolicy(direction = "配角用四川口音")),
            )
        val messages = req.getJSONArray("messages")
        assertTrue("标准普通话" in messages.getJSONObject(0).getString("content"))
        val data = JSONObject(messages.getJSONObject(1).getString("content"))
        assertEquals("配角用四川口音", data.getString("preference"))
        assertEquals("中文", data.getJSONArray("roles").getJSONObject(0).getString("language"))
    }

    @Test
    fun otherLanguagesUseTheDominantSpokenLanguage() {
        val first = Cue(1, "“Wait.”", actor.name, lang = "English")
        val second = Cue(2, "“I was waiting by the door for you.”", actor.name, lang = "English")
        val context =
            VoiceDirector.context(actor, listOf(first, second, Cue(3, "“怎么了？”", actor.name)))
        assertEquals("English", context.language)
        assertEquals(stockVoiceSample("English"), context.sample())
        assertEquals(context.sample(), VoiceDirector.context(actor, listOf(first)).sample())
        val translated = VoiceDirector.context(actor, listOf(first.copy(text = "私有原文")))
        assertEquals(context.sample(), translated.sample())
        assertTrue(translated.sample().none { it in '\u4e00'..'\u9fff' })
        assertEquals(languages.size, languages.map { stockVoiceSample(it) }.distinct().size)
        assertTrue(languages.all { stockVoiceSample(it).length in 1..VoiceDirector.SAMPLE_LIMIT })
    }

    private fun returned(mark: String, extra: String = "") = """{"last":2,"r":[],"m":$mark$extra}"""

    @Test
    fun silentReactionCannotStealNarration() {
        val raw = "女人推门，走了进来。\n「……！」\n「你在等我吗？」"
        val units = Script.segments(raw)
        assertEquals(listOf("女人推门，走了进来。", "「你在等我吗？」"), units.map { it.text })
        assertEquals(listOf(false, true), units.map { it.quoted })
        assertEquals(raw.indexOf("「你"), units.last().start)
        val reply = returned("""[[1,"小夏",6,0,0],[2,"林夏",9,0,0]]""")
        val lines = Script.decode(reply, units, listOf(actor), Options()).lines
        assertEquals(NARRATOR, lines[0].role)
        assertEquals(4, lines[0].pause)
        assertEquals("女人推门，走了进来。[pause 0.4s]", MossSpeech.input(lines.first(), Options()))
        assertEquals("林夏", lines[1].role)
        assertEquals(
            "林夏",
            Script.decode(reply, units, listOf(actor), Options(freeDialogue = true))
                .lines
                .first()
                .role,
        )
        assertTrue(Script.segments("「……！」").isEmpty())
        val nested = Script.segments("他问：“你读过『月』吗？”她点头。")
        assertEquals(listOf(false, true, false), nested.map { it.quoted })
        assertEquals("“你读过『月』吗？”", nested[1].text)
    }

    @Test
    fun optionalDirectionsAreLocalAndBounded() {
        val src = "单于回头，说了几句话。\n“单于？”"
        val units = Script.segments(src)
        val reply =
            returned(
                """[[2,"林夏",9,0,0]]""",
                ""","p":[[1,5,5],[1,3,9],[1,33,4],[4,2,3]],"d":[[1,"单于","chan2 yu2"],[1,"单","伪造"],[2,"其他","qi2 ta1"]],"s":"到了门前""""
                    .trim(),
            )
        val page = Script.decode(reply, units, listOf(actor), Options())
        assertEquals("到了门前", page.summary)
        val first = page.lines.first()
        assertEquals(1, first.hints.pauses.size)
        assertEquals(1, first.hints.readings.size)
        assertEquals(LineHints.read(first.hints.encode()), first.hints)
        assertEquals("chan2 yu2 回头，[pause 0.5s]说了几句话。", MossSpeech.input(first, Options()))
        assertEquals("单于？", MossSpeech.input(page.lines[1], Options()))
        assertTrue(MossSpeech.input(first, Options(dict = "单于=dan1 yu2")).startsWith("dan1 yu2"))
        assertEquals("自己的稿子", MossSpeech.input(first.copy(speech = "自己的稿子"), Options()))
        assertEquals(src.substringBefore('\n'), first.text)
        val off =
            Script.decode(
                reply,
                units,
                listOf(actor),
                Options(rhythm = false, pronunciation = false),
            )
        assertEquals(LineHints(), off.lines[0].hints)
    }

    @Test
    fun startWithDefaultsAndExpandAdjacentSlotsOnlyOnce() {
        val cfg = Options()
        val body = JSONObject(cfg.provider.preview(""))
        assertEquals("示例音色", body.getString("voice_id"))
        assertEquals("我们走吧。[pause 0.3s]", body.getString("input"))
        val template = JSONObject(MossSpeech.DEFAULT).put("label", "{{role}}{{mood}}").toString()
        val cue = Cue(1, "{{role}}[pause 3s]继续。", "林夏", 8, pause = 4)
        val out = cfg.provider.render(cue, "v", cfg.copy(template = template)).body
        assertEquals("林夏温柔", out.getString("label"))
        assertEquals("{{role}}继续。[pause 0.4s]", out.getString("input"))
        assertThrows(IllegalArgumentException::class.java) {
            cfg.provider.preview(template.replace("{{role}}", "{{role}"))
        }
    }

    @Test
    fun safeTemplateAndCache() {
        val cue = Cue(1, "他说：\"{{mood}}\"\\原文\n第二行。", "林夏", 8)
        val fixed = MossSpeech.render(cue, "v", Options())
        assertEquals("他说：{{mood}}\\原文\n第二行。", fixed.body.getString("input"))
        assertEquals(fixed.cacheKey, MossSpeech.render(cue.copy(mood = 1), "v", Options()).cacheKey)
        val custom =
            JSONObject(MossSpeech.DEFAULT)
                .put(
                    "aigc_metadata",
                    JSONObject().put("enabled", true).put("propagate_id", "{{role}}-{{mood}}"),
                )
                .toString()
        val r = MossSpeech.render(cue, "v", Options(template = custom))
        assertEquals("林夏-温柔", r.body.getJSONObject("aigc_metadata").getString("propagate_id"))
        assertTrue(r.body.getJSONObject("aigc_metadata").getBoolean("enabled"))
        assertNotEquals(r.cacheKey, fixed.cacheKey)
        assertEquals(
            "Spanish (Spain)",
            MossSpeech.render(cue.copy(lang = "Spanish"), "v", Options())
                .body
                .getString("language"),
        )
        for (bad in
            listOf(
                "invalid",
                "{}",
                MossSpeech.DEFAULT + " {}",
                custom.replace("{{role}}", "{{key}}"),
                custom.replace("mp3", "wav"),
                custom.replace("{{input}}", "fixed"),
                JSONObject(custom).put("stream", true).toString(),
                JSONObject(custom).put("webhook_url", "https://example.invalid").toString(),
            )) {
            assertThrows(IllegalArgumentException::class.java) { MossSpeech.preview(bad) }
        }
    }

    @Test
    fun aliasesPreserveLockedProfiles() {
        val survey =
            ChapterDirector.survey(
                """{"s":"林夏跟小周说话","r":[["小夏","male","elder","高亢",["小林"]],["周明","male","adult","沉稳",["小周"]]]}""",
                listOf(actor),
            )
        val updated = survey.actors.single { it.name == actor.name }
        assertEquals(actor.copy(aliases = listOf("小夏", "小林")), updated)
        val unit = Script.segments("“现在。”")
        val page =
            Script.decode(
                """{"last":1,"r":[],"m":[[1,"小林",0,0,0]]}""",
                unit,
                survey.actors,
                Options(),
            )
        assertEquals("林夏", page.lines.single().role)
        val conflict =
            ChapterDirector.survey(
                """{"s":"两人","r":[["陈明","male","adult","",["林夏","周明"]]]}""",
                survey.actors,
            )
        assertTrue(conflict.actors.single { it.name == "陈明" }.aliases.isEmpty())
    }
}
