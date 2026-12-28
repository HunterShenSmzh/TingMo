package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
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
class SampleSourcesTest {
    private val server = MockWebServer()
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var db: Library
    private lateinit var api: Cloud
    private val addr get() = "127.0.0.1:" + server.port
    private val base get() = "http://$addr"
    private val actor = Actor("林夏", "female", "adult", "正文秘密", priority = 1)
    private val other = Actor("老方", "male", "elder", "正文二", priority = 1)
    private val ids = (1..3).map { it.toString().repeat(32) }
    private val source get() = SampleSettings(
        primary = SampleSource.FISH,
        fallback = SampleSource.CUSTOM,
        fishIds = ids.joinToString("\n"),
        custom = CustomTts(
            access = ApiAccess("$base/free", "sample-secret"),
            model = "selector", template = SAMPLE_TEMPLATE,
            voicePool = "iris\nrose\njade", price = "0",
        ),
    )
    private val cfg get() = Options(
        provider = CustomSpeech,
        custom = CustomTts(ApiAccess("$base/read", "reader-secret"), "reader", template = REFERENCE_TEMPLATE),
        fish = FishSettings(key = "fish-secret", model = FishModel.S3, design = true),
        samples = source,
    )

    @Before fun setup() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        db = Library(app)
        api = Cloud(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
            .readTimeout(3, TimeUnit.SECONDS).addInterceptor { c ->
                val r = c.request()
                val query = r.url.encodedQuery?.let { "?$it" }.orEmpty()
                c.proceed(r.newBuilder().url(base + r.url.encodedPath + query).build())
            }.build(), ds = base, moss = "$base/audio")
    }

    @After fun teardown() {
        db.close()
        server.shutdown()
    }

    private fun request() = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
    private fun pcm(k: Int) = Pcm(24000, ByteArray(100800) {
        if (it % 2 == 0) 0 else (if (it % (64 + k * 8) < 32) 30 else -30).toByte()
    }, -1)

    private fun enqueueAudio(audio: ByteArray, mime: String = "audio/wav") {
        server.enqueue(MockResponse().setHeader("Content-Type", mime).setBody(Buffer().write(audio)))
    }

    @Test fun recommendedSourcesFollowReaderAndManualChoicesSurviveSwitchingAndRestart() {
        val options = cfg.copy(moss = "fixture", mimo = MiMoSettings(key = "fixture-mimo", mode = MiMoMode.CLONE),
            samples = SampleSettings(designerAddress = addr))
        fun Options.reader(provider: SpeechProvider) = selectReader(copy(provider = provider))
        val moss = options.reader(MossSpeech)
        assertEquals(SampleSource.MOSS, moss.samples.primary)
        assertFalse(moss.importsSamples)
        assertFalse(Options().restoreSource().importsSamples)
        val imported = moss.chooseSamples(SampleSource.HUB)
        assertTrue(imported.importsSamples)
        val fish = imported.reader(FishSpeech)
        assertEquals(SampleSource.FISH, fish.samples.primary)
        val mimo = fish.reader(MiMoSpeech)
        assertEquals(SampleSource.MIMO, mimo.samples.primary)
        val combo = mimo.chooseSamples(SampleSource.FISH, SampleSource.HUB)
        val hub = combo.reader(HubSpeech)
        assertEquals(SampleSource.BREEZE, hub.samples.primary)
        assertTrue(hub.usesNativeHub)
        val restored = hub.reader(MossSpeech)
        assertEquals(SampleSource.HUB, restored.samples.primary)
        assertTrue(restored.importsSamples)
        val vault = Vault(app) { SecretKeySpec(ByteArray(16) { 7 }, "AES") }
        vault.save(restored)
        assertTrue(vault.read().importsSamples)
        assertEquals(listOf(SampleSource.FISH, SampleSource.HUB), vault.read().reader(MiMoSpeech).samples.sources)
        assertEquals(0, server.requestCount)
    }

    @Test fun hubAutoWithNoReadyModelDoesNotUseMossDesignOrRegistration() = runBlocking {
        val options = Options(moss = "fixture", hub = HubSettings(address = addr))
            .chooseSamples(SampleSource.HUB)
        val vault = Vault(app) { SecretKeySpec(ByteArray(16) { 6 }, "AES") }
        vault.save(options)
        val services = ArchiveServices(vault, EngineStore(app))
        val backup = checkNotNull(services.collect())
        vault.save(Options())
        for (edit in services.prepare(backup)) assertTrue(edit.commit())
        val restored = vault.activeOptions()
        assertEquals(addr, restored.samples.designerAddress)
        assertTrue(restored.importsSamples)
        val book = db.add(Importer.text("日出", "海面亮起来了。"))
        val ch = db.chapters(book).single()
        val lines = listOf(Cue(1, "海面亮起来了。", actor.name))
        db.append(ch, Page(listOf(actor), lines), 1)
        server.enqueue(MockResponse().setBody("[]"))
        val error = runCatching { VoiceCasting(db, api, RequestGate(0)).resolve(ch, lines, restored) {} }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals("/api/instances", request().path)
        assertEquals(1, server.requestCount)
        assertFalse(db.cast(book).single { it.name == actor.name }.designPending)
    }

    @Test fun hubAutoOnlyUsesTheSelectedHubThenRegistersForMossOnce() = runBlocking {
        val options = Options(moss = "moss-test-token", hub = HubSettings(address = "127.0.0.1:9001"),
            samples = SampleSettings(designerAddress = addr)).chooseSamples(SampleSource.HUB)
        val book = db.add(Importer.text("日出", "海面亮起来了。"))
        val ch = db.chapters(book).single()
        val lines = listOf(Cue(1, "海面亮起来了。", actor.name))
        db.append(ch, Page(listOf(actor), lines), 1)
        val inventory = """[{"id":"designer","modelId":"$BREEZE_MODEL","status":"READY"}]"""
        repeat(2) { server.enqueue(MockResponse().setBody(inventory)) }
        server.enqueue(MockResponse().setBody("""{"id":"job1","instanceId":"designer","modelId":"$BREEZE_MODEL"}"""))
        server.enqueue(MockResponse().setBody("""{"id":"job1","modelId":"$BREEZE_MODEL","status":"DONE"}"""))
        enqueueAudio(pcm(2).wav())
        server.enqueue(MockResponse().setBody("""{"id":"sample-id"}"""))
        repeat(2) {
            val cast = VoiceCasting(db, api, RequestGate(0)).resolve(ch, lines, options) {}
            assertEquals("sample-id", cast.getValue(actor.name).voice)
        }
        assertEquals(6, server.requestCount)
        assertEquals("/api/instances", request().path)
        assertEquals("/api/instances", request().path)
        val body = request().body.readUtf8()
        assertTrue(body.contains("designer"))
        assertFalse(body.contains(actor.name))
        assertFalse(body.contains(lines.first().text))
        assertEquals("/api/tasks/job1", request().path)
        assertEquals("/api/history/$BREEZE_MODEL/job1/audio", request().path)
        assertEquals("/audio/voices", request().path)
    }

    @Test fun externalFishSoloReusesSampleAcrossRetries() = runBlocking {
        val options = cfg.copy(provider = FishSpeech, sampleStore = CustomReferences(app))
            .chooseSamples(SampleSource.CUSTOM)
        val book = db.add(Importer.text("日出", "海面亮起来了。"))
        val ch = db.chapters(book).single()
        enqueueAudio(pcm(1).wav())
        repeat(2) {
            val voice = CustomVoice.decode(db.customSoloSample(api, ch, options, "Chinese") {})
            assertTrue(voice.fishReference)
        }
        assertEquals(1, server.requestCount)
    }

    @Test fun fishUsesTheChosenDesignerWithoutNativeDesignCalls() = runBlocking {
        val options = cfg.copy(provider = FishSpeech).chooseSamples(SampleSource.CUSTOM)
        assertTrue(options.speechReady)
        val book = db.add(Importer.text("日出", "海面亮起来了。"))
        val ch = db.chapters(book).single()
        val lines = listOf(Cue(1, "海面亮起来了。", actor.name))
        db.append(ch, Page(listOf(actor), lines), 1)
        enqueueAudio(pcm(1).wav())
        repeat(2) {
            val cast = fishCast(db, api, ch, lines, options) {}
            assertTrue(CustomVoice.decode(cast.getValue(actor.name).voice).fishReference)
        }
        assertEquals("/free", request().path)
        assertEquals(1, server.requestCount)
    }

    @Test fun mossDesignUsesAnonymousWordsAndChargesOnceWithoutRegistering() = runBlocking {
        val cost = mutableListOf<Charge>()
        val options = cfg.copy(moss = "moss-test-token", allowance = Allowance(1.0),
            sampleReceipt = { cost.add(it) }, samples = SampleSettings(primary = SampleSource.MOSS))
        server.enqueue(MockResponse().setBody("""{"status":"SUCCESS","url":"https://cdn.example/preview.wav"}"""))
        enqueueAudio(pcm(2).wav())
        val sample = api.externalSample(options, SampleSource.MOSS, actor, "Chinese", emptySet(), app)
        val sent = request()
        assertEquals("/audio/voice/generations", sent.path)
        val body = JSONObject(sent.body.readUtf8())
        assertFalse(body.getBoolean("create_voice"))
        assertFalse(body.toString().contains(actor.name))
        assertFalse(body.toString().contains(actor.style))
        assertNull(request().getHeader("Authorization"))
        assertArrayEquals(pcm(2).bytes, sample.pcm.bytes)
        assertTrue(cost.single().high > 0)
        assertEquals(cost.single().high, options.allowance!!.total, .000001)
    }

    @Test fun shelfCoversBothHubEndpointsAndEveryBuiltInSpeakerWithoutRequests() {
        val options = cfg.copy(hub = HubSettings(address = "127.0.0.1:9001"),
            samples = SampleSettings(primary = SampleSource.IRODORI, designerAddress = addr))
        options.samples.validate(options)
        val entries = VoiceShelf(app).catalog(db, options).filter { it.origin.startsWith("Hub:") }
        val presets = HubModels.speech.flatMap { m -> m.voices.map { m.id to it } }
        assertTrue(presets.isNotEmpty())
        for (address in options.shelfHubs) {
            assertEquals(presets, entries.filter { it.owner == address.digest() }.map { it.origin.removePrefix("Hub:") to it.id })
        }
        assertEquals(presets.size * 2, entries.distinctBy { it.key }.size)
        assertEquals(0, server.requestCount)
    }

    @Test fun breezeDesignFeedsAnIndependentReferenceReader() = runBlocking {
        val options = cfg.copy(hub = HubSettings(address = "127.0.0.1:9001", modelId = "index_tts2"),
            samples = SampleSettings(primary = SampleSource.BREEZE, designerAddress = addr), sampleStore = CustomReferences(app))
        options.samples.validate(options)
        server.enqueue(MockResponse().setBody("""[{"id":"designer","modelId":"$BREEZE_MODEL","status":"READY"}]"""))
        server.enqueue(MockResponse().setBody("""{"id":"job1","instanceId":"designer","modelId":"$BREEZE_MODEL"}"""))
        server.enqueue(MockResponse().setBody("""{"id":"job1","modelId":"$BREEZE_MODEL","status":"DONE"}"""))
        enqueueAudio(pcm(1).wav())
        val store = checkNotNull(options.sampleStore)
        val v = store.make(api, options, actor, "Chinese", options.tts.solo(), emptyList()) {}
        assertTrue(store.available(options.voiceScope, v.ref))
        assertEquals("/api/instances", request().path)
        val body = request().body.readUtf8()
        assertTrue(body.contains("designer"))
        assertFalse(body.contains(actor.name))
        assertFalse(body.contains(actor.style))
        assertEquals("/api/tasks/job1", request().path)
        assertEquals("/api/history/$BREEZE_MODEL/job1/audio", request().path)
        enqueueAudio(pcm(2).wav())
        val spoken = CustomSpeech.render(Cue(1,"书中的一句话。"), v.encode(), options)
        CustomSpeech.synthesize(api, spoken, options)
        val sent = request()
        assertEquals("/read", sent.path)
        assertTrue(sent.body.readUtf8().contains(Base64.getEncoder().encodeToString(pcm(1).wav())))
    }

    @Test fun localNarratorNeedsNeitherAnAutomaticDesignerNorAPublicFishId() {
        val shelf = VoiceShelf(app)
        val v = shelf.importSample("试音", pcm(2), "固定样句")
        val vault = Vault(app) { SecretKeySpec(ByteArray(16) { 7 }, "AES") }
        for (reader in listOf(cfg, cfg.copy(provider = FishSpeech))) {
            val scope = reader.voiceScope
            val local = reader.copy(samples = SampleSettings(narrators = mapOf(scope to v.key)))
            assertTrue(runCatching { vault.save(local) }.isFailure)
            shelf.choose(v, local.referenceDestination)
            vault.save(local)
            val read = vault.read()
            assertTrue(read.speechReady)
            assertEquals(v.key, read.shelfNarrator(shelf)?.ref)
            if (read.usesFish) {
                val settings = read.copy(sampleStore = CustomReferences(app))
                assertTrue(CustomVoice.decode(settings.soloBinding()).fishReference)
                assertEquals("shelf:" + v.key,
                    FishSpeech.render(Cue(1, "测试。"), "compare", settings).body.getString("reference_id"))
            }
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun fishAcceptsLocalAudioWithoutRegisteringOrLeakingAnOpaqueId() = runBlocking {
        val shelf = VoiceShelf(app)
        val v = shelf.importSample("试音", pcm(2), "固定样句")
        val options = cfg.copy(provider = FishSpeech, sampleStore = CustomReferences(app))
        shelf.choose(v, options.voiceScope)
        val voice = CustomVoice("", v.name, ref = v.key, transcript = v.words, sourceId = "shelf:" + v.key)
        val base = FishSpeech.render(Cue(1, "第一句话。"), voice.encode(), options)
        enqueueAudio(pcm(1).bytes, "audio/pcm")
        FishSpeech.synthesize(api, FishSpeech.streaming(base, listOf("第一句话。", "第二句话。")), options)
        val sent = request()
        assertEquals("/v1/tts", sent.path)
        assertEquals("application/msgpack", sent.getHeader("Content-Type"))
        val data = sent.body.readByteArray()
        assertEquals(0x84, data[0].toInt() and 255)
        assertFalse(data.decodeToString().contains(v.key))
        assertArrayEquals(pcm(2).wav(), data.takeLast(pcm(2).wav().size).toByteArray())
        assertEquals(1, server.requestCount)
    }

    @Test fun independentProfilesAndCredentialsRoundTripAndRejectPaidOrRecursiveSamples() {
        val vault = Vault(app) { SecretKeySpec(ByteArray(16) { 7 }, "AES") }
        val archive = ArchiveServices(vault, EngineStore(app))
        val options = cfg
        vault.save(options)
        val prefs = app.getSharedPreferences("options", 0)
        assertFalse(prefs.all.toString().contains("-secret"))
        assertEquals(source, vault.read().samples)
        assertEquals(options.custom, vault.read().custom)
        val data = checkNotNull(archive.collect())
        vault.save(Options())
        for (editor in archive.prepare(data)) assertTrue(editor.commit())
        assertEquals(options.fish, vault.read().fish)
        assertEquals(options.custom, vault.read().custom)
        assertEquals(source, vault.read().samples)
        for (bad in listOf(
            source.copy(fishModel = FishModel.S3),
            source.copy(custom = source.custom.copy(price = "7")),
            source.copy(custom = source.custom.copy(template = REFERENCE_TEMPLATE)),
            source.copy(custom = source.custom.copy(voicePool = "reader-secret")),
        )) assertTrue(runCatching { vault.save(options.copy(samples = bad)) }.isFailure)
        assertEquals(0, server.requestCount)
    }

    @Test fun bothSourcesSupplyEveryReferenceCapableHubReader() = runBlocking {
        val models = HubModels.speech.filter { it.acceptsRef }
        assertEquals(12, models.size)
        for (m in models) for (src in listOf(SampleSource.FISH, SampleSource.CUSTOM)) {
            val h = HubSettings(address = addr).switchModel(m.id)
            val session = HubSession(app, h, AudioCppHub(addr, 3))
            val options = cfg.copy(provider = HubSpeech, hub = h, hubSession = session,
                samples = source.copy(primary = src, fallback = null))
            session.configureSources(api, options)
            server.enqueue(MockResponse().setBody("""[{"id":"main","modelId":"${m.id}","status":"READY"}]"""))
            val fish = src == SampleSource.FISH
            if (fish) enqueueAudio(pcm(1).bytes, "audio/pcm") else enqueueAudio(pcm(2).wav())
            val lang = if (m.id == "irodori_tts") "Japanese" else "Chinese"
            val voice = session.auto.assign(actor, HubVoice.forActor(actor, h), emptySet(), lang) {}
            assertEquals("/api/instances", request().path)
            val sent = request()
            assertEquals(if (fish) "/v1/tts" else "/free", sent.path)
            assertEquals(if (fish) "Bearer fish-secret" else "Bearer sample-secret", sent.getHeader("Authorization"))
            val body = JSONObject(sent.body.readUtf8())
            assertEquals(stockVoiceSample(lang), body.getString(if (fish) "text" else "input"))
            assertFalse(actor.name in body.toString() || actor.style in body.toString())
            if (fish) {
                assertEquals("s3-pro-free", sent.getHeader("model"))
                assertEquals(ids.first(), body.getString("reference_id"))
            } else {
                assertEquals("selector", body.getString("model"))
                assertEquals("iris", body.getString("voice"))
            }
            assertTrue(m.id, voice.ref.isNotEmpty())
            val rendered = HubSpeech.render(Cue(1, "明天见。", actor.name, lang = lang), voice.encode(), options)
            assertEquals(voice.ref, HubVoice.decode(rendered.reference).ref)
        }
    }

    @Test fun customReaderResumesAfterFailureAndUsesSameCastAcrossVolumes() = runBlocking {
        val options = cfg.copy(samples = source.copy(primary = SampleSource.CUSTOM, fallback = null))
        val books = (1..2).map { db.add(Importer.text("小路 $it", "第一句$it。\n第二句$it。")) }
        db.saveSeries(Series(0, "小路", books))
        val expected = mutableMapOf<String, String>()
        for ((index, book) in books.withIndex()) {
            val ch = db.chapters(book).single()
            val lines = listOf(Cue(1, "第一句${index+1}。", actor.name), Cue(2, "第二句${index+1}。", other.name))
            db.append(ch, Page(listOf(actor, other), lines), 2)
            suspend fun runChapter() = Studio(db, api, interval = 0).produce(db.chapter(ch.id)!!, options) {}
            if (index == 0) {
                enqueueAudio(pcm(1).wav())
                server.enqueue(MockResponse().setResponseCode(403))
                assertTrue(runCatching { runChapter() }.isFailure)
                val first = request()
                assertEquals("/free", first.path)
                assertEquals("Bearer sample-secret", first.getHeader("Authorization"))
                assertEquals("iris", JSONObject(first.body.readUtf8()).getString("voice"))
                assertEquals("/free", request().path)
                assertEquals(1, db.cast(book).count { it.hubBinding(options.voiceScope).isNotEmpty() })
                enqueueAudio(pcm(2).wav())
            }
            repeat(2) { enqueueAudio(pcm(3).wav()) }
            runChapter()
            if (index == 0) {
                val free = request()
                assertEquals("/free", free.path)
                assertEquals("rose", JSONObject(free.body.readUtf8()).getString("voice"))
            }
            for (line in lines) {
                val r = request()
                assertEquals("/read", r.path)
                assertEquals("Bearer reader-secret", r.getHeader("Authorization"))
                val body = JSONObject(r.body.readUtf8())
                assertEquals("reader", body.getString("model"))
                assertEquals(line.text, body.getString("input"))
                val wav = body.getString("reference_audio")
                hubPcm(Base64.getDecoder().decode(wav)).checkSample()
                assertEquals(stockVoiceSample("Chinese"), body.getString("reference_text"))
                if (index == 0) expected[line.role] = wav else assertTrue(expected[line.role] == wav)
            }
            assertEquals(2, expected.values.distinct().size)
            assertTrue(db.chapter(ch.id)!!.done)
        }
        assertEquals(7, server.requestCount)
    }

    @Test fun promptOnlyReadersCanSeparateOtherwiseIdenticalProfiles() = runBlocking {
        val options = cfg.copy(custom = cfg.custom.copy(template = """{"text":"{{input}}","style":"{{prompt}}"}"""))
        val book = db.add(Importer.text("夜路", "你先走。\n你先走。"))
        val ch = db.chapters(book).single()
        val similar = actor.copy(name = "路人")
        val lines = listOf(Cue(1, "你先走。", actor.name), Cue(2, "你先走。", similar.name))
        db.append(ch, Page(listOf(actor, similar), lines), 2)
        val cast = customCast(db, api, ch, lines, options) {}
        val voices = lines.map { CustomVoice.decode(cast.getValue(it.role).voice).prompt }
        assertEquals(2, voices.distinct().size)
        assertEquals(0, server.requestCount)
    }

    @Test fun publicSearchUsesTheTargetLanguageAndResumesWithTheNextAvailableSpeaker() = runBlocking {
        val options = cfg.copy(samples = source.copy(fishIds = "", fishModel = FishModel.S21_FREE))
        val voices = ids.joinToString(",") {
            """{"_id":"$it","title":"语音","type":"tts","state":"trained","visibility":"public"}"""
        }
        server.enqueue(MockResponse().setBody("""{"items":[$voices]}"""))
        enqueueAudio(pcm(1).bytes, "audio/pcm")
        val sample = api.externalSample(options, SampleSource.FISH, actor, "English", setOf("fish:" + ids[0]))
        val search = request()
        assertEquals("GET", search.method)
        assertEquals("en", search.requestUrl!!.queryParameter("language"))
        val speech = request()
        assertEquals("s2.1-pro-free", speech.getHeader("model"))
        assertEquals(ids[1], JSONObject(speech.body.readUtf8()).getString("reference_id"))
        assertEquals("fish:" + ids[1], sample.sourceId)
        assertEquals(2, server.requestCount)
    }

    @Test fun failedFreeHttpFallsBackToFishAndSoloResumesWithoutNewSamples() = runBlocking {
        val books = (1..2).map { db.add(Importer.text("小路 $it", "第一句$it。")) }
        db.saveSeries(Series(0, "小路", books))
        val options = cfg.copy(singleVoice = "@hub", samples = source.copy(
            primary = SampleSource.CUSTOM, fallback = SampleSource.FISH,
        ))
        server.enqueue(MockResponse().setResponseCode(403))
        enqueueAudio(pcm(2).bytes, "audio/pcm")
        val narrators = books.map { book ->
            db.customSoloSample(api, db.chapters(book).single(), options, "Chinese") {}
        }
        assertEquals("/free", request().path)
        assertEquals("/v1/tts", request().path)
        assertEquals(2, server.requestCount)
        assertEquals(narrators.first(), narrators.last())
        assertEquals(stockVoiceSample("Chinese", true), CustomVoice.decode(narrators.first()).transcript)
    }

    @Test fun sameLengthCorruptionRepairsOnlyTheSharedSeriesBinding() = runBlocking {
        val books = (1..3).map { db.add(Importer.text("小路 $it", "春天的第$it 天。")) }
        db.saveSeries(Series(0, "小路", books))
        val options = cfg.copy(samples = source.copy(fallback = null))
        val scope = options.voiceScope
        val store = CustomReferences(app)
        val old = store.save(scope, options.custom.solo(), GeneratedSample(pcm(1), "春天。", "fish:" + ids.first()))
        val separate = store.save(scope, options.custom.solo(), GeneratedSample(pcm(3), "夏天。", "fish:" + ids.last()))
        val chapters = books.map { db.chapters(it).single() }
        for (ch in chapters) {
            val role = actor.withHubBinding(scope, old.encode())
            db.append(ch, Page(listOf(role), listOf(Cue(1, db.body(ch.id), actor.name))), 1)
            db.actors(ch.book, listOf(role))
        }
        db.changeActor(books.last(), actor.withHubBinding(scope, separate.encode()))
        fun binding(book: Long) = CustomVoice.decode(db.cast(book).single { it.name == actor.name }.hubBinding(scope))
        assertEquals(old.ref, binding(books[1]).ref)
        assertEquals(separate.ref, binding(books.last()).ref)
        val file = java.io.File(app.noBackupFilesDir, "custom-references/${scope.substringAfter(':')}/${old.ref}.wav")
        file.writeBytes(pcm(4).wav())
        assertFalse(store.available(scope, old.ref))
        enqueueAudio(pcm(2).bytes, "audio/pcm")
        for (ch in chapters) customCast(db, api, ch, db.lines(ch.id), options) {}
        assertEquals(1, server.requestCount)
        assertNotEquals(old.ref, binding(books.first()).ref)
        assertEquals(binding(books.first()).ref, binding(books[1]).ref)
        assertEquals(separate.ref, binding(books.last()).ref)
    }

    @Test fun badSamplesSwitchSourceAndNeverFallThroughToPaidDesign() = runBlocking {
        val store = CustomReferences(app)
        suspend fun make(a: Actor, taken: List<CustomVoice>) =
            store.make(api, cfg, a, "English", cfg.custom.solo(), taken) {}
        enqueueAudio(ByteArray(96000), "audio/pcm")
        enqueueAudio(pcm(1).wav())
        val first = make(actor, emptyList())
        assertEquals("/v1/tts", request().path)
        assertEquals("/free", request().path)
        assertEquals(stockVoiceSample("English"), first.transcript)
        enqueueAudio(pcm(1).bytes, "audio/pcm")
        enqueueAudio(pcm(2).wav())
        val next = make(other, listOf(first))
        assertEquals("/v1/tts", request().path)
        assertEquals("/free", request().path)
        assertNotEquals(first.ref, next.ref)
        assertEquals(4, server.requestCount)
        assertFalse(store.available(cfg.custom.copy(model = "another").scope, first.ref))
    }
}
