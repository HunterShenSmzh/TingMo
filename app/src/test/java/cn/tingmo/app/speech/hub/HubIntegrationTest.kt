package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import okio.Buffer
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Exercise the whole book-speech path down to the bytes sent on the wire. The server and both audio
 * fixtures live entirely in this test process.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HubIntegrationTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private val server = MockWebServer()
    private val address
        get() = "127.0.0.1:" + server.port

    private val reference = Pcm(24000, ByteArray(144000) { if (it % 2 == 0) (it % 107).toByte() else 1 }, -1).wav()
    private val output = Pcm(24000, ByteArray(48000) { if (it % 2 == 0) 23 else 2 }, -1)
    private val direction = "语调明快，声音清晰"
    private val words = "这是参考原文。"

    @Before
    fun start() {
        (server.dispatcher as QueueDispatcher).setFailFast(true)
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After
    fun stop() {
        server.shutdown()
    }

    private fun config(id: String, ref: String = "", speaker: String = ""): Options {
        val h =
            HubSettings(
                address = address,
                modelId = id,
                instance = "shared",
                narration = direction,
                seed = 37,
                pin = false,
                reference = ref,
                speaker = speaker,
                guidance = HubModels.get(id).defaultGuidance,
            )
        h.validate()
        return Options(
            provider = HubSpeech,
            hub = h,
            hubSession = HubSession(app, h, AudioCppHub(address, 1)),
        )
    }

    private fun render(cfg: Options, line: Cue): SpeechRequest {
        val voice = HubVoice(direction, 37, false, cfg.hub.reference, cfg.hub.speaker)
        return HubSpeech.render(line, voice.encode(), cfg)
    }

    private fun json(value: String) = server.enqueue(MockResponse().setBody(value))

    private fun ready(id: String) =
        json(
            """[
        {"id":"wrong","modelId":"qwen3_asr","instanceName":"shared","status":"READY"},
        {"id":"cold","modelId":"$id","instanceName":"shared","status":"LOADING"},
        {"id":"right","modelId":"$id","instanceName":"shared","status":"READY"}]"""
        )

    private fun enqueueTask(model: String, id: String) {
        json("""{"id":"$id","instanceId":"right","modelId":"$model"}""")
        json("""{"id":"$id","modelId":"$model","status":"DONE"}""")
        if (model == "vevo2") {
            val audio = Base64.getEncoder().encodeToString(output.wav())
            json("""{"audio":"$audio"}""")
        } else server.enqueue(MockResponse().setBody(Buffer().write(output.wav())))
    }

    private fun take(path: String, method: String = "GET") =
        checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).also {
            assertEquals("/api/$path", it.path)
            assertEquals(method, it.method)
            assertEquals(address, it.getHeader("Host"))
            assertNull(it.getHeader("Authorization"))
        }

    private fun submitted(model: String, id: String): JSONObject {
        val envelope = JSONObject(take("tasks", "POST").body.readUtf8())
        assertEquals(model, "right", envelope.getString("instanceId"))
        take("tasks/$id")
        take(if (model == "vevo2") "tasks/$id/result" else "history/$model/$id/audio")
        return envelope.getJSONObject("request")
    }

    @Test
    fun everySpeechModelRendersSubmitsAndReadsItsOwnOutput() = runBlocking {
        val refs = HubReferences(app)
        val keys = mutableSetOf<String>()
        var calls = 0
        for (model in HubModels.speech) {
            val id = model.id
            val ref =
                if (model.acceptsRef)
                    refs.add(address, reference, if (model.acceptsTranscript) words else "")
                else ""
            val preset =
                when (id) {
                    "qwen3_tts_customvoice" -> "Dylan"
                    "supertonic" -> "F2"
                    else -> ""
                }
            val cfg = config(id, ref, preset)
            val lang =
                when (id) {
                    "irodori_tts" -> "Japanese"
                    "supertonic" -> "English"
                    else -> "Chinese"
                }
            val line = Cue(1, "「" + model.sample + "」", mood = 1, lang = lang)
            val req = render(cfg, line)
            assertEquals(id, req.hubModel)
            assertTrue(id, keys.add(req.cacheKey))
            assertEquals(id, model.sample, HubSpeech.text(req))
            val before = req.body.toString()
            val path = "uploads/$id.wav"
            ready(id)
            if (model.acceptsRef) json("""{"path":"$path"}""")
            enqueueTask(id, "job-$id")
            val pcm = cfg.hubSession!!.speak(req)
            assertEquals(id, 24000, pcm.rate)
            assertArrayEquals(id, output.bytes, pcm.bytes)
            assertEquals(id, before, req.body.toString())
            take("instances")
            if (model.acceptsRef) {
                assertArrayEquals(id, reference, take("audio/upload", "POST").body.readByteArray())
                calls++
            }
            val body = submitted(id, "job-$id")
            calls += 4
            assertEquals(id, calls, server.requestCount)
            val opts = body.getJSONObject("options")
            assertEquals(
                id,
                (if (id == "vibevoice") "Speaker 1: " else "") + model.sample,
                body.getString("text"),
            )
            assertEquals(id, model.acceptsRef && id != "vibevoice", body.has("voice_ref"))
            if (body.has("voice_ref")) assertEquals(id, path, body.getString("voice_ref"))
            assertEquals(id, model.acceptsTranscript, body.has("reference_text"))
            if (model.acceptsTranscript) assertEquals(id, words, body.getString("reference_text"))
            if (ref.isNotBlank()) assertFalse(id, body.toString().contains(ref))
            when (id) {
                "vibevoice" -> assertEquals(path, opts.getString("voice_samples"))
                "vevo2" -> assertEquals("zero_shot_tts", body.getString("task_route"))
                "qwen3_tts_customvoice" -> assertEquals("Dylan", body.getString("speaker"))
                "qwen3_tts_voicedesign" -> assertEquals(37, body.getInt("seed"))
                "supertonic" -> assertEquals("F2", body.getString("voice_id"))
                "index_tts2",
                "index_tts2_5" -> assertEquals(moods[1], opts.getString("emotion_text"))
                "irodori_tts" -> assertEquals("ja", body.getString("language"))
            }
        }
        assertEquals(15, keys.size)
        Unit
    }

    @Test
    fun vibeVoiceUploadsOnceAndCountsPausesAgainstPlainText() = runBlocking {
        val model = "vibevoice"
        val cfg = config(model, HubReferences(app).add(address, reference, ""))
        val first = render(cfg, Cue(1, "「到家了。」", pause = 3))
        val next = render(cfg, Cue(2, "天晴了。"))
        val merged = HubSpeech.streaming(next, listOf("天晴了。", "出门吧。"))
        ready(model)
        json("""{"path":"uploads/v.wav"}""")
        enqueueTask(model, "first")
        enqueueTask(model, "next")
        val session = cfg.hubSession!!
        val firstPcm = session.speak(first)
        assertEquals(1300L, firstPcm.ms)
        assertArrayEquals(output.bytes + ByteArray(14400), firstPcm.bytes)
        assertEquals(1000L, session.speak(merged).ms)
        take("instances")
        assertArrayEquals(reference, take("audio/upload", "POST").body.readByteArray())
        for ((id, text) in listOf("first" to "到家了。", "next" to "天晴了。 出门吧。")) {
            val body = submitted(model, id)
            assertEquals("Speaker 1: " + text, body.getString("text"))
            assertEquals("uploads/v.wav", body.getJSONObject("options").getString("voice_samples"))
            assertFalse(body.has("voice_ref") || body.has("reference_text"))
        }
        assertEquals(8, server.requestCount)
        Unit
    }

    @Test
    fun serverVoiceResolvesByIdPerSessionWithoutDownloadingOrUploading() = runBlocking {
        val model = "omnivoice"
        val key = HubReferences(app).server(address, "selected", words)
        assertNull(HubReferences(app).read(key))
        repeat(2) { n ->
            val cfg = config(model, key)
            val path = "library/record-$n.wav"
            ready(model)
            json(
                """[{"vid":"other","name":"同名","path":"library/wrong.wav"},
                {"vid":"selected","name":"同名","path":"$path"}]"""
            )
            val ids = listOf("first-$n", "second-$n")
            for (id in ids) enqueueTask(model, id)
            for ((i, text) in listOf("清晨。", "日落。").withIndex()) {
                val request = render(cfg, Cue(i + 1, text))
                assertEquals(1000L, cfg.hubSession!!.speak(request).ms)
                assertFalse(request.toString().contains("record-"))
            }
            take("instances")
            take("voices")
            for (id in ids) {
                val sent = submitted(model, id)
                assertEquals(path, sent.getString("voice_ref"))
                assertEquals(words, sent.getString("reference_text"))
            }
            assertEquals((n + 1) * 8, server.requestCount)
        }
        assertNull(HubReferences(app).read(key))
        Unit
    }

    @Test
    fun indexSupportsIndependentVoiceAndEmotionAudio() = runBlocking {
        val refs = HubReferences(app)
        val voice = refs.add(address, reference, "")
        val style = refs.server(address, "warm", "")
        for (id in listOf("index_tts2", "index_tts2_5")) {
            val base = config(id, voice)
            val h = base.hub.copy(emotionRef = style)
            h.validate()
            assertEquals(style, h.switchModel("vevo2").switchModel(id).emotionRef)
            assertEquals(
                "",
                h.switchModel("vevo2").atAddress("127.0.0.1:80").switchModel(id).emotionRef,
            )
            assertTrue(
                runCatching { h.copy(extra = """{"emotion_text":"生气"}""").validate() }.isFailure
            )
            val cfg = base.copy(hub = h, hubSession = HubSession(app, h, AudioCppHub(address, 1)))
            val line = Cue(1, "你好。", mood = 1)
            val req = render(cfg, line)
            assertNotEquals(req.cacheKey, render(base, line).cacheKey)
            ready(id)
            json("""{"path":"voice.wav"}""")
            json("""[{"vid":"warm","name":"温暖","path":"style.wav"}]""")
            enqueueTask(id, "iv")
            cfg.hubSession!!.speak(req)
            take("instances")
            take("audio/upload", "POST")
            take("voices")
            val sent = submitted(id, "iv")
            assertEquals("voice.wav", sent.getString("voice_ref"))
            assertEquals("style.wav", sent.getString("audio"))
            assertFalse(sent.getJSONObject("options").has("emotion_text"))
            assertFalse(req.body.has("audio"))
        }
    }

    @Test
    fun wrongModelAndMissingBindingsCannotSendReferenceAudio() = runBlocking {
        val local = HubReferences(app).add(address, reference, "")
        val line = Cue(1, "准备好了吗？")
        assertTrue(runCatching { render(config("vevo2"), line) }.isFailure)
        assertTrue(runCatching { render(config("supertonic", local), line) }.isFailure)
        assertEquals(0, server.requestCount)
        val cfg = config("vevo2", local)
        val request = render(cfg, line)
        val switched = config("miotts", local)
        assertTrue(runCatching { switched.hubSession!!.speak(request) }.isFailure)
        assertEquals(0, server.requestCount)
        ready("moss_tts_nano")
        assertTrue(runCatching { cfg.hubSession!!.speak(request) }.isFailure)
        take("instances")
        assertEquals(1, server.requestCount)
        Unit
    }

    @Test
    fun requiredTranscriptIsCheckedBeforeSendingTheWave() = runBlocking {
        val ref = HubReferences(app).add(address, reference, "")
        val cfg = config("omnivoice", ref)
        val req = render(cfg, Cue(1, "清晨。"))
        ready("omnivoice")
        assertTrue(runCatching { cfg.hubSession!!.speak(req) }.isFailure)
        take("instances")
        assertEquals(1, server.requestCount)
        Unit
    }

    @Test
    fun deletedServerVoiceDoesNotSilentlyFallBackToAnotherVoice() = runBlocking {
        val id = "miotts"
        val key = HubReferences(app).server(address, "gone", "")
        val cfg = config(id, key)
        val request = render(cfg, Cue(1, "出发。"))
        ready(id)
        json("""[{"vid":"other","name":"同名","path":"library/other.wav"}]""")
        assertTrue(runCatching { cfg.hubSession!!.speak(request) }.isFailure)
        take("instances")
        take("voices")
        assertEquals(2, server.requestCount)
        Unit
    }
}
