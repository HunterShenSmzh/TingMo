package cn.tingmo.app

import org.junit.Assert.*
import org.junit.Test

class SoundDirectorTest {
    private val hash = "f".repeat(64)
    private val fx = EffectLibrary.parse(
        "md_door\t$hash\tshot\t敲门\t他敲门\n" +
            "nt_city\t$hash\tloop\t市集\t置身闹市\n" +
            "mx_drum\t$hash\tsting\t闷鼓三击\t气氛紧张\n"
    )
    private val songs = ScoreLibrary.parse("bg_depths\t$hash\t深井\t悬疑\t28\n")
    private val library = DirectorLibrary(songs, fx, true)
    private val script = listOf(Cue(5, "侍卫敲门", duration = 8000), Cue(6, "谁？", "店主", duration = 8000))
    private val settings = ImmersionSettings("auto", "auto", effects = true, directed = true)
    private val answer = """
        {"music":[{"p":1,"a":"","name":"深井","dt":0,"sec":10,"z":2}],
        "shots":[{"p":1,"a":"敲门","name":"敲门","dt":0,"z":3}],
        "beds":[{"p":1,"a":"","name":"市集","dt":0,"sec":6,"z":3}],
        "stings":[{"p":2,"a":"","name":"闷鼓三击","dt":0.2,"z":2}]}
    """.trimIndent()

    @Test fun numbersDisambiguateEffectsAndCannotCrossTracks() {
        val fx = EffectLibrary.parse(
            "dx_rip_space\t$hash\tshot\t空间撕裂\t撕开空间\n" +
                "sx_rift_tear\t$hash\tshot\t空间撕裂\t空间出现裂缝\n"
        )
        val lines = listOf(Cue(1, "她撕开空间，另一处空间出现裂缝。", "方清"))
        val memory = SoundMemory("bg_depths", "unavailable", mapOf("方清" to "bg_depths"),
            listOf("dx_rip_space", "unavailable"))
        val palette = DirectorLibrary(songs, fx, false).prepare(lines, memory)
        val message = palette.request(FLASH, "编排", lines).getJSONArray("messages")
            .getJSONObject(1).getString("content")
        val sent = org.json.JSONObject(message)
        val candidates = sent.getString("shots").split('|')
        assertEquals(2, candidates.size)
        val left = candidates.single { "撕开空间" in it }.substringBefore(' ')
        val right = candidates.single { "空间出现裂缝" in it }.substringBefore(' ')
        assertNotEquals(left, right)
        assertFalse(message.contains("unavailable") || message.contains("dx_rip_space"))
        assertEquals(1, sent.getJSONObject("前情参考").getJSONObject("角色配乐参考").getInt("方清"))
        val result = palette.parse("""{"music":[],"beds":[],"shots":[
            {"p":1,"a":"","id":$left},{"p":1,"a":"出现","id":$right},
            {"p":1,"a":"","id":1},{"p":1,"a":"","id":901},{"p":1,"a":"","name":"空间撕裂"}]}""", lines)
        assertEquals(listOf("dx_rip_space","sx_rift_tear"), result.events.map { it.id })
    }

    @Test fun localExpandedAmbienceAndEmotionalPhrasesRespectContext() {
        val timeline = SceneTimeline()
        timeline.useEffects(EffectLibrary.parse("em_mirror\t$hash\tsting\t镜影\t镜子里竟没有"))
        fun select(text: String) = timeline.at(listOf(Cue(1, text)), 0, settings)
        assertEquals("", select("远处雷声隆隆。").scene)
        timeline.expandedAmbience = true
        assertEquals("env_thunder", select("远处雷声隆隆。").scene)
        assertEquals("em_mirror", select("镜子里竟没有他的影子。").shot)
        assertEquals("", select("如果镜子里竟没有他的影子呢？").shot)
        assertEquals("", select("仿佛远处雷声隆隆。").scene)
    }

    @Test fun independentRequestHasThinkingAndFilteredDictionaries() {
        val request = library.request(FLASH, "只编排音轨", script)
        assertEquals("enabled", request.getJSONObject("thinking").getString("type"))
        assertEquals("json_object", request.getJSONObject("response_format").getString("type"))
        val text = request.getJSONArray("messages").getJSONObject(1).getString("content")
        assertTrue(text.contains("店主") && text.contains("闷鼓三击") && text.contains("深井"))
        assertFalse(text.contains(hash))
        assertFalse(settings.sceneHints || settings.scoreHints)
        assertFalse(ImmersionSettings().arrange)
        assertTrue(settings.arrange)
        assertFalse(settings.copy(pureVoice = true).arrange)
        assertFalse(settings.copy(effects = false, score = "calm", scene = "night").arrange)
    }

