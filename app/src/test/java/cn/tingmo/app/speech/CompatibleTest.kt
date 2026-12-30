package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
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
class CompatibleTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private val server = MockWebServer()
    private val origin
        get() = "http://127.0.0.1:" + server.port

    private val cloud
        get() = Cloud(ds = origin + "/wrong", moss = origin + "/wrong")

    private val wave = Pcm(24000, ByteArray(48000), -1).wav()
    private val tts
        get() =
            CustomTts(
                ApiAccess(
                    origin + "/speak",
                    "speech-credential",
                    "自定请求头",
                    "X-App-Id",
                    """{"x-zone":"east"}""",
                ),
                model = "voice-1",
                voice = "old",
                template = RICH_TEMPLATE,
                price = "2",
            )

    private val cfg
        get() =
            Options(
                provider = CustomSpeech,
                custom = tts,
                llm = "native-key",
                moss = "native-moss",
                textApi = TextApi.OPENAI,
                openAi =
                    ChatEndpoint(
                        ApiAccess(origin + "/proxy/v1/", "open-credential"),
                        "compatible",
                        modernLimit = true,
                        limit = "500",
                        input = "2",
                        output = "4",
                        cached = "1",
                    ),
                anthropic =
                    ChatEndpoint(
                        ApiAccess(origin, "claude-credential", "x-api-key"),
                        "messages-model",
                        temperature = true,
                        input = "4",
                        output = "10",
                        cached = "2",
                        write = "8",
                    ),
            )

    private fun json(raw: String) = server.enqueue(MockResponse().setBody(raw))

    private fun audio() = server.enqueue(MockResponse().setBody(Buffer().write(wave)))

    private fun take(path: String) =
        checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).also {
            assertEquals(path, it.path)
            assertEquals(origin, "http://" + it.getHeader("Host"))
            assertEquals("POST", it.method)
            assertTrue(it.getHeader("Content-Type")!!.startsWith("application/json"))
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
    fun timeoutOverridesAreIsolatedAndPreserveTransportDefaults() {
        val base = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS).build()
        assertSame(base, base.withModelTimeout(0))
        val slow = base.withModelTimeout(3600)
        assertEquals(3600000, slow.callTimeoutMillis)
        assertEquals(3600000, slow.readTimeoutMillis)
        assertEquals(3600000, slow.writeTimeoutMillis)
        assertEquals(base.connectTimeoutMillis, slow.connectTimeoutMillis)
        assertSame(base.connectionPool, slow.connectionPool)
        assertSame(base.dispatcher, slow.dispatcher)
        assertEquals(30000, base.readTimeoutMillis)
        assertEquals(45000, base.callTimeoutMillis)
    }

    @Test
    fun nativeProvidersUseTheirOwnReadAndCallTimeoutWithoutChangingLookups() = runBlocking {
        val limits = java.util.concurrent.ConcurrentLinkedQueue<Pair<Int, Long>>()
        val api = Cloud(OkHttpClient.Builder().addInterceptor { chain ->
            limits.add(chain.readTimeoutMillis() to
                TimeUnit.NANOSECONDS.toMillis(chain.call().timeout().timeoutNanos()))
            throw java.io.IOException("offline")
        }.build())
        val opts = Options(llm = "text", moss = "voice", llmTimeoutSeconds = 600, ttsTimeoutSeconds = 900)
        val cue = Cue(1, "晚安。")
        val req = MossSpeech.render(cue, "narrator", opts)
        runCatching { api.mark(listOf(Segment(1, cue.text, false)), emptyList(), emptyList(), opts) {} }
        runCatching { MossSpeech.synthesize(api, req, opts) }
        runCatching { MossSpeech.stream(api, MossSpeech.streaming(req, listOf(cue.text)), opts, RequestGate(0)) {} }
        val fish = opts.copy(provider = FishSpeech, fish = FishSettings("test", voice = "1".repeat(32)))
        runCatching { FishSpeech.synthesize(api, FishSpeech.render(cue, fish.soloBinding(), fish), fish) }
        runCatching { api.balance(opts.llm) }
        assertEquals(
            listOf(600000 to 600000L, 900000 to 900000L, 900000 to 900000L, 900000 to 900000L, 10000 to 0L),
            limits.toList(),
        )
    }

    @Test
    fun delayedLocalScriptAndVoiceUseOnlyTheirOwnLimit() = runBlocking {
        val shortText = cfg.copy(llmTimeoutSeconds = 1, ttsTimeoutSeconds = 5)
        val shortVoice = cfg.copy(llmTimeoutSeconds = 5, ttsTimeoutSeconds = 1)
        val req = CustomSpeech.render(Cue(1, "你好。"), tts.solo().encode(), shortVoice)
        val page = JSONObject.quote("""{"last":1,"r":[],"m":[],"d":[]}""")
        suspend fun script(options: Options) {
            server.enqueue(MockResponse().setHeadersDelay(1400, TimeUnit.MILLISECONDS)
                .setBody("""{"choices":[{"finish_reason":"stop","message":{"content":$page}}]}"""))
            cloud.mark(listOf(Segment(1, "你好。", false)), emptyList(), emptyList(), options) {}
        }
        suspend fun speech(options: Options): ByteArray {
            server.enqueue(MockResponse().setHeadersDelay(1400, TimeUnit.MILLISECONDS)
                .setBody(Buffer().write(wave)))
            return CustomSpeech.synthesize(cloud, req, options)
        }
        val textFailure = runCatching { script(shortText) }.exceptionOrNull()
        assertTrue(textFailure is NetworkDrop && textFailure.uncertain && textFailure.timedOut)
        assertEquals("请求超时", textFailure!!.productionReason())
        assertArrayEquals(wave, speech(shortText))
        script(shortVoice)
        val voiceFailure = runCatching { speech(shortVoice) }.exceptionOrNull()
        assertTrue(voiceFailure is NetworkDrop && voiceFailure.uncertain && voiceFailure.timedOut)
        assertEquals("请求超时", java.io.IOException(voiceFailure).productionReason())
        assertEquals(4, server.requestCount)
    }

    @Test
    fun cancellingSlowSynthesisDoesNotWaitForTimeoutOrResubmit() = runBlocking {
        val options = cfg.copy(ttsTimeoutSeconds = 3600)
        val req = CustomSpeech.render(Cue(1, "你好。"), tts.solo().encode(), options)
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            CustomSpeech.synthesize(cloud, req, options)
        }
        take("/speak")
        withTimeout(2000) { job.cancelAndJoin() }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun timeoutPreferencesRoundTripWithoutKeysAndRejectCorruptBackup() {
        val vault = Vault(app)
        assertEquals(0, vault.read().llmTimeoutSeconds)
        assertEquals(0, vault.read().ttsTimeoutSeconds)
        val spec = ArchiveSpec(library = false, audio = false, keys = false)
        val old = ArchiveSettings.collect(app, spec)
        vault.save(Options(llmTimeoutSeconds = 600, ttsTimeoutSeconds = 1800))
        val saved = ArchiveSettings.collect(app, spec)
        ArchiveSettings.apply(app, spec, old)
        assertEquals(0, vault.read().llmTimeoutSeconds)
        assertEquals(0, vault.read().ttsTimeoutSeconds)
        ArchiveSettings.apply(app, spec, saved)
        assertEquals(600, vault.activeOptions().llmTimeoutSeconds)
        assertEquals(1800, vault.activeOptions().ttsTimeoutSeconds)
        for (bad in listOf(-1, 3601, "600")) {
            saved.getJSONObject("options").put("ttsTimeoutSeconds", bad)
            assertTrue(runCatching { ArchiveSettings.apply(app, spec, saved, dryRun = true) }.isFailure)
        }
        assertEquals(1800, vault.read().ttsTimeoutSeconds)
    }

    @Test
    fun openAiMarksChapterAndCountsCachedInputOnce() = runBlocking {
        val text = """{"last":1,"r":[],"m":[],"d":[[1,"银行","yin2 hang2"]]}"""
        json(
            """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(text)}}}],"usage":{"prompt_tokens":100,"prompt_tokens_details":{"cached_tokens":32},"completion_tokens":3}}"""
        )
        val bills = mutableListOf<Charge>()
        val page =
            cloud.mark(listOf(Segment(1, "路过银行。", false)), emptyList(), emptyList(), cfg) {
                bills += it
            }
        assertEquals("yin2 hang2", page.lines.single().hints.readings.single().second)
        val r = take("/proxy/v1/chat/completions")
        assertEquals("Bearer open-credential", r.getHeader("Authorization"))
        assertNull(r.getHeader("x-api-key"))
        val body = JSONObject(r.body.readUtf8())
        assertEquals("compatible", body.getString("model"))
        assertEquals("json_object", body.getJSONObject("response_format").getString("type"))
        assertEquals("system", body.getJSONArray("messages").getJSONObject(0).getString("role"))
        assertFalse(
            body.has("thinking") ||
                body.has("temperature") ||
                body.has("max_tokens") ||
                body.getBoolean("stream")
        )
        assertTrue(body.getInt("max_completion_tokens") <= 500)
        val charge = bills.single()
        assertEquals("OpenAI", charge.meter.provider)
        assertEquals(103L, charge.quantity)
        assertEquals(180.0 / 1e6, charge.high, 1e-10)
        assertTrue(charge.sentAt > 0)
    }

    @Test
    fun anthropicDescribesRolesWithSystemAndTextBlocks() = runBlocking {
        val desc = "沉稳从容的年轻男声，语速稍慢，吐字清晰。"
        val text = """{"voices":[[1,"$desc"]]}"""
        json(
            """{"stop_reason":"end_turn","content":[{"type":"thinking","thinking":"ignored"},{"type":"text","text":${JSONObject.quote(text)}}],"usage":{"input_tokens":10,"cache_read_input_tokens":100,"cache_creation_input_tokens":20,"output_tokens":5}}"""
        )
        val actor = Actor("小星", voice = "hidden-moss")
        val bills = mutableListOf<Charge>()
        val brief =
            cloud.describe(
                listOf(VoiceDirector.context(actor, listOf(Cue(1, "早上好。", actor.name)))),
                listOf(actor),
                cfg.copy(textApi = TextApi.ANTHROPIC),
            ) {
                bills += it
            }
        assertEquals(desc, brief[actor.name])
        val r = take("/v1/messages")
        assertEquals("claude-credential", r.getHeader("x-api-key"))
        assertEquals("2023-06-01", r.getHeader("anthropic-version"))
        assertNull(r.getHeader("Authorization"))
        val body = JSONObject(r.body.readUtf8())
        assertEquals("messages-model", body.getString("model"))
        assertTrue(body.getString("system").contains("JSON"))
        assertEquals("user", body.getJSONArray("messages").getJSONObject(0).getString("role"))
        assertTrue(body.has("temperature") && body.getInt("max_tokens") > 0)
        assertFalse(
            body.has("response_format") ||
                body.has("thinking") ||
                body.toString().contains(actor.voice)
        )
        assertEquals(135L, bills.single().quantity)
        assertEquals(450.0 / 1e6, bills.single().high, 1e-10)
    }

    @Test
    fun billingSurvivesTruncationAndMissingUsageIsUnknown() = runBlocking {
        val rows = mutableListOf<Charge>()
        json(
            """{"stop_reason":"max_tokens","content":[],"usage":{"input_tokens":10,"output_tokens":5}}"""
        )
        val reply = runCatching {
            ChatCompatibility.complete(
                JSONObject("""{"messages":[]}"""),
                cfg.copy(textApi = TextApi.ANTHROPIC),
            ) {
                rows += it
            }
        }
        assertTrue(reply.exceptionOrNull() is MarkError)
        assertEquals(15L, rows.single().quantity)
        val b = CompatibleBilling(TextApi.OPENAI, cfg.openAi.copy(input = ""))
        assertEquals(UsageOrigin.UNKNOWN, b.receipt("model", cfg.prices, JSONObject(), 10).origin)
        val usage = JSONObject("""{"usage":{"prompt_tokens":200,"completion_tokens":8}}""")
        val charge = b.receipt("model", cfg.prices, usage, 10)
        assertEquals(UsageOrigin.UNPRICED, charge.origin)
        assertEquals(208L, charge.quantity)
        assertTrue(charge.incomplete)
        val cheap = cfg.copy(openAi = cfg.openAi.copy(input = ""), allowance = Allowance(1.0))
        assertTrue(runCatching { ChatCompatibility.probe(cheap) }.isFailure)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun retryOnlyRateRejectionsAndRetainBudgetForUnknownResults() = runBlocking {
        val access = tts.access
        val payload = JSONObject().put("text", "晚安。")
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
        audio()
        val reply = CompatibleHttp.post(access, apiEndpoint(access.url), payload, "自定义")
        assertArrayEquals(wave, reply.bytes)
        assertEquals(2, server.requestCount)
        assertEquals(take("/speak").body.readUtf8(), take("/speak").body.readUtf8())
        val budget = Allowance(1.0)
        val options = cfg.copy(allowance = budget)
        server.enqueue(MockResponse().setResponseCode(429))
        val quota = runCatching { ChatCompatibility.probe(options) }.exceptionOrNull()
        assertEquals(429, (quota as ServiceError).code)
        assertEquals(0.0, budget.total, 1e-8)
        assertEquals(3, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setResponseCode(400))
        val gateway = runCatching { ChatCompatibility.probe(options) }.exceptionOrNull()
        assertEquals(503, (gateway as ServiceError).code)
        assertTrue(budget.total > 0.0)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun typedSlotsAreEscapedAndExpandedExactlyOnce() {
        val raw =
            """{"items":[{"phrase":"{{role}}: {{text}}","details":["{{readings}}","{{pauses}}","{{speed}}","{{is_narrator}}","{{mood_id}}","{{pause_ms}}"]}],"lang":"{{lang}}","desc":"{{prompt}}"}"""
        val options = cfg.copy(custom = tts.copy(template = raw))
        val line =
            Cue(
                2,
                "银行，真近。",
                "小星",
                2,
                5,
                hints = LineHints(listOf(3 to 2), listOf("银行" to "yin2 hang2")),
            )
        val voice = CustomVoice("abc", "引号\"和换行\n{{text}}").encode()
        val body = CustomSpeech.render(line, voice, options).body
        assertEquals("zh", body.getString("lang"))
        assertEquals("引号\"和换行\n{{text}}", body.getString("desc"))
        val obj = body.getJSONArray("items").getJSONObject(0)
        assertEquals("小星: 银行，真近。", obj.getString("phrase"))
        val d = obj.getJSONArray("details")
        assertEquals("yin2 hang2", d.getJSONArray(0).getJSONObject(0).getString("pinyin"))
        assertEquals(200, d.getJSONArray(1).getJSONObject(0).getInt("ms"))
        assertTrue(d.get(2) is Number && d.get(3) == false && d.get(4) == 2 && d.get(5) == 500)
        for (s in
            listOf(
                """{"text":"{{input}}{{text}}"}""",
                """{"input":"{{wrong}}"}""",
                "{}",
                """{"authorization":"{{input}}"}""",
                """{"{{name}}":"{{input}}"}""",
            )) {
            assertTrue(s, runCatching { tts.copy(template = s).validate() }.isFailure)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun responsePathsAndNoRedirectsOrUrlFetching() = runBlocking {
        val options = cfg.copy(custom = tts.copy(response = "data.0.bytes"))
        val req = CustomSpeech.render(Cue(1, "你好。"), tts.solo().encode(), options)
        suspend fun send() = CustomSpeech.synthesize(cloud, req, options)
        json(
            """{"data":[{"bytes":"data:audio/wav;base64,${Base64.getEncoder().encodeToString(wave)}"}]}"""
        )
        assertArrayEquals(wave, send())
        val r = take("/speak")
        assertEquals("speech-credential", r.getHeader("X-App-Id"))
        assertEquals("east", r.getHeader("x-zone"))
        assertNull(r.getHeader("Authorization"))
        assertFalse(r.body.readUtf8().contains("credential"))
        json("""{"data":[{"bytes":"$origin/wrong"}]}""")
        assertTrue(runCatching { send() }.isFailure)
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", origin + "/wrong"))
        assertTrue(runCatching { send() }.exceptionOrNull() is ServiceError)
        server.enqueue(MockResponse().setResponseCode(403).setBody("secret text"))
        assertFalse(runCatching { send() }.exceptionOrNull()!!.message!!.contains("secret text"))
        assertEquals(4, server.requestCount)
    }

    @Test
    fun bindingsSurviveChaptersAndRevoiceOnlyTouchesMatchingScope() = runBlocking {
        Library(app).use { db ->
            val book =
                db.add(Manuscript("等雨", "", "TXT", listOf(Part("一", "天晴了。"), Part("二", "下雨了。"))))
            val chapters = db.chapters(book)
            val actor = Actor("小星", voice = "moss", style = "沉稳")
            db.actors(book, listOf(actor))
            val studio = Studio(db, cloud, interval = 0)
            for (ch in chapters) {
                db.append(ch, Page(emptyList(), listOf(Cue(1, db.body(ch.id), actor.name))), 1)
                audio()
                studio.produce(
                    db.chapter(ch.id)!!,
                    cfg.copy(custom = tts.copy(voice = if (ch.no == 1) "old" else "other")),
                ) {}
                assertEquals("old", JSONObject(take("/speak").body.readUtf8()).getString("voice"))
                assertEquals(1000L, db.chapter(ch.id)!!.duration)
                assertTrue(db.chapter(ch.id)!!.sameEngine(cfg))
                assertFalse(db.chapter(ch.id)!!.sameEngine(cfg.copy(provider = MossSpeech)))
                assertFalse(
                    db.chapter(ch.id)!!.sameEngine(cfg.copy(custom = tts.copy(model = "other")))
                )
                studio.produce(db.chapter(ch.id)!!, cfg) {}
            }
            assertEquals(2, server.requestCount)
            val bound = db.cast(book).single { it.name == actor.name }
            assertEquals("moss", bound.voice)
            db.changeActor(
                book,
                bound.withHubBinding(cfg.voiceScope, CustomVoice("new", "轻松").encode()),
            )
            assertTrue(db.revoiceCounts(book, false, db.cast(book)).isEmpty())
            val plan = db.revoicePlan(book, actor.name, cfg)
            assertEquals(2, plan.count)
            assertTrue(plan.estimate > 0)
            audio()
            audio()
            studio.revoice(book, actor.name, plan.signature, cfg) {}
            repeat(2) {
                assertEquals("new", JSONObject(take("/speak").body.readUtf8()).getString("voice"))
            }
            assertTrue(db.revoiceCounts(book, true, db.cast(book), cfg.voiceScope).isEmpty())
            assertEquals(4, server.requestCount)
            assertEquals("自定义 TTS", db.charges(book).byMeter().single().meter.provider)
        }
    }

    @Test
    fun markedSpeechAndGeneratedDirectionReachTemplateAndPageResume() = runBlocking {
        fun reply(text: String) =
            json(
                """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(text)}}}],"usage":{"prompt_tokens":15,"completion_tokens":4}}"""
            )
        val words = "从这里出发，明天就能到重庆！"
        val brief = "明快的青年男声，标准普通话，语调有活力。"
        val options = cfg.copy(custom = tts.copy(describe = true))
        Library(app).use { db ->
            val book =
                db.add(
                    Manuscript(
                        "出发",
                        "",
                        "TXT",
                        listOf(Part("一", "「$words」"), Part("二", "「这里就是重庆了！」")),
                    )
                )
            val chapters = db.chapters(book)
            val studio = Studio(db, cloud, interval = 0)
            chapters.forEachIndexed { index, ch ->
                reply(
                    """{"last":1,"r":[["小星","male","adult","活泼",[],1]],"m":[[1,"小星",1,2,0]],"d":[[1,"重庆","chong2 qing4"]]}"""
                )
                if (index == 0) reply("""{"voices":[[1,"$brief"]]}""")
                audio()
                db.beginPage(ch.id)
                studio.produce(db.chapter(ch.id)!!, options, fromCue = 1) {}
                db.endPage(ch.id)
                assertTrue(db.playableCue(ch.id, 1))
                assertEquals(0, db.pageListenPlan(ch.id, 0).missing)
                repeat(if (index == 0) 2 else 1) {
                    val r = take("/proxy/v1/chat/completions")
                    assertEquals("Bearer open-credential", r.getHeader("Authorization"))
                    assertFalse(r.body.readUtf8().contains("speech-credential"))
                }
                val r = take("/speak")
                assertNull(r.getHeader("Authorization"))
                val body = JSONObject(r.body.readUtf8())
                assertEquals("小星", body.getString("speaker"))
                assertEquals("$brief，用喜悦的语气朗读", body.getString("instructions"))
                assertEquals("重庆", body.getJSONArray("readings").getJSONObject(0).getString("word"))
                if (index == 0) assertEquals(words, body.getString("text"))
            }
            assertEquals(5, server.requestCount)
            assertEquals(
                setOf("OpenAI", "自定义 TTS"),
                db.charges(book).byMeter().map { it.meter.provider }.toSet(),
            )
        }
    }

    @Test
    fun probeHonorsCompatibilitySwitchesAndAcceptsFencedJson() = runBlocking {
        val opt =
            cfg.copy(
                openAi =
                    cfg.openAi.copy(
                        jsonMode = false,
                        modernLimit = false,
                        access = cfg.openAi.access.copy(key = ""),
                    )
            )
        json(
            """{"choices":[{"finish_reason":"stop","message":{"content":[{"type":"text","text":"```json\n{\"ok\":true}\n```"}]}}]}"""
        )
        assertTrue(ChatCompatibility.probe(opt).contains("JSON 正常"))
        val req = take("/proxy/v1/chat/completions")
        assertNull(req.getHeader("Authorization"))
        val body = JSONObject(req.body.readUtf8())
        assertFalse(body.has("response_format"))
        assertEquals(128, body.getInt("max_tokens"))
        json("""{"choices":[{"finish_reason":"stop","message":{"content":"{}{}"}}]}""")
        assertTrue(runCatching { ChatCompatibility.probe(opt) }.exceptionOrNull() is MarkError)
    }

    @Test
    fun separateProfilesArePrivateAndChangingAuthorityClearsSecret() {
        val a = tts.access
        assertTrue(a.address(origin + "/other").key.isEmpty())
        assertTrue(a.method("Bearer").key.isEmpty())
        assertFalse(a.toString().contains(a.key) || a.encode().toString().contains(a.key))
        for (url in
            listOf(
                "http://example.org",
                "https://key@host/",
                "https://example.org?a=b",
                "file:///etc",
                "http://127.0.0.2/",
            )) assertTrue(runCatching { apiEndpoint(url) }.isFailure)
        for (field in
            listOf("X-Api-Key", "Authorization", "Host", "Content-Length", "x-app-id")) assertTrue(
            runCatching { a.copy(headers = """{"$field":"x"}""").fields() }.isFailure
        )
        val base = cfg.openAi.copy(access = ApiAccess("https://mock.example/v1/chat/completions/"))
        assertEquals("/v1/chat/completions", base.endpoint(TextApi.OPENAI).encodedPath)
        val vault = Vault(app)
        val settings =
            cfg.copy(
                moss = "",
                llm = "",
                openAi = base,
                custom = tts.copy(access = a.copy(key = "")),
                anthropic = cfg.anthropic.copy(access = cfg.anthropic.access.copy(key = "")),
            )
        vault.save(settings)
        assertEquals(settings, vault.read())
        vault.save(settings.copy(provider = MossSpeech, textApi = TextApi.DEEPSEEK))
        assertEquals(settings, vault.read().copy(provider = CustomSpeech, textApi = TextApi.OPENAI))
        val backup =
            ArchiveSettings.collect(
                    app,
                    ArchiveSpec(settings = true, library = false, audio = false),
                )
                .toString()
        assertFalse(
            backup.contains("mock.example") ||
                backup.contains("127.0.0.1") ||
                backup.contains("voice-1")
        )
        assertEquals(0, server.requestCount)
    }
}
