package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BreezeTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private val server = MockWebServer()
    private val address
        get() = "127.0.0.1:" + server.port

    private val settings
        get() = HubSettings(address = address, instance = "breeze-tts", pin = false)

    private fun session(h: HubSettings = settings) = HubSession(app, h, AudioCppHub(h.address, 5))

    private fun config(h: HubSettings = settings) =
        Options(provider = HubSpeech, hub = h, hubSession = session(h))

    private val sample = Pcm(24000, ByteArray(96000) { if (it % 2 == 0) (it % 113).toByte() else 1 }, -1).wav()

    private fun json(data: String) = server.enqueue(MockResponse().setBody(data))

    private fun ready() =
        json(
            """[{"modelId":"other","status":"READY","id":"wrong"},{"modelId":"breeze-tts","status":"LOADING","id":"wait"},{"modelId":"breeze-tts","status":"READY","instanceName":"breeze-tts","id":"right","backend":"vulkan"}]"""
        )

    private fun complete(id: String) {
        json("""{"id":"$id","modelId":"breeze-tts","status":"DONE"}""")
        server.enqueue(MockResponse().setBody(Buffer().write(sample)))
    }

    private fun task(id: String) {
        json("""{"id":"$id"}""")
        complete(id)
    }

    private fun take(path: String) =
        checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).also {
            assertEquals("/api/" + path, it.path)
            assertEquals(address, it.getHeader("Host"))
            assertNull(it.getHeader("Authorization"))
        }

    @Before
    fun start() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After
    fun end() {
        server.shutdown()
    }

    @Test
    fun lanValidationOptionsAndPcm() {
        for (s in listOf("10.1.2.3", "192.168.5.10", "172.16.1.8", "172.31.2.3")) assertEquals(
            s,
            hubEndpoint(s + ":18080").host,
        )
        for (s in
            listOf(
                "8.8.8.8",
                "172.32.0.1",
                "192.168.2.300",
                "localhost",
                "http://secret@10.0.0.1",
                "10.0.0.1/path",
                "10.0.0.1?q=1",
                "file:///sdcard",
            )) assertTrue(s, runCatching { hubEndpoint(s) }.isFailure)
        for (s in
            listOf(
                """{"api_key":"x"}""",
                """{"text":"x"}""",
                """{"top_p":1.5}""",
                """{"top_k":1.2}""",
                """{"seed":2}""",
            )) assertTrue(s, runCatching { settings.copy(extra = s).validate() }.isFailure)
        val pcm = breezePcm(sample)
        assertEquals(2000L, pcm.ms)
        assertEquals(2700L, pcm.withPauses(10, listOf(4 to 3, 10 to 4)).ms)
        for (data in
            listOf(
                sample.copyOf(300),
                sample.copyOf().also { it[22] = 2 },
                ByteArray(80000),
                sample.copyOf().also { it[40] = 1 },
            )) assertTrue(runCatching { breezePcm(data) }.isFailure)
    }

    @Test
    fun optionsAndRolesPersistWithoutMixingServices() {
        val cfg =
            config(
                    settings.copy(
                        seed = 50,
                        guidance = 1.8,
                        extra = """{"top_p":0.8}""",
                        describe = true,
                    )
                )
                .copy(hubSession = null, parallelism = 3)
        val vault = Vault(app)
        vault.save(cfg)
        assertEquals(cfg, vault.read())
        vault.save(cfg.copy(provider = MossSpeech))
        assertFalse(vault.read().usesHub)
        assertEquals(cfg.hub, vault.read().hub)
        val body =
            ArchiveSettings.collect(
                app,
                ArchiveSpec(settings = true, library = false, audio = false),
            )
        assertFalse(body.toString().contains(address))
        val actor = Actor("小夏", "female", "adult", voice = "moss-123", lead = true)
        val voice = HubVoice.forActor(actor, cfg.hub).encode()
        val line =
            Cue(
                1,
                "银行，出发吧。",
                actor.name,
                2,
                4,
                hints = LineHints(listOf(3 to 3), listOf("银行" to "yin2 hang2")),
            )
        val req = HubSpeech.render(line, voice, cfg)
        assertEquals(line.text, req.body.getString("text"))
        assertTrue(req.body.getJSONObject("options").getString("instruction").contains("愤怒"))
        assertTrue(
            req.body.getJSONObject("options").getString("instruction").contains("yin2 hang2")
        )
        assertFalse(req.body.toString().contains(actor.voice))
        assertNotEquals(req.cacheKey, HubSpeech.render(line.copy(mood = 1), voice, cfg).cacheKey)
        assertNotEquals(req.cacheKey, HubSpeech.render(line.copy(pause = 2), voice, cfg).cacheKey)
        assertEquals(
            2,
            Takes.plan(listOf(line, line.copy(id = 2)), mapOf(actor.name to voice), cfg).size,
        )
    }

    @Test
    fun cloneOnlyModelCanCreateItsOwnReferenceUsingAReadyDesigner() = runBlocking {
        val h = settings.switchModel("miotts")
        val cfg = config(h).copy(singleVoice = "solo")
        json("[]")
        json("""[{"modelId":"miotts","status":"READY","id":"main"},{"modelId":"breeze-tts","status":"READY","id":"helper"}]""")
        task("reference")
        json("""{"path":"uploaded/ref.wav"}""")
        json("""{"id":"book"}""")
        json("""{"id":"book","modelId":"miotts","status":"DONE"}""")
        server.enqueue(MockResponse().setBody(Buffer().write(sample)))
        Library(app).use { db ->
            val book = db.add(Importer.text("晴天","后来「天空」放晴了。"))
            val ch = db.chapters(book).single()
            assertTrue(db.estimateSpeech(listOf(ch),cfg).provisional)
            assertEquals(0,server.requestCount)
            Studio(db, Cloud(), interval = 0).produce(ch,cfg) {}
            assertTrue(db.chapter(ch.id)!!.done)
            take("voices")
            take("instances")
            val helper = JSONObject(take("tasks").body.readUtf8())
            assertEquals("helper",helper.getString("instanceId"))
            assertEquals(BREEZE_SAMPLE,helper.getJSONObject("request").getString("text"))
            take("tasks/reference")
            take("history/breeze-tts/reference/audio")
            assertArrayEquals(sample,take("audio/upload").body.readByteArray())
            val main = JSONObject(take("tasks").body.readUtf8())
            assertEquals("main",main.getString("instanceId"))
            assertEquals("后来天空放晴了。", main.getJSONObject("request").getString("text"))
            assertEquals("uploaded/ref.wav", main.getJSONObject("request").getString("voice_ref"))
            val previous = cfg.hubSession!!.auto.solo {}
            assertEquals(previous, session(h).auto.solo {})
            assertEquals(9,server.requestCount)
        }
    }

    @Test
    fun keepAutomaticSoloIdentityWhenALaterLibraryContainsABetterName() = runBlocking {
        val h = settings.switchModel("miotts")
        json("""[{"vid":"one","name":"朗读","path":"first.wav"}]""")
        val old = session(h).auto.solo {}
        assertEquals("one", HubReferences(app).serverId(old.ref))
        take("voices")
        json("""[{"vid":"one","name":"朗读","path":"moved.wav"},{"vid":"two","name":"旁白","path":"second.wav"}]""")
        val next = session(h)
        assertEquals(old, next.auto.solo(resuming = true) {})
        assertEquals("moved.wav", next.auto.library().single { it.id == "one" }.path)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun failedDesignerUsesAvailableReferenceWithoutResubmitting() = runBlocking {
        val h = settings.switchModel("index_tts2")
        json("""[{"vid":"available","name":"男声","path":"available.wav"}]""")
        json("""[{"modelId":"index_tts2","status":"READY","id":"main"},{"modelId":"breeze-tts","status":"READY","id":"helper"}]""")
        json("""{"id":"design"}""")
        json("""{"id":"design","modelId":"breeze-tts","status":"FAILED"}""")
        val actor = Actor("晴子", "female")
        val auto = session(h).auto
        val fallback = auto.assign(actor, HubVoice.forActor(actor, h), emptySet()) {}
        assertEquals("available", HubReferences(app).serverId(fallback.ref))
        take("voices")
        take("instances")
        take("tasks")
        take("tasks/design")
        assertEquals(4, server.requestCount)
    }

    @Test
    fun allocationRespectsExplicitVoicesAndAvoidsPresetCollisions() = runBlocking {
        for (modelId in listOf("qwen3_tts_customvoice","supertonic")) {
            val settings = settings.switchModel(modelId)
            val actor = Actor("她", "female")
            val first = HubVoice.forActor(actor,settings)
            val second = HubVoice.forActor(actor,settings,used = setOf(first.speaker))
            assertNotEquals(first.speaker,second.speaker)
            assertEquals(first,HubVoice.forActor(actor.withHubBinding(modelId,first.encode()),
                settings,used = setOf(first.speaker)))
        }
        val h = settings.switchModel("index_tts2").copy(reference="a".repeat(64))
        val auto = session(h).auto
        assertEquals(h.reference,auto.solo {}.ref)
        assertEquals(0,server.requestCount)
        json("[]")
        json("""[{"modelId":"index_tts2","status":"READY","id":"main"}]""")
        val actor = Actor("晴子")
        assertEquals(h.reference,auto.assign(actor,HubVoice.forActor(actor,h),emptySet()) {}.ref)
        assertEquals(2,server.requestCount)
    }

    @Test
    fun sampleValidationRejectsSilenceConstantBiasAndTinyClicks() {
        fun data(length: Int = 96000, value: (Int) -> Byte = { 0 }) =
            Pcm(24000, ByteArray(length, value), -1)
        hubPcm(sample).checkSample()
        for (bad in listOf(data(), data { 16 }, data { if (it < 1000) it.toByte() else 0 },
            data(95998) { it.toByte() }, data(960002) { it.toByte() })) {
            assertTrue(runCatching { bad.checkSample() }.isFailure)
        }
    }

    @Test
    fun selectableSourcesCoverEveryAndOnlyReferenceCapableModel() {
        for (model in HubModels.speech) {
            val cfg = config(settings.switchModel(model.id))
            assertEquals(model.autoReference, cfg.autoHubReference)
            for (s in listOf(SampleSettings(primary = SampleSource.FISH),
                SampleSettings(primary = SampleSource.CUSTOM), SampleSettings(hubModel = BREEZE_MODEL))) {
                assertEquals(model.id, model.acceptsRef, cfg.copy(samples = s).autoHubReference)
            }
        }
    }

    @Test
    fun noSeedEnginesDistinguishMatchingProfilesWithoutChangingManualChoices() = runBlocking {
        val actors = listOf(Actor("阿红", "female"), Actor("小兰", "female"))
        val cues = actors.mapIndexed { i, actor -> Cue(i + 1, "测试", actor.name) }
        Library(app).use { db ->
            val book = db.add(Importer.text("配音", "天晴了。"))
            val chapter = db.chapters(book).single()
            db.actors(book, actors)
            for (model in listOf("omnivoice", "irodori_tts")) {
                val h = settings.switchModel(model).copy(pin = false)
                val cfg = config(h)
                val first = hubCast(db, Cloud(), chapter, cues, cfg) {}
                val prompts = actors.map { HubVoice.decode(first.getValue(it.name).voice).prompt }
                assertEquals(2, prompts.distinct().size)
                val manual = first.getValue(actors.first().name).voice
                db.actors(book, actors.map { it.withHubBinding(model, manual) })
                val selected = hubCast(db, Cloud(), chapter, cues, cfg) {}
                assertTrue(actors.all { selected.getValue(it.name).voice == manual })
            }
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun preferredDesignerTriesEveryInstanceThenOtherModelsInTheTargetLanguage() = runBlocking {
        val h = settings.switchModel("qwen3_tts_base")
        val cfg = config(h).copy(samples = SampleSettings(hubModel = BREEZE_MODEL))
        val refs = HubReferences(app)
        val called = mutableListOf<String>()
        json("""[{"modelId":"qwen3_tts_base","status":"READY","id":"main"},
            {"modelId":"qwen3_tts_voicedesign","status":"READY","id":"designer"},
            {"modelId":"breeze-tts","status":"READY","id":"first"},
            {"modelId":"breeze-tts","status":"READY","id":"second"}]""")
        json("[]")
        val auto = HubAutoVoices(app, h, AudioCppHub(address), refs) { source, body, _ ->
            called += source.id
            assertEquals(stockVoiceSample("English"), body.getString("text"))
            when (source.id) {
                "first" -> throw HubTaskEnded()
                "second" -> Pcm(24000, ByteArray(96000), -1)
                else -> {
                    assertEquals("english", body.getString("language"))
                    hubPcm(sample)
                }
            }
        }
        auto.configure(Cloud(), cfg)
        val actor = Actor("凯莉", "female")
        val base = HubVoice.forActor(actor, h)
        val voice = auto.assign(actor, base, emptySet(), "English") {}
        assertEquals(listOf("first", "second", "designer"), called)
        assertEquals(stockVoiceSample("English"), refs.transcript(address, voice.ref))
        assertEquals(voice, auto.assign(actor, base, emptySet(), "English") {})
        take("instances")
        take("voices")
        assertEquals(2, server.requestCount)
    }

    @Test
    fun presetHelperAvoidsUsedSpeakersAndRejectsTheSameWaveFromAnotherSpeaker() = runBlocking {
        val id = "qwen3_tts_customvoice"
        val h = settings.switchModel("miotts")
        val cfg = config(h).copy(samples = SampleSettings(hubModel = id))
        val refs = HubReferences(app)
        val speakers = mutableListOf<String>()
        json("""[{"modelId":"miotts","status":"READY","id":"main"},
            {"modelId":"$id","status":"READY","id":"helper"}]""")
        json("""[{"vid":"replacement","name":"男声","path":"alternate.wav","text":"新版原文"}]""")
        val auto = HubAutoVoices(app, h, AudioCppHub(address), refs) { _, body, _ ->
            speakers += body.getString("speaker")
            hubPcm(sample)
        }
        auto.configure(Cloud(), cfg)
        val one = Actor("阿航", "male")
        val two = Actor("景辰", "male")
        val first = auto.assign(one, HubVoice.forActor(one, h), emptySet()) {}
        val second = auto.assign(two, HubVoice.forActor(two, h), setOf(first.ref)) {}
        assertEquals(2, speakers.distinct().size)
        assertEquals("preset:" + speakers.first(), first.sourceId)
        assertEquals("library:replacement", second.sourceId)
        assertEquals("新版原文", refs.transcript(address, second.ref))
        assertNotEquals(first.ref, second.ref)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun staleAutomaticBindingsRecoverAcrossVolumesButManualBindingsStayUntouched() = runBlocking {
        val h = settings.switchModel("miotts")
        val refs = HubReferences(app)
        val old = h.solo().copy(ref = refs.server(address, "gone", ""), sourceId = "library:gone")
        val manual = h.solo().copy(ref = refs.server(address, "manual", ""))
        val roles = listOf(Actor("阿风").withHubBinding(h.modelId, old.encode()),
            Actor("洛儿").withHubBinding(h.modelId, manual.encode()))
        json("""[{"vid":"new","name":"阿风","path":"new.wav"}]""")
        Library(app).use { db ->
            val books = listOf("清晨" to "出发吧。", "傍晚" to "回家吧。")
                .map { (name, text) -> db.add(Importer.text(name, text)) }
            db.saveSeries(Series(0, "测试", books))
            books.forEach { db.actors(it, roles) }
            val chapter = db.chapters(books.last()).single()
            val cues = roles.mapIndexed { i, a -> Cue(i + 1, "测试", a.name) }
            hubCast(db, Cloud(), chapter, cues, config(h)) {}
            for (book in books) {
                val bound = db.cast(book).associate { it.name to it.hubBinding(h.modelId) }
                assertEquals("library:new", HubVoice.decode(bound.getValue("阿风")).sourceId)
                assertEquals(manual.encode(), bound.getValue("洛儿"))
            }
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun exhaustedOptionalLibraryPersistsCompletedRolesAndResumesWithoutUsingOneVoiceTwice() = runBlocking {
        val h = settings.switchModel("moss_tts_local")
        val first = Actor("阿风", "male", priority = 1)
        val next = Actor("小雨", "female")
        val sameFile = """{"vid":"alias","name":"小雨","path":"a.wav"}"""
        val initial = """{"vid":"wind","name":"阿风 男声","path":"a.wav"}"""
        json("[$initial, $sameFile]")
        json("""[{"modelId":"moss_tts_local","status":"READY","id":"reader"}]""")
        json("""[$initial,{"vid":"rain","name":"小雨 女声","path":"b.wav"}]""")
        Library(app).use { db ->
            val book = db.add(Importer.text("测试", "天晴了。下雨了。"))
            val chapter = db.chapters(book).single()
            db.actors(book, listOf(first, next))
            val lines = listOf(Cue(1, "天晴了。", first.name), Cue(2, "下雨了。", next.name))
            val failure = runCatching { hubCast(db, Cloud(), chapter, lines, config(h)) {} }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("独立参考音"))
            val previous = db.cast(book).associate { it.name to it.hubBinding(h.modelId) }
            assertEquals("library:wind", HubVoice.decode(previous.getValue(first.name)).sourceId)
            assertEquals("", previous.getValue(next.name))
            val result = hubCast(db, Cloud(), chapter, lines, config(h)) {}
            assertEquals(previous[first.name], result.getValue(first.name).voice)
            assertEquals("library:rain", HubVoice.decode(result.getValue(next.name).voice).sourceId)
        }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun timeoutKeepsHubTicketForResumeWithLongerLimit() = runBlocking {
        val first = HubSession(app, settings, AudioCppHub(address, 60_000))
        first.configureSources(Cloud(), config().copy(ttsTimeoutSeconds = 1))
        ready()
        json("""{"id":"pending"}""")
        json("""{"id":"pending","modelId":"breeze-tts","status":"RUNNING"}""")
        val body = JSONObject().put("text", "你好。")
        val failure = runCatching {
            withTimeout(5000) { first.request(body, "slow") {} }
        }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("等待 Hub 超时"))
        take("instances")
        take("tasks")
        take("tasks/pending")
        val resumed = session()
        resumed.configureSources(Cloud(), config().copy(ttsTimeoutSeconds = 1800))
        complete("pending")
        resumed.request(body, "slow") {}
        take("tasks/pending")
        take("history/breeze-tts/pending/audio")
        assertEquals(5, server.requestCount)
    }

    @Test
    fun interruptedAuxiliaryDesignPollsItsTicketBeforeRecheckingProviders() = runBlocking {
        val h = settings.switchModel("miotts")
        val first = HubSession(app, h, AudioCppHub(address, 60_000))
        json("[]")
        json("""[{"modelId":"miotts","status":"READY","id":"main"},
            {"modelId":"breeze-tts","status":"READY","id":"helper"}]""")
        json("""{"id":"pending"}""")
        json("""{"id":"pending","modelId":"breeze-tts","status":"RUNNING"}""")
        val started = CompletableDeferred<Unit>()
        val job = launch {
            first.auto.solo { if ("正在合成" in it) started.complete(Unit) }
        }
        withTimeout(5000) { started.await() }
        job.cancelAndJoin()
        take("voices")
        take("instances")
        take("tasks")
        take("tasks/pending")
        complete("pending")
        val voice = session(h).auto.solo {}
        take("tasks/pending")
        take("history/breeze-tts/pending/audio")
        assertEquals(voice, config(h).savedHubSolo(app))
        assertEquals(6, server.requestCount)
    }

    @Test
    fun narratorCannotClaimALibraryEntryNamedForAnUnassignedActor() = runBlocking {
        val h = settings.switchModel("miotts")
        val actor = Actor("小雨")
        val narrator = Actor(NARRATOR)
        val auto = session(h).auto
        json("""[{"vid":"a","name":"小雨","path":"a.wav"},
            {"vid":"b","name":"朗读","path":"b.wav"}]""")
        val one = auto.assign(narrator, h.solo(), emptySet(), unassigned = listOf(actor)) {}
        val two = auto.assign(actor, HubVoice.forActor(actor, h), setOf(one.ref)) {}
        assertEquals("library:b", one.sourceId)
        assertEquals("library:a", two.sourceId)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun readerSwitchesOnlyAfterDefinitiveFailureAndStaysOnTheSameModel() = runBlocking {
        val cfg = config(settings.copy(instance = ""))
        val req = HubSpeech.render(Cue(1, "清晨。"), cfg.hub.solo().encode(), cfg)
        json("""[{"modelId":"breeze-tts","status":"READY","id":"primary"},
            {"modelId":"miotts","status":"READY","id":"other"},
            {"modelId":"breeze-tts","status":"READY","id":"backup"}]""")
        json("""{"id":"failed"}""")
        json("""{"id":"failed","modelId":"breeze-tts","status":"FAILED"}""")
        task("recovered")
        assertEquals(2000L, cfg.hubSession!!.speak(req).ms)
        take("instances")
        assertEquals("primary", JSONObject(take("tasks").body.readUtf8()).getString("instanceId"))
        take("tasks/failed")
        assertEquals("backup", JSONObject(take("tasks").body.readUtf8()).getString("instanceId"))
        assertEquals(6, server.requestCount)
    }

    @Test
    fun realSegmentationPreservesInlineTermsAcrossAllHubModels() {
        val body = "她站在「白塔」的门前。"
        val rows = Script.segments(body).map { Cue(it.id, it.text, start = it.start) }
        assertEquals(3, rows.size)
        for (model in HubModels.speech) {
            val h = settings.switchModel(model.id).copy(pin = false,
                reference = if (model.needsRef) "a".repeat(64) else "")
            val cfg = config(h)
            val voices = mapOf(NARRATOR to h.solo().encode())
            val take = Takes.plan(rows, voices, cfg).single()
            val before = Takes.plan(rows, voices, cfg.copy(merge = false))
            assertEquals(3, before.size)
            assertEquals(model.id, before.joinToString("") { HubSpeech.text(it.request) }, HubSpeech.text(take.request))
            assertEquals("她站在白塔的门前。", HubSpeech.text(take.request))
            assertEquals(HubSpeech.text(take.request).characters(), take.request.characters)
            assertNotEquals(before.first().request.cacheKey, take.request.cacheKey)
            assertEquals(before.first().request.reference, take.request.reference)
            val changed = rows.dropLast(1) + rows.last().copy(text = "的后面。")
            assertNotEquals(take.hashes, Takes.plan(changed, voices, cfg).single().hashes)
        }
    }

    @Test
    fun partialLegacyRequestsInsideOneVisualPhraseMatchOnlyTheirOwnClips() {
        val cfg = config()
        val voice = settings.solo().encode()
        val voices = mapOf(NARRATOR to voice)
        val rows = Script.segments("她站在「白塔」的门前。").map { Cue(it.id, it.text, start = it.start) }
        for (range in listOf(0..1, 1..2)) {
            val part = rows.slice(range)
            val req = part.map { HubSpeech.render(it, voice, cfg) }
            val old = Takes.clipKeys(req.first().cacheKey, req.map { HubSpeech.weight(it) })
            val group = rows.mapIndexed { i, row ->
                row.copy(clip = if (i in range) old[i - range.first] else "other")
            }
            assertEquals(group.slice(range), Takes.truncatedHubTakes(group, voices, cfg).single())
            val edited = group.mapIndexed { i, row -> if (i == 1) row.copy(clip = "edited") else row }
            assertTrue(Takes.truncatedHubTakes(edited, voices, cfg).isEmpty())
            if (range.first == 0) {
                val paused = group.take(2) + group.last().copy(pause = 3)
                assertEquals(2, Takes.plan(paused, voices, cfg).size)
                assertEquals(group.take(2), Takes.truncatedHubTakes(paused, voices, cfg).single())
            }
        }
    }

    @Test
    fun offerVerifiedTruncatedHubClipsForRepairWithoutRemovingOriginals() = runBlocking {
        verifyRepair(solo = false)
    }

    @Test
    fun verifiedSoloRepairPreservesOriginalVoiceAndRejectsPartialSelection() = runBlocking {
        verifyRepair(solo = true)
    }

    private suspend fun verifyRepair(solo: Boolean) {
        val text = "她站在「白塔」的门前。"
        val cfg = config()
        Library(app).use { db ->
            val book = db.add(Importer.text("旧样本", text))
            val ch = db.chapters(book).single()
            val rows = db.scriptUnits(ch, emptyList()).map { Cue(it.id, it.text, start = it.start) }
            val voice = cfg.hub.solo().encode()
            val actor = if (solo) Actor(NARRATOR) else Actor(NARRATOR).withHubBinding(BREEZE_MODEL, voice)
            db.ensureVoice(ch, if (solo) cfg.copy(singleVoice = cfg.hub.soloKey()) else cfg, solo)
            db.append(ch, Page(listOf(actor), rows), rows.size)
            val requests = rows.map { HubSpeech.render(it, voice, cfg) }
            val weights = requests.map { HubSpeech.weight(it).coerceAtLeast(1) }
            val keys = Takes.clipKeys(requests.first().cacheKey, weights)
            db.commitClips(ch.id, rows.mapIndexed { i, row ->
                val target = db.file(keys[i])
                target.parentFile!!.mkdirs()
                target.writeBytes(sample)
                Library.Saved(row.id, keys[i], 2000L, target.length(), requests[i].cacheKey.digest())
            })
            val old = db.lines(ch.id)
            val row = db.retakeList(book, cfg).rows.single()
            assertEquals("修复 Hub 漏读", row.reason)
            if (solo) {
                val changed = config(cfg.hub.copy(seed = cfg.hub.seed + 1))
                assertTrue(db.retakeList(book, changed).rows.isEmpty())
                assertTrue(runCatching { db.planRetakes(book, setOf(row.place), cfg) }.isFailure)
                assertTrue(db.retakeList(book, cfg.copy(merge = false)).rows.isEmpty())
            }
            val plan = db.planRetakes(book, row.places.toSet(), cfg)
            assertEquals(1, plan.requests)
            assertEquals(0, server.requestCount)
            assertEquals(old, db.lines(ch.id))
            ready()
            task("correct")
            Studio(db, Cloud(), interval = 0).retake(plan, cfg) {}
            take("instances")
            val sent = JSONObject(take("tasks").body.readUtf8()).getJSONObject("request")
            assertEquals("她站在白塔的门前。", sent.getString("text"))
            assertTrue(db.retakeList(book, cfg).rows.isEmpty())
            if (solo) assertEquals(cfg.hub.soloKey() to true, db.soloInfo(ch.id))
            for (line in old) assertEquals(line, db.previousRecording(ch.id, line.id))
        }
    }

    @Test
    fun pageStartsAtSelectedCueWithoutCloudKeys() = runBlocking {
        ready()
        task("page")
        Library(app).use { db ->
            val book = db.add(Importer.text("等雨", "雨来了。\n雨停了。"))
            val c = db.chapters(book).single()
            val plan = db.pageListenPlan(c.id, db.body(c.id).indexOf("停"))
            assertEquals(2, plan.first)
            db.beginPage(c.id)
            val settings = config().copy(singleVoice = "solo", streaming = true)
            Studio(db, Cloud(), interval = 0).produce(
                db.chapter(c.id)!!,
                settings,
                fromCue = plan.first,
            ) {}
            db.endPage(c.id)
            assertFalse(db.playableCue(c.id, 1))
            assertTrue(db.playableCue(c.id, 2))
            assertFalse(db.chapter(c.id)!!.done)
            assertEquals(0, db.pageListenPlan(c.id, db.body(c.id).indexOf("停")).missing)
        }
        take("instances")
        assertEquals(
            "雨停了。",
            JSONObject(take("tasks").body.readUtf8()).getJSONObject("request").getString("text"),
        )
        assertEquals(4, server.requestCount)
    }

    @Test
    fun soloMakesOneTaskAndKeepsWavSplitAcrossRestart() = runBlocking {
        ready()
        json("""{"id":"abc"}""")
        json("""{"id":"abc","status":"QUEUED","position":1}""")
        json("""{"id":"abc","status":"RUNNING"}""")
        complete("abc")
        Library(app).use { db ->
            val book = db.add(Importer.text("雨", "雨来了。\n雨停了。"))
            val ch = db.chapters(book).single()
            val cfg =
                config()
                    .copy(
                        singleVoice = "solo",
                        moss = "unused",
                        llm = "unused2",
                        allowance = Allowance(.01),
                    )
            val studio = Studio(db, Cloud(), { error("WAV must bypass MP3 metadata") }, 0)
            val events = mutableListOf<String>()
            studio.produce(ch, cfg) { events += it.step }
            assertTrue(events.any { "排队" in it })
            val saved = db.chapter(ch.id)!!
            assertTrue(saved.usesHub && saved.done)
            val lines = db.lines(ch.id)
            assertEquals(2, lines.size)
            assertEquals(2000L, lines.sumOf { it.duration })
            assertEquals(2000L, lines.sumOf { breezePcm(db.file(it.clip).readBytes()).ms })
            assertEquals(0.0, db.bill(book).high, 0.0)
            assertEquals("audio.cpp Hub", db.charges(book).single().charge.meter.provider)
            db.recover()
            studio.produce(saved, cfg) {}
            assertTrue(
                runCatching { studio.produce(saved, Options(singleVoice = "other")) {} }.isFailure
            )
            db.clearChapterAudio(ch.id)
            assertEquals(0, db.chapter(ch.id)!!.ready)
            assertEquals(2, db.chapter(ch.id)!!.marked)
        }
        take("instances")
        val task = JSONObject(take("tasks").body.readUtf8())
        assertEquals("right", task.getString("instanceId"))
        assertEquals("雨来了。 雨停了。", task.getJSONObject("request").getString("text"))
        assertFalse(task.toString().contains("unused"))
        repeat(3) { take("tasks/abc") }
        take("history/breeze-tts/abc/audio")
        assertEquals(6, server.requestCount)
    }

    @Test
    fun autoDesignAndCrossChapterReusePreservesMossVoice() = runBlocking {
        ready()
        task("design")
        json("""{"path":"hub-voice.wav"}""")
        task("first")
        task("second")
        Library(app).use { db ->
            val book =
                db.add(Manuscript("山", "", "TXT", listOf(Part("一", "出门吧。"), Part("二", "回家吧。"))))
            val actor = Actor("小雨", "female", voice = "moss-voice", lead = true)
            val cfg = config(settings.copy(pin = true))
            val studio = Studio(db, Cloud(), interval = 0)
            val chapters = db.chapters(book)
            db.actors(book, listOf(actor))
            for (ch in chapters) {
                db.append(ch, Page(emptyList(), listOf(Cue(1, db.body(ch.id), actor.name))), 1)
                studio.produce(db.chapter(ch.id)!!, cfg) {}
            }
            val current = db.cast(book).single { it.name == actor.name }
            assertTrue(current.hubVoices.isNotBlank())
            assertEquals(actor.voice, current.voice)
            assertTrue(db.chapters(book).all { it.done && it.usesHub })
            assertEquals(2, db.charges(book).size)
            db.changeActor(book, current.copy(voice = "other-moss"))
            assertTrue(db.chapters(book).all { it.done })
            db.changeActor(book, current.copy(hubVoices = ""))
            assertTrue(db.chapters(book).all { it.done })
            assertEquals(mapOf(actor.name to 2), db.revoiceCounts(book, true, db.cast(book)))
            assertTrue(db.revoiceCounts(book, false, db.cast(book)).isEmpty())
        }
        take("instances")
        assertEquals(
            BREEZE_SAMPLE,
            JSONObject(take("tasks").body.readUtf8()).getJSONObject("request").getString("text"),
        )
        take("tasks/design")
        take("history/breeze-tts/design/audio")
        assertArrayEquals(sample, take("audio/upload").body.readByteArray())
        for (id in listOf("first", "second")) {
            val req = JSONObject(take("tasks").body.readUtf8()).getJSONObject("request")
            assertEquals("hub-voice.wav", req.getString("voice_ref"))
            assertEquals(BREEZE_SAMPLE, req.getString("reference_text"))
            take("tasks/" + id)
            take("history/breeze-tts/" + id + "/audio")
        }
        assertEquals(11, server.requestCount)
    }

    @Test
    fun revoiceUsesTheNewHubBindingWithoutTouchingMossOrCallingALanguageModel() = runBlocking {
        ready()
        task("new")
        val cfg = config()
        Library(app).use { db ->
            val book =
                db.add(Manuscript("归来", "", "TXT", listOf(Part("一", "你好。"), Part("二", "再见。"))))
            val chapters = db.chapters(book)
            val actor = Actor("小雨", voice = "moss", hubVoices = HubVoice("旧音色", 1, false).encode())
            db.actors(book, listOf(actor))
            for (ch in chapters) {
                db.append(ch, Page(emptyList(), listOf(Cue(1, db.body(ch.id), actor.name))), 1)
                if (ch.no == 1) db.ensureVoice(ch, cfg, false)
                val hash = ch.title.digest()
                db.file(hash).parentFile!!.mkdirs()
                db.file(hash).writeBytes(sample)
                db.clip(ch.id, 1, hash, 1500, sample.size.toLong())
            }
            db.changeActor(book, actor.copy(hubVoices = HubVoice("新的声音", 54, false).encode()))
            val plan = db.revoicePlan(book, actor.name, cfg)
            assertEquals(listOf(chapters.first().id), plan.chapters)
            assertEquals(0.0, plan.estimate, 0.0)
            Studio(db, Cloud(), interval = 0).revoice(book, actor.name, plan.signature, cfg) {}
            assertTrue(db.revoiceCounts(book, true, db.cast(book)).isEmpty())
            assertEquals("二".digest(), db.lines(chapters.last().id).single().clip)
            assertEquals(2000L, db.chapter(chapters.first().id)!!.duration)
            assertEquals("moss", db.cast(book).single { it.name == actor.name }.voice)
        }
        take("instances")
        val task = JSONObject(take("tasks").body.readUtf8()).getJSONObject("request")
        assertEquals("你好。", task.getString("text"))
        assertTrue(task.getJSONObject("options").getString("instruction").startsWith("新的声音"))
        assertEquals(54, task.getJSONObject("options").getInt("seed"))
        assertEquals(4, server.requestCount)
    }

    @Test
    fun resumePollsExistingTaskAfterCancellation() = runBlocking {
        val reference = HubReferences(app).add(address, sample, "测试参考原文")
        ready()
        json("""{"path":"uploaded.wav"}""")
        json("""{"id":"pending"}""")
        json("""{"id":"pending","status":"RUNNING"}""")
        val cfg = config()
        val req =
            HubSpeech.render(Cue(1, "开始。"), settings.solo().copy(ref = reference).encode(), cfg)
        val paused = CompletableDeferred<Unit>()
        val job = launch { cfg.hubSession!!.speak(req) { if ("正在合成" in it) paused.complete(Unit) } }
        withTimeout(5000) { paused.await() }
        job.cancelAndJoin()
        take("instances")
        take("audio/upload")
        val body = JSONObject(take("tasks").body.readUtf8()).getJSONObject("request")
        assertEquals("测试参考原文", body.getString("reference_text"))
        take("tasks/pending")
        complete("pending")
        assertEquals(2000L, session().speak(req).ms)
        take("tasks/pending")
        take("history/breeze-tts/pending/audio")
        assertEquals(6, server.requestCount)
    }

    @Test
    fun badServerAndForeignReferenceAreRejected() = runBlocking {
        val hub = AudioCppHub(address, 1)
        val store = HubReferences(app)
        val ref = store.add(address, sample, "逐字文本")
        assertEquals("逐字文本", store.transcript(address, ref))
        assertTrue(runCatching { store.transcript("10.1.2.3", ref) }.isFailure)
        json("[]")
        assertTrue(runCatching { hub.ready("") }.isFailure)
        server.enqueue(
            MockResponse().setResponseCode(302).setHeader("Location", "http://127.0.0.1/elsewhere")
        )
        assertTrue(runCatching { hub.instances() }.isFailure)
        json("""{"id":"a","status":"FAILED"}""")
        assertTrue(runCatching { hub.awaitAudio("a") }.exceptionOrNull() is HubTaskEnded)
        assertTrue(runCatching { hub.awaitAudio("../x") }.isFailure)
        assertEquals(3, server.requestCount)
    }
}