    @Test fun soundRequestsUseTheSelectedChatAdapterAndItsLimits() {
        val api = ApiAccess("http://127.0.0.1:8090/v1", "fixture")
        val configs = listOf(
            Options(textApi = TextApi.DEEPSEEK, llm = "fixture"),
            Options(textApi = TextApi.MIMO, mimo = MiMoSettings(key = "fixture")),
            Options(textApi = TextApi.OPENAI,
                openAi = ChatEndpoint(api, "local-reader", modernLimit = true, limit = "4096")),
            Options(textApi = TextApi.ANTHROPIC,
                anthropic = ChatEndpoint(api.copy(auth = "x-api-key"), "messages-model", limit = "2048")),
        )
        assertEquals(TextApi.entries.toSet(), configs.map { it.textApi }.toSet())
        for (cfg in configs) {
            assertTrue(cfg.llmReady)
            val request = library.request(cfg, "独立编排", script)
            val native = cfg.textApi == TextApi.DEEPSEEK
            val body = if (native) request else ChatCompatibility.body(request, cfg.textApi, cfg.chat)
            assertEquals(if (native) cfg.model else cfg.chat.model, body.getString("model"))
            assertFalse(body.toString().contains("fixture"))
            when (cfg.textApi) {
                TextApi.DEEPSEEK, TextApi.MIMO ->
                    assertEquals("enabled", body.getJSONObject("thinking").getString("type"))
                TextApi.OPENAI -> {
                    assertEquals(4096, body.getInt("max_completion_tokens"))
                    assertFalse(body.has("thinking"))
                }
                TextApi.ANTHROPIC -> {
                    assertEquals(2048, body.getInt("max_tokens"))
                    assertEquals("独立编排", body.getString("system"))
                    assertEquals("user", body.getJSONArray("messages").getJSONObject(0).getString("role"))
                    assertFalse(body.has("response_format"))
                }
            }
        }
    }

    @Test fun editValidationRejectsMissingAssetsStaleAnchorsAndCollisions() {
        val hit = SoundEvent("shots", "md_door", 1, .3, 200L, 0L, 2)
        val bed = SoundEvent("beds", "nt_city", 1, .3, 200L, 9000L, 3)
        val edits = DirectorPlan(listOf(hit,bed))
        assertEquals(edits.events, edits.validated(script,library).events)
        for (bad in listOf(hit, hit.copy(id = "not-installed"), hit.copy(line = script.size),
            hit.copy(depth = 0), hit.copy(fraction = Double.NaN), hit.copy(offset = -1501),
            bed.copy(span = 3600001))) {
            assertTrue(runCatching { DirectorPlan(listOf(hit,bad)).validated(script,library) }.isFailure)
        }
        assertTrue(DirectorPlan(emptyList()).validated(script, library).events.isEmpty())
    }

    @Test fun partialQueuesRetakesAndSeekingUseCurrentCueLengths() {
        val plan = library.parse(answer, script)
        val timeline = DirectorTimeline(plan, script)
        assertEquals("nt_city", timeline.at(0, 3000, settings).scene)
        assertEquals("md_door", timeline.at(0, 4150, settings).shot)
        assertEquals("", timeline.at(0, 5000, settings).shot)
        assertEquals("mx_drum", timeline.at(1, 900, settings).shot)
        assertEquals("bg_depths", timeline.at(1, 900, settings).score)
        assertEquals("bg_depths", timeline.at(1, 2000, settings).score)
        assertEquals("md_door", timeline.at(0, 0, settings).upcoming)
        assertEquals("md_door", timeline.at(0, 4000, settings).shot)
        val retake = DirectorTimeline(plan, listOf(script.first().copy(duration = 10000)))
        assertEquals("", retake.at(0, 4100, settings).shot)
        assertEquals("md_door", retake.at(0, 5000, settings).shot)
    }

    @Test fun aPauseBetweenFilesDoesNotConsumeTheNextLinesOpeningSound() {
        val plan = DirectorPlan(listOf(SoundEvent("shots", "md_door", 1, 0.0, -200, 0, 1)))
        val timeline = DirectorTimeline(plan, script)
        val gap = timeline.at(0, script.first().duration, settings)
        assertEquals("", gap.shot)
        assertEquals("md_door", gap.upcoming)
        assertEquals("md_door", timeline.at(1, 0, settings).shot)
    }

