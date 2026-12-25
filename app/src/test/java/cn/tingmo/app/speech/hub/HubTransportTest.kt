package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.math.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HubTransportTest {
    private val server = MockWebServer()
    private val address
        get() = "127.0.0.1:" + server.port

    private lateinit var hub: AudioCppHub
    private val audio = Pcm(24000, ByteArray(24000) { if (it % 2 == 0) 10 else 2 }, -1)
    private val response
        get() = Base64.getEncoder().encodeToString(audio.wav())

    private fun json(value: String) = server.enqueue(MockResponse().setBody(value))

    private fun take(route: String, method: String = "GET") =
        checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).also {
            assertEquals("/api/" + route, it.path)
            assertEquals(method, it.method)
            assertEquals(address, it.getHeader("Host"))
            assertNull(it.getHeader("Authorization"))
            assertNull(it.getHeader("Cookie"))
        }

    @Before
    fun setup() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        hub = AudioCppHub(address, 1)
    }

    @After
    fun close() {
        server.shutdown()
    }

    @Test
    fun discoverEntireOfflineCatalogueIndependentOfHardware() = runBlocking {
        val models =
            checkNotNull(javaClass.getResourceAsStream("/audiohub/models.json"))
                .bufferedReader()
                .use { it.readText() }
        val demo =
            """[{"id":"ignored","modelId":"breeze-tts","status":"LOADING"},
            {"id":"search","modelId":"qwen3_asr","status":"READY"},
            {"id":"speak","modelId":"qwen3_tts_voicedesign","status":"READY"}]"""
        json(models)
        json(demo)
        val catalogue = hub.catalog()
        assertEquals(26, catalogue.models.length())
        assertEquals(
            listOf("qwen3_asr", "qwen3_tts_voicedesign"),
            catalogue.instances.map { it.modelId },
        )
        take("models")
        take("instances")
        assertEquals(2, server.requestCount)
        Unit
    }

    @Test
    fun routeEveryModelToItsOwnResultFormat() = runBlocking {
        val records =
            JSONArray(
                checkNotNull(javaClass.getResourceAsStream("/audiohub/models.json"))
                    .bufferedReader()
                    .use { it.readText() }
            )
        var speech = 0
        for (i in 0 until records.length()) {
            val model = records.getJSONObject(i)
            val key = model.getString("id")
            val id = "job-$i"
            val instance = HubInstance("instance-$i", "Local", "test", key)
            json("""{"id":"$id","instanceId":"instance-$i","modelId":"$key"}""")
            val task = hub.submit(instance, JSONObject().put("text", "测试"))
            assertEquals(id, task)
            val envelope = JSONObject(take("tasks", "POST").body.readUtf8())
            assertEquals(instance.id, envelope.getString("instanceId"))
            assertEquals("测试", envelope.getJSONObject("request").getString("text"))
            json("""{"id":"$id","modelId":"$key","status":"DONE"}""")
            val tts = model.getString("category") == "tts"
            if (tts) server.enqueue(MockResponse().setBody(Buffer().write(audio.wav())))
            else json("""{"named_audio_outputs":[{"audio":"$response"}],"text":"ok"}""")
            if (tts || key == "vevo2") {
                assertArrayEquals(audio.bytes, hub.awaitAudio(task, key).bytes)
                speech++
            } else {
                assertEquals("DONE", hub.awaitTask(task, key).getString("status"))
                assertEquals("ok", hub.result(task).getString("text"))
            }
            take("tasks/$id")
            take(if (tts) "history/$key/$id/audio" else "tasks/$id/result")
        }
        assertEquals(15, speech)
        assertEquals(records.length() * 3, server.requestCount)
        Unit
    }

    @Test
    fun selectModelBeforeResolvingAnInstanceNameOrId() = runBlocking {
        val rows =
            """[{"id":"first","modelId":"breeze-tts","status":"READY","instanceName":"shared"},
            {"id":"a","modelId":"index_tts2","status":"READY","instanceName":"shared"},
            {"id":"b","modelId":"index_tts2","status":"READY","instanceName":"shared"},
            {"id":"c","modelId":"index_tts2","status":"LOADING","instanceName":"cold"}]"""
        repeat(6) { json(rows) }
        assertEquals("first", hub.ready("shared").id)
        assertEquals("a", hub.ready("", "index_tts2").id)
        assertEquals("b", hub.ready("b", "index_tts2").id)
        for (wanted in listOf("shared", "first", "cold")) assertTrue(
            runCatching { hub.ready(wanted, "index_tts2") }.isFailure
        )
        assertEquals(6, server.requestCount)
        Unit
    }

    @Test
    fun serverVoicePathsRemainOpaqueAndAreNeverFetchedAsUrls() = runBlocking {
        json(
            """[{"vid":"a","name":"小舟","durationSec":5.2,"path":"voices/private.wav"},
            {"vid":"../bad","name":"不可用","path":"bad.wav"},
            {"vid":"foreign","name":"不可用","path":"http://127.0.0.1/private.wav"},
            {"vid":"unc","name":"不可用","path":"\\\\server\\share\\file.wav"},
            {"vid":"outside","name":"不可用","path":"../outside.wav"},
            {"vid":8,"name":"小舟","path":"voices/narration.wav","reference_text":"早上好。"}]"""
        )
        val voices = hub.voices()
        take("voices")
        assertEquals(listOf("a", "8"), voices.map { it.id })
        assertEquals("小舟", voices.first().name)
        assertEquals("voices/private.wav", voices.first().path)
        assertEquals("", voices.first().transcript)
        assertEquals("早上好。", voices.last().transcript)
        assertFalse(voices.toString().contains("private"))
        assertTrue(runCatching { hub.voiceAudio("../bad") }.isFailure)
        server.enqueue(MockResponse().setBody(Buffer().write(audio.wav())))
        assertArrayEquals(audio.wav(), hub.voiceAudio(voices.first().id))
        take("voices/a/audio")
        json("""[{"vid":"a","path":"1.wav"},{"vid":"a","path":"2.wav"}]""")
        assertTrue(runCatching { hub.voices() }.isFailure)
        assertEquals(3, server.requestCount)
        Unit
    }

    @Test
    fun rejectMismatchedTasksAndNeverForwardUntrustedUrls() = runBlocking {
        for (bad in listOf("../bad", "/path", "file?q=abc", "x%2fy", "x:y", ".")) {
            assertTrue(runCatching { hub.ready("", bad) }.isFailure)
            assertTrue(runCatching { hub.awaitTask(bad, "x") }.isFailure)
            assertTrue(runCatching { hub.result(bad) }.isFailure)
            assertTrue(runCatching { hub.history("x", "y", bad) }.isFailure)
        }
        assertEquals(0, server.requestCount)
        json("""[{"id":"bad/../../url"}]""")
        assertTrue(runCatching { hub.models() }.isFailure)
        json("""[{"id":"same"},{"id":"same"}]""")
        assertTrue(runCatching { hub.models() }.isFailure)
        json("""{"id":"wrong","modelId":"vevo2","status":"DONE"}""")
        json("""{"id":"abc","modelId":"another","status":"DONE"}""")
        json("""{"id":"abc","status":"DONE"}""")
        repeat(3) { assertTrue(runCatching { hub.awaitAudio("abc", "vevo2") }.isFailure) }
        json("""{"id":"abc","modelId":"vevo2","status":"FAILED","error":"secret content"}""")
        val error = runCatching { hub.awaitTask("abc", "vevo2") }.exceptionOrNull()
        assertTrue(error is HubTaskEnded)
        assertFalse(error!!.message.orEmpty().contains("secret"))
        assertEquals(6, server.requestCount)
        Unit
    }

    @Test
    fun noSubmissionReplayOrLeakOfProviderResponse() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .setHeader("Retry-After", "0")
                .setBody("sensitive input")
        )
        json("""{"id":"unexpected"}""")
        val e =
            runCatching { hub.submit(HubInstance("test", "demo", "cpu"), JSONObject()) }
                .exceptionOrNull() as ServiceError
        assertEquals(503, e.code)
        assertFalse(e.message.orEmpty().contains("sensitive"))
        assertEquals(1, server.requestCount)
        Unit
    }

    @Test
    fun pollingCanBeCancelledWithoutFetchingOrCancellingServerWork() = runBlocking {
        val slow = AudioCppHub(address, 30000)
        val waiting = CompletableDeferred<Unit>()
        json("""{"id":"task","modelId":"qwen3_asr","status":"QUEUED","position":1}""")
        val job = launch { slow.awaitTask("task", "qwen3_asr") { waiting.complete(Unit) } }
        withTimeout(4000) {
            waiting.await()
            job.cancelAndJoin()
        }
        take("tasks/task")
        assertEquals(1, server.requestCount)
        Unit
    }

    @Test
    fun decodeBase64AndProtectAgainstCorruptAudio() {
        assertArrayEquals(
            audio.wav(),
            hubDecodeAudio("data:audio/wav;base64," + response.chunked(100).joinToString("\r\n")),
        )
        assertArrayEquals(audio.bytes, hubPcm(audio.wav()).bytes)
        assertTrue(runCatching { hubDecodeAudio("not audio!") }.isFailure)
        for (bytes in
            listOf(
                audio.wav().copyOf(45),
                audio.wav().also { it[20] = 6 },
                audio.wav().also { it[22] = 3 },
                audio.wav().also { it[40] = 1 },
                audio.wav().also { it[28] = 1 },
                ByteArray(128),
            )) {
            assertTrue(runCatching { hubPcm(bytes) }.isFailure)
        }
    }

    private fun wave(
        rate: Int,
        channels: Int,
        bits: Int,
        floating: Boolean = false,
        extended: Boolean = false,
        sample: (Int, Int) -> Double,
    ): ByteArray {
        val frames = rate / 5
        val step = channels * bits / 8
        val fmt = if (extended) 40 else 16
        val data = ByteBuffer.allocate(28 + fmt + frames * step).order(ByteOrder.LITTLE_ENDIAN)
        val tag = if (floating) 3 else 1
        data
            .put("RIFF".toByteArray())
            .putInt(data.capacity() - 8)
            .put("WAVEfmt ".toByteArray())
            .putInt(fmt)
        data
            .putShort((if (extended) 0xfffe else tag).toShort())
            .putShort(channels.toShort())
            .putInt(rate)
            .putInt(step * rate)
            .putShort(step.toShort())
            .putShort(bits.toShort())
        if (extended)
            data
                .putShort(22)
                .putShort(bits.toShort())
                .putInt(0)
                .putInt(tag)
                .putInt(0x00100000)
                .putInt(0xaa000080.toInt())
                .putInt(0x719b3800)
        data.put("data".toByteArray()).putInt(frames * step)
        repeat(frames) { i ->
            repeat(channels) { c ->
                val v = sample(i, c)
                when {
                    floating && bits == 32 -> data.putFloat(v.toFloat())
                    floating -> data.putDouble(v)
                    bits == 8 -> data.put((v * 128 + 128).toInt().toByte())
                    else -> {
                        val raw = (v * (1L shl (bits - 1))).toInt()
                        repeat(bits / 8) { b -> data.put((raw shr (8 * b)).toByte()) }
                    }
                }
            }
        }
        return data.array()
    }

    @Test
    fun convertDifferentWavLayoutsToOneSampleRateWithoutClippingOrTimeDrift() {
        for ((hz, bits, channels) in
            listOf(
                Triple(8000, 8, 1),
                Triple(16000, 16, 1),
                Triple(22050, 24, 2),
                Triple(24000, 32, 2),
                Triple(44100, 16, 2),
                Triple(48000, 24, 2),
                Triple(96000, 32, 1),
                Triple(192000, 16, 6),
            )) {
            val source =
                wave(hz, channels, bits, extended = channels > 1) { _, c ->
                    if (c % 2 == 0) .5 else -.25
                }
            val previous = source.copyOf()
            validateHubWave(source)
            val pcm = hubPcm(source)
            assertArrayEquals(previous, source)
            assertEquals(200L, pcm.ms)
            assertEquals(24000, pcm.rate)
            val samples = ByteBuffer.wrap(pcm.bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            repeat(samples.limit()) {
                assertEquals(if (channels == 1) 16384 else 4096, samples.get().toInt())
            }
        }
        for (bits in listOf(32, 64)) {
            val pcm = hubPcm(wave(48000, 2, bits, true, bits == 32) { _, _ -> -.25 })
            assertEquals(
                -8192,
                ByteBuffer.wrap(pcm.bytes).order(ByteOrder.LITTLE_ENDIAN).short.toInt(),
            )
        }
        assertTrue(
            runCatching { hubPcm(wave(24000, 1, 32, true) { _, _ -> Double.NaN }) }.isFailure
        )
    }

    @Test
    fun antiAliasSuppressesFrequenciesAboveNewNyquist() {
        fun peak(hz: Int): Int {
            val pcm = hubPcm(wave(48000, 1, 16) { i, _ -> .75 * sin(2 * PI * hz * i / 48000) })
            val samples = ByteBuffer.wrap(pcm.bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            return (100 until samples.limit() - 100).maxOf { abs(samples[it].toInt()) }
        }
        assertTrue(peak(1000) > 23500)
        assertTrue(peak(18000) < 200)
    }
}
