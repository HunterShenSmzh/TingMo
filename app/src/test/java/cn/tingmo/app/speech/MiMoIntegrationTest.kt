package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Synthetic audio and loopback endpoints only. No account, local key file or real book required. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiMoIntegrationTest {
    private val server = MockWebServer()
    private val replies = ConcurrentLinkedQueue<MockResponse>()
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var db: Library
    private lateinit var api: Cloud
    private val base get() = "http://127.0.0.1:" + server.port
    private val path = "/v1/chat/completions"
    private val actors = listOf(
        Actor("林夏", "female", "adult", "未公开的林间来信"),
        Actor("老方", "male", "elder", "未公开的远行计划"),
    )
    private val samples = SampleSettings(primary = SampleSource.MIMO)

    @Before fun open() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                replies.poll() ?: MockResponse().setResponseCode(400)
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        api = Cloud(ds = "$base/text", moss = "$base/moss", mimoEndpoint = base + path)
        db = Library(app)
    }

    @After fun close() {
        db.close()
        server.shutdown()
    }

    private fun options(mode: MiMoMode) = Options(
        provider = MiMoSpeech,
        mimo = MiMoSettings(key = "fixture-mimo", mode = mode, voice = "冰糖"),
        samples = if (mode == MiMoMode.CLONE) samples else SampleSettings(),
    )

    private fun withMiMoText(mode: MiMoMode, model: String): Options {
        val cfg = options(mode)
        return cfg.copy(
            textApi = TextApi.MIMO,
            mimo = cfg.mimo.copy(textModel = model),
            openAi = ChatEndpoint(ApiAccess("$base/other", "fixture-openai"), "other-model"),
        )
    }

    private fun wave(index: Int) = Pcm(24000, ByteArray(105600) {
        if (it % 2 == 0) 0 else (if (it % (60 + 8 * index) < 30) 30 else -30).toByte()
    }, -1).wav()

    private fun answer(index: Int, finish: String = "stop") {
        val data = Base64.getEncoder().encodeToString(wave(index))
        replies.add(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"index":0,"finish_reason":"$finish","message":{"role":"assistant","audio":{"data":"$data"}}}]}"""))
    }

    @Test fun libraryDefersFirstUseAndSharesOnlyWithChosenModels() = runBlocking {
        val shelf = VoiceShelf(app)
        val cfg = options(MiMoMode.CLONE).copy(sampleStore = CustomReferences(app))
        val pick = shelf.catalog(db, cfg).first { it.origin == "MiMo" && it.id == "冰糖" }
        assertEquals(0, server.requestCount)
        shelf.choose(pick, cfg.referenceDestination)
        assertEquals(0, server.requestCount)
        answer(3)
        val bytes = kotlinx.coroutines.coroutineScope {
            List(4) { async { shelf.resolve(pick.key, cfg, api) } }.map { it.await() }
        }
        for (audio in bytes) assertArrayEquals(wave(3), audio)
        assertEquals(1, server.requestCount)
        val original = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(MiMoMode.PRESET.id, original.getString("model"))
        assertEquals("冰糖", original.getJSONObject("audio").getString("voice"))
        val other = cfg.copy(provider = HubSpeech, hub = HubSettings(address = "127.0.0.1:8011"))
        assertTrue(runCatching { shelf.resolve(pick.key, other, api) }.isFailure)
        shelf.choose(pick, other.referenceDestination)
        assertArrayEquals(wave(3), VoiceShelf(app).resolve(pick.key, other, api))
        assertEquals(1, server.requestCount)
        val voice = CustomVoice("", "", ref = pick.key, transcript = pick.words, sourceId = "shelf:" + pick.key)
        val request = MiMoSpeech.render(Cue(1, "这句话不能用来制样。"), voice.encode(), cfg)
        answer(4)
        MiMoSpeech.synthesize(api, request, cfg)
        val spoken = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(MiMoMode.CLONE.id, spoken.getString("model"))
        assertTrue(spoken.getJSONObject("audio").getString("voice").endsWith(Base64.getEncoder().encodeToString(wave(3))))
        assertEquals(2, server.requestCount)
    }

    private fun answerScript(script: String) {
        replies.add(MockResponse().setHeader("Content-Type", "application/json").setBody(
            """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":${JSONObject.quote(script)}}}],
                "usage":{"prompt_tokens":130,"prompt_tokens_details":{"cached_tokens":30},"completion_tokens":20}}"""
        ))
    }

    private fun request() = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))

    private fun checkRequest(model: String): JSONObject {
        val sent = request()
        assertEquals("POST", sent.method)
        assertEquals(path, sent.path)
        assertEquals("Bearer fixture-mimo", sent.getHeader("Authorization"))
        val body = JSONObject(sent.body.readUtf8())
        assertEquals(model, body.getString("model"))
        assertFalse(body.getBoolean("stream"))
        return body
    }

    private fun checkMiMo(model: String, text: String): JSONObject {
        val body = checkRequest(model)
        assertEquals("wav", body.getJSONObject("audio").getString("format"))
        val messages = body.getJSONArray("messages")
        val last = messages.getJSONObject(messages.length() - 1)
        assertEquals("assistant", last.getString("role"))
        assertEquals(text, last.getString("content"))
        return body
    }

    private fun checkSample(): String {
        val body = checkMiMo("mimo-v2.5-tts-voicedesign", stockVoiceSample("Chinese"))
        assertFalse(body.getJSONObject("audio").has("voice"))
        assertFalse(actors.any { it.name in body.toString() || it.style in body.toString() })
        val user = body.getJSONArray("messages").getJSONObject(0)
        assertEquals("user", user.getString("role"))
        return user.getString("content").also { assertTrue(it.isNotBlank()) }
    }

    private fun scripted(book: Long): Chapter {
        val ch = db.chapters(book).single()
        val lines = db.body(ch.id).lines().filter(String::isNotBlank)
            .mapIndexed { i, text -> Cue(i + 1, text, actors[i].name) }
        db.append(ch, Page(actors.take(lines.size), lines), lines.size)
        return checkNotNull(db.chapter(ch.id))
    }

    @Test fun presetSelectionMatchesRoleAndLanguageAcrossDifferentPoolOrders() {
        val settings = MiMoSettings(voice = "冰糖")
        val pool = listOf("Dean", "苏打", "Chloe", "茉莉")
        assertEquals("茉莉", settings.pickVoice(actors.first(), "Chinese", pool))
        assertEquals("Chloe", settings.pickVoice(actors.first(), "English", pool.reversed()))
        assertEquals("苏打", settings.pickVoice(actors.last(), "Chinese", pool))
        assertEquals("Dean", settings.pickVoice(actors.last(), "English", pool.reversed()))
    }

    @Test fun proseBecomesAMiMoScriptThenDistinctPresetRecordings() = runBlocking {
        val cfg = withMiMoText(MiMoMode.PRESET, "mimo-v2.6-pro")
        val book = db.add(Importer.text("出行", "林夏站在路边。\n「我们出发吧。」"))
        val ch = db.chapters(book).single()
        answerScript("""{"last":2,"r":[["林夏","female","adult","清亮",[],1]],"m":[[2,"林夏",0,0,0]]}""")
        answer(1)
        answer(2)
        Studio(db, api, interval = 0).produce(ch, cfg) {}

        val body = checkRequest("mimo-v2.6-pro")
        assertFalse(body.has("audio") || body.has("max_tokens"))
        assertTrue(body.getInt("max_completion_tokens") > 0)
        assertEquals("json_object", body.getJSONObject("response_format").getString("type"))
        assertEquals("disabled", body.getJSONObject("thinking").getString("type"))
        val messages = body.getJSONArray("messages")
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertTrue("林夏站在路边" in messages.toString() && "我们出发吧" in messages.toString())
        val lines = db.lines(ch.id)
        assertEquals(listOf(NARRATOR, "林夏"), lines.map { it.role })
        val voices = listOf("林夏站在路边。", "我们出发吧。").map {
            checkMiMo("mimo-v2.5-tts", it).getJSONObject("audio").getString("voice")
        }
        assertEquals(2, voices.toSet().size)
        assertTrue(lines.all { db.hasClip(it) })
        assertTrue(db.chapter(ch.id)!!.done)
        assertEquals(420.75 / 1e6, db.bill(book).high, 1e-10)
        assertEquals(3, server.requestCount)
    }

    @Test fun eachTextModelChargesCachedInputOnceAndKeepsTheSpeechProfile() = runBlocking {
        val rates = mapOf(
            "mimo-v2.6-flash" to Triple(1.0, 0.02, 2.0),
            "mimo-v2.6-pro" to Triple(3.0, 0.025, 6.0),
            "mimo-v2.6-pro-ultraspeed" to Triple(30.0, 0.25, 60.0),
        )
        for ((model, ratesForModel) in rates) {
            val cfg = withMiMoText(MiMoMode.DESIGN, model)
            assertEquals(cfg.mimo.chat, cfg.chat)
            assertEquals(MIMO_ENDPOINT, cfg.chat.endpoint(TextApi.MIMO).toString())
            assertEquals("mimo-v2.5-tts-voicedesign", cfg.tts.model)
            val charges = mutableListOf<Charge>()
            answerScript("""{"last":1,"r":[],"m":[]}""")
            api.mark(listOf(Segment(1, "天气晴朗。", false)), emptyList(), emptyList(), cfg) {
                charges += it
            }
            checkRequest(model)
            val charge = charges.single()
            assertEquals(UsageOrigin.API, charge.origin)
            assertEquals(model, charge.meter.model)
            assertEquals(150L, charge.quantity)
            assertEquals(30L, charge.hit)
            assertEquals(100L, charge.miss)
            assertEquals(20L, charge.output)
            val (input, cached, output) = ratesForModel
            assertEquals((100 * input + 30 * cached + 20 * output) / 1e6, charge.high, 1e-10)
        }
        assertEquals(rates.size, server.requestCount)
    }

    @Test fun plainTextUsesOnlyTheSelectedTtsAndReusesFinishedAudio() = runBlocking {
        val raw = "天色放晴了。"
        val book = db.add(Importer.text("晴天", raw))
        val ch = db.chapters(book).single()
        val cfg = withMiMoText(MiMoMode.PRESET, "mimo-v2.6-flash")
        assertTrue(cfg.llmReady)
        assertFalse(cfg.speechCharge(raw.length).incomplete)
        assertEquals(0.0, cfg.speechCharge(raw.length).high, 0.0)
        val regular = Production(ahead = 2, cap = 1.0)
        val direct = regular.directText(cfg)
        assertTrue(direct.textOnly && direct.solo)
        assertEquals(0, direct.ahead)
        assertFalse(regular.solo || regular.textOnly)
        assertTrue(db.lines(ch.id).isEmpty())
        answer(1)
        repeat(2) {
            Studio(db, api, interval = 0).produce(
                db.chapter(ch.id)!!,
                cfg.copy(singleVoice = direct.voice, textOnly = direct.textOnly),
            ) {}
        }
        val body = checkMiMo("mimo-v2.5-tts", raw)
        assertEquals("冰糖", body.getJSONObject("audio").getString("voice"))
        assertEquals(1, server.requestCount)
        assertTrue(db.hasClip(db.lines(ch.id).single()))
    }

    @Test fun directTextRejectsInvalidJobsBeforeAnyApiCall() = runBlocking {
        val ch = db.chapters(db.add(Importer.text("晴天", "雨停了。"))).single()
        val base = options(MiMoMode.PRESET)
        val cfg = base.copy(singleVoice = Production().directText(base).voice, textOnly = true)
        assertFalse(cfg.llmReady)
        val studio = Studio(db, api, interval = 0)
        for ((job, settings) in listOf(
            ch.copy(queue = 1) to cfg,
            ch.copy(listeningLanguage = ListeningLanguage("English", "English")) to cfg,
            ch to cfg.copy(singleVoice = ""),
        )) {
            val error = runCatching { studio.produce(job, settings) {} }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
        }
        assertEquals(0, server.requestCount)
        assertTrue(db.lines(ch.id).isEmpty())
    }

    @Test fun pausedDirectJobKeepsItsModeAndResumesWithoutTextCredentials() = runBlocking {
        Vault(app).save(Options(autoMp3 = true))
        val ch = db.chapters(db.add(Importer.text("渡口", "小船靠岸了。"))).single()
        val base = options(MiMoMode.PRESET)
        assertFalse(base.llmReady)
        val ids = listOf(ch.id)
        db.enqueue(ids, DIRECT_TEXT)
        assertTrue(db.pending()!!.makingAudio)
        db.pauseAll()
        val job = db.jobs()
        assertEquals(DIRECT_TEXT, job.mode)
        assertEquals(ids, job.ids)
        db.enqueue(job.ids, job.mode)
        val studio = Studio(db, api, interval = 0)
        assertTrue(runCatching { studio.produce(db.pending()!!, base) {} }.isFailure)
        assertEquals(0, server.requestCount)
        answer(1)
        val cfg = base.copy(singleVoice = Production().directText(base).voice, textOnly = true)
        assertEquals(0, db.processQueue { studio.produce(it, cfg) {} })
        assertTrue(db.jobs().ids.isEmpty())
        assertTrue(db.chapter(ch.id)!!.done)
        assertTrue(db.chapter(ch.id)!!.engineLabel.contains("MiMo"))
        db.autoMp3.drain()
        assertTrue(db.lines(ch.id).all { db.recording(it.clip).packed && db.hasClip(it) })
        db.recover()
        studio.produce(db.chapter(ch.id)!!, cfg) {}
        checkMiMo("mimo-v2.5-tts", "小船靠岸了。")
        assertEquals(1, server.requestCount)
    }

    @Test fun presetAndDesignGiveIdenticalLinesDifferentVoiceParameters() = runBlocking {
        val text = "出发吧。"
        val ch = scripted(db.add(Importer.text("双声", "$text\n$text")))
        answer(1)
        answer(2)
        Studio(db, api, interval = 0).produce(ch, options(MiMoMode.PRESET)) {}
        val voices = List(2) {
            checkMiMo("mimo-v2.5-tts", text).getJSONObject("audio").getString("voice")
        }
        assertEquals(2, voices.filter { it.isNotBlank() }.distinct().size)
        assertEquals(2, db.lines(ch.id).map { it.clip }.distinct().size)
        val other = "回来啦。"
        val next = scripted(db.add(Importer.text("归来", "$other\n$other")))
        answer(3)
        answer(4)
        Studio(db, api, interval = 0).produce(next, options(MiMoMode.DESIGN)) {}
        val prompts = List(2) {
            val body = checkMiMo("mimo-v2.5-tts-voicedesign", other)
            assertFalse(body.getJSONObject("audio").has("voice"))
            val user = body.getJSONArray("messages").getJSONObject(0)
            assertEquals("user", user.getString("role"))
            user.getString("content")
        }
        assertEquals(2, prompts.filter { it.isNotBlank() }.distinct().size)
        assertEquals(4, server.requestCount)
    }

    @Test fun cloneKeepsPerRoleWavesAcrossVolumesAndPlaybackSessions() = runBlocking {
        Vault(app).save(Options(autoMp3 = true))
        val cfg = options(MiMoMode.CLONE)
        val books = (1..2).map { db.add(Importer.text("小路 $it", "第$it 天出发。\n第$it 天归来。")) }
        db.saveSeries(Series(0, "小路", books))
        val references = mutableMapOf<String, String>()
        answer(1)
        answer(2)
        for ((index, book) in books.withIndex()) {
            val ch = scripted(book)
            answer(3)
            answer(4)
            Studio(db, api, interval = 0).bufferChapter(db, AutoTarget(ch, 1), cfg, emptyList()) {}
            db.autoMp3.drain()
            assertTrue(db.lines(ch.id).all { db.recording(it.clip).packed })
            if (index == 0) assertNotEquals(checkSample(), checkSample())
            for (line in db.lines(ch.id)) {
                val body = checkMiMo("mimo-v2.5-tts-voiceclone", line.text)
                val uri = body.getJSONObject("audio").getString("voice")
                assertTrue(uri.startsWith("data:audio/wav;base64,"))
                hubPcm(Base64.getDecoder().decode(uri.substringAfter(','))).checkSample()
                assertTrue(db.hasClip(line))
                if (index == 0) references[line.role] = uri else assertTrue(uri == references[line.role])
            }
            assertTrue(db.chapter(ch.id)!!.done)
        }
        assertEquals(2, references.values.distinct().size)
        assertEquals(6, server.requestCount)
    }

    @Test fun separateReaderReceivesMiMoWaveAndTranscriptWithoutSharingCredentials() = runBlocking {
        val text = "只让朗读接口读这一句。"
        val ch = scripted(db.add(Importer.text("信件", text)))
        val cfg = options(MiMoMode.PRESET).copy(
            provider = CustomSpeech,
            custom = CustomTts(ApiAccess("$base/read", "fixture-reader"), "reader", template = REFERENCE_TEMPLATE),
            samples = samples,
        )
        answer(2)
        replies.add(MockResponse().setBody(Buffer().write(wave(3))))
        Studio(db, api, interval = 0).produce(ch, cfg) {}
        checkSample()
        val reader = request()
        assertEquals("/read", reader.path)
        assertEquals("Bearer fixture-reader", reader.getHeader("Authorization"))
        val body = JSONObject(reader.body.readUtf8())
        assertEquals(text, body.getString("input"))
        assertEquals(stockVoiceSample("Chinese"), body.getString("reference_text"))
        assertArrayEquals(wave(2), Base64.getDecoder().decode(body.getString("reference_audio")))
        assertEquals(2, server.requestCount)
        assertTrue(db.chapter(ch.id)!!.done)
    }

    @Test fun quotaRejectionUsesOnlyTheConfiguredBackupForSamples() = runBlocking {
        val cfg = options(MiMoMode.CLONE).copy(samples = samples.copy(
            fallback = SampleSource.CUSTOM,
            custom = CustomTts(ApiAccess("$base/free", "fixture-backup"), voice = "speaker", price = "0"),
        ))
        replies.add(MockResponse().setResponseCode(429))
        replies.add(MockResponse().setBody(Buffer().write(wave(1))))
        val v = CustomReferences(app).make(api, cfg, actors.first(), "Chinese", cfg.tts.solo(), emptyList()) {}
        checkSample()
        val backup = request()
        assertEquals("/free", backup.path)
        assertEquals("Bearer fixture-backup", backup.getHeader("Authorization"))
        assertEquals(2, server.requestCount)
        assertTrue(CustomReferences(app).available(cfg.voiceScope, v.ref))
    }

    @Test fun lengthRetriesOnlyTheAffectedTextAndDiscardsPartialAudio() = runBlocking {
        val cfg = options(MiMoMode.PRESET)
        val text = "清晨的天边露出第一缕阳光，屋后的树梢上落着两只小鸟。"
        val request = cfg.provider.render(Cue(1, text), "compare", cfg)
        answer(3, finish = "length")
        answer(1)
        answer(2)
        val result = cfg.provider.synthesize(api, request, cfg)
        assertArrayEquals(hubPcm(wave(1)).bytes + hubPcm(wave(2)).bytes, hubPcm(result).bytes)
        val posts = List(3) { JSONObject(server.takeRequest().body.readUtf8()) }
        val texts = posts.map { it.getJSONArray("messages").getJSONObject(1).getString("content") }
        assertEquals(texts.first(), texts.drop(1).joinToString(""))
        assertTrue(texts[1].endsWith("，"))
        assertEquals(1, posts.map { it.getJSONObject("audio").toString() }.distinct().size)
        assertEquals(texts.first(), request.body.getJSONArray("messages").getJSONObject(1).getString("content"))
    }

    @Test fun refusalAndQuotaErrorsDoNotTriggerSplitsOrExposeTheResponse() = runBlocking {
        val cfg = options(MiMoMode.PRESET)
        val request = cfg.provider.render(Cue(1, "一个很长的测试句子，不应该因审核失败而分成两个请求。"), "compare", cfg)
        answer(1, finish = "content_filter")
        suspend fun failure() = runCatching { cfg.provider.synthesize(api, request, cfg) }.exceptionOrNull()!!.message!!
        assertTrue("内容审核" in failure())
        replies.add(MockResponse().setBody("""{"error":{"code":"invalid_api_key","message":"secret"}}"""))
        val key = failure()
        assertTrue("鉴权" in key && "secret" !in key)
        replies.add(MockResponse().setBody("""{"error":{"code":429}}"""))
        assertTrue("限流" in failure())
        replies.add(MockResponse().setBody("""{"choices":[]}"""))
        assertTrue("未返回合成结果" in failure())
        assertEquals(4, server.requestCount)
    }

    @Test fun malformedOrTruncatedAudioRequiresExplicitResume() = runBlocking {
        val text = "雨停了。"
        val ch = scripted(db.add(Importer.text("河边", text)))
        val cfg = options(MiMoMode.PRESET)
        replies.add(MockResponse().setBody("""{"choices":[{"message":{"audio":{"data":"bm90LWF1ZGlv"}}}]}"""))
        suspend fun render() = Studio(db, api, interval = 0).produce(db.chapter(ch.id)!!, cfg) {}
        assertTrue(runCatching { render() }.isFailure)
        assertEquals(1, server.requestCount)
        assertFalse(db.hasClip(db.lines(ch.id).single()))
        answer(2, finish = "length")
        assertTrue(runCatching { render() }.isFailure)
        assertEquals(2, server.requestCount)
        assertFalse(db.hasClip(db.lines(ch.id).single()))
        answer(1)
        render()
        assertEquals(3, server.requestCount)
        assertTrue(db.chapter(ch.id)!!.done)
    }

    @Test fun exhaustedPresetPoolFailsBeforeSendingProseOrBindingDuplicateVoices() = runBlocking {
        val cfg = options(MiMoMode.PRESET)
        val cast = (1..mimoVoices.size + 1).map { Actor("行人$it") }
        val lines = cast.mapIndexed { i, a -> Cue(i + 1, "第${i + 1}句。", a.name) }
        val book = db.add(Importer.text("交谈", lines.joinToString("\n") { it.text }))
        val ch = db.chapters(book).single()
        db.append(ch, Page(cast, lines), lines.size)
        assertTrue(runCatching {
            Studio(db, api, interval = 0).produce(db.chapter(ch.id)!!, cfg) {}
        }.isFailure)
        assertEquals(0, server.requestCount)
        assertTrue(db.cast(book).none { it.hubBinding(cfg.voiceScope).isNotBlank() })
    }

    @Test fun keyIsEncryptedAndTheSelectedModelSurvivesExplicitServiceBackup() {
        val vault = Vault(app) { SecretKeySpec(ByteArray(16) { 3 }, "AES") }
        val services = ArchiveServices(vault, EngineStore(app))
        val cfg = withMiMoText(MiMoMode.CLONE, "mimo-v2.6-pro-ultraspeed")
        vault.save(cfg)
        val stored = app.getSharedPreferences("options", 0).all.toString()
        assertFalse(cfg.mimo.key in stored || cfg.openAi.access.key in stored)
        val backup = checkNotNull(services.collect())
        vault.save(Options())
        for (edit in services.prepare(backup)) assertTrue(edit.commit())
        val restored = vault.read()
        assertTrue(restored.usesMimo && restored.speechReady)
        assertTrue(restored.llmReady)
        assertEquals(TextApi.MIMO, restored.textApi)
        assertEquals(cfg.mimo.chat, restored.chat)
        assertEquals(cfg.openAi, restored.copy(textApi = TextApi.OPENAI).chat)
        assertEquals(cfg.mimo, restored.mimo)
        assertEquals(cfg.samples, restored.samples)
        val missing = cfg.copy(mimo = cfg.mimo.copy(key = ""))
        assertFalse(missing.speechReady)
        assertFalse(missing.llmReady)
        assertTrue(missing.copy(textApi = TextApi.OPENAI).llmReady)
        assertTrue(runCatching { samples.validate(missing) }.isFailure)
        assertTrue(runCatching { vault.save(cfg.copy(mimo = cfg.mimo.copy(key = "bad key"))) }.isFailure)
        assertTrue(runCatching { vault.save(cfg.copy(mimo = cfg.mimo.copy(voice = "unknown"))) }.isFailure)
        assertTrue(runCatching { vault.save(cfg.copy(mimo = cfg.mimo.copy(textModel = "unknown"))) }.isFailure)
        assertTrue(runCatching { cfg.copy(direction = cfg.mimo.key).validateApiSecrets() }.isFailure)
        assertEquals(0, server.requestCount)
    }
}