    @Test fun replaySkipsEarlierHitsButKeepsTheSceneAndTheTargetLinesOpeningHit() {
        val bed = SoundEvent("beds", "nt_city", 0, 0.0, 0, 12000, 2)
        val score = SoundEvent("music", "bg_depths", 0, 0.0, 0, 0, 2)
        val door = SoundEvent("shots", "md_door", 0, .95, 0, 0, 1)
        val drum = SoundEvent("stings", "mx_drum", 1, 0.0, 1200, 0, 1)
        val timeline = DirectorTimeline(DirectorPlan(listOf(bed, score, door, drum)), script)
        // A normal poll can catch the previous sound 400 ms late. A seek must not.
        assertEquals("md_door", timeline.at(1, 0, settings).shot)
        for (ms in listOf(0L, 150L, 300L)) {
            val replay = timeline.at(1, ms, settings, firstLine = 1)
            assertEquals("", replay.shot)
            assertEquals("mx_drum", replay.upcoming)
            assertEquals("nt_city", replay.scene)
            assertEquals("bg_depths", replay.score)
        }
        assertEquals("mx_drum", timeline.at(1, 1200, settings, firstLine = 1).shot)
        val opening = DirectorTimeline(DirectorPlan(listOf(door, drum.copy(offset = -200))), script)
        assertEquals("", opening.at(0, 8000, settings, firstLine = 1).shot)
        assertEquals("mx_drum", opening.at(1, 0, settings, firstLine = 1).shot)
    }

    @Test fun mixControlsOverrideAutomationWithoutRewritingPlan() {
        val plan = library.parse(answer, script)
        val timeline = DirectorTimeline(plan, script)
        val dry = settings.copy(pureVoice = true)
        assertEquals(SceneMix(), timeline.at(0, 4000, dry))
        val quiet = timeline.at(0, 4000, settings.copy(effects = false))
        assertEquals("", quiet.shot)
        assertEquals("", quiet.scene)
        assertEquals("bg_depths", quiet.score)
        val withoutActions = timeline.at(0, 4000, settings.copy(effects = false, mixAmbience = true))
        assertEquals("nt_city", withoutActions.scene)
        assertEquals("", withoutActions.shot)
        val withoutAmbience = timeline.at(0, 4000, settings.copy(mixAmbience = false))
        assertEquals("md_door", withoutAmbience.shot)
        assertEquals("", withoutAmbience.scene)
        val fixed = timeline.at(0, 4000, settings.copy(score = "calm", scene = "sea"))
        assertEquals("sea", fixed.scene)
        assertEquals("calm", fixed.score)
        assertEquals("md_door", fixed.shot)
        assertEquals("", timeline.at(0, 4000, settings.copy(score = "")).score)
        val cached = plan.encode("v1")
        assertFalse(cached.contains("敲门") || cached.contains("店主"))
        assertNull(DirectorPlan.decode(cached, "changed"))
        assertEquals(plan.events, DirectorPlan.decode(cached, "v1")!!.events)
    }

    @Test fun badAnchorsTracksAndIdsAreDiscarded() {
        val invalid = answer.replace("侍卫", "别处")
            .replace("\"a\":\"敲门\"", "\"a\":\"天亮\"")
            .replace("\"name\":\"市集\"", "\"name\":\"敲门\"")
            .replace("闷鼓三击", "../other.mp3")
        val plan = library.parse(invalid, script)
        assertEquals(listOf("bg_depths"), plan.events.map { it.id })
        assertThrows(IllegalArgumentException::class.java) { library.parse("{}", script) }
        assertThrows(IllegalArgumentException::class.java) { ScoreLibrary.parse("../bad\t$hash\t雨\t雨天\t12") }
    }

    @Test fun musicChangesCoverTheWholeChapterAndSurviveOldCachedDurations() {
        val old = DirectorPlan(listOf(
            SoundEvent("music", "calm", 0, .45, 0, 1500, 3),
            SoundEvent("music", "tense", 1, .25, 0, 1500, 2),
        ))
        val track = DirectorTimeline(old, script)
        for (i in script.indices) for (ms in 0L..7999L step 100) {
            val expected = if (i == 0 || ms < 2000L) "calm" else "tense"
            assertEquals(expected, track.at(i, ms, settings).score)
            assertEquals("", track.at(i, ms, settings.copy(score = "")).score)
        }
        val sparse = library.parse(
            """{"music":[{"p":1,"a":"","name":"深井","dt":0,"z":3}],"beds":[],"shots":[]}""", script
        )
        assertEquals("bg_depths", DirectorTimeline(sparse, script).at(1, 7900, settings).score)
        assertEquals("calm", DirectorTimeline(DirectorPlan(emptyList()), script).at(0, 0, settings).score)
    }

    @Test fun localReadingUsesBattleMysteryAndShortStings() {
        val timeline = SceneTimeline().apply {
            useEffects(fx)
            scores = scoreIds + setOf("bg_mb_tempest", "bg_depths")
        }
        fun select(text: String) = timeline.at(listOf(Cue(1, text)), 0, settings)
        assertEquals("bg_mb_tempest", select("两军交锋。").score)
        assertEquals("bg_depths", select("阴森诡异。").score)
        assertEquals("mx_drum", select("气氛紧张。").shot)
        assertEquals("", select("要是气氛紧张。").shot)
    }
}
