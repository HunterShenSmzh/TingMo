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

    private val sample = Pcm(24000, ByteArray(96000) { if (it % 2 == 0) 45 else 1 }, -1).wav()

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
