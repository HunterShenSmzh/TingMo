package cn.tingmo.app

import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HubToolsTest {
    private val catalogue =
        JSONArray(
                checkNotNull(javaClass.getResourceAsStream("/audiohub/models.json"))
                    .bufferedReader()
                    .use { it.readText() }
            )
            .let { a ->
                (0 until a.length()).map { a.getJSONObject(it) }.associateBy { it.getString("id") }
            }
    private val wav = Pcm(22050, ByteArray(2048) { it.toByte() }, 0).wav()
    private val ref = Pcm(24000, ByteArray(2400), 0).wav()
    private val encoded = Base64.getEncoder().encodeToString(wav)
    private val server = MockWebServer()

    private fun respond(value: String) = server.enqueue(MockResponse().setBody(value))

    private fun take(path: String, method: String = "GET") =
        checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).also {
            assertEquals("/api/" + path, it.path)
            assertEquals(method, it.method)
            assertNull(it.getHeader("Authorization"))
        }

    private fun local(test: suspend (AudioCppHub) -> Unit) {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            runBlocking { test(AudioCppHub("http://127.0.0.1:" + server.port, 1)) }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun toolsMatchCatalogueAndEveryVevoRoute() {
        assertEquals(hubToolGroups.keys, hubToolModels.keys)
        val available = hubToolModels.values.flatten()
        assertEquals(12, available.size)
        assertEquals(6, hubToolModels.getValue("asr").size)
        val expected =
            catalogue.filterValues { it.getString("serverTask") !in setOf("tts", "vdes") }.keys +
                "vevo2"
        assertEquals(expected, available.map { it.id }.toSet())
        for (model in available.filterNot { it.tts }) {
            val inputs = catalogue.getValue(model.id).getJSONObject("inputs")
            val tool = HubToolInput(model)
            assertEquals(inputs.getString("text") == "required", tool.needsText)
            assertEquals(inputs.getString("text") != "none", tool.allowsText)
            assertEquals(inputs.getString("audio") == "required", tool.needsSource)
            assertEquals(inputs.getString("voiceRef") == "required", model.needsRef)
        }
        val routes =
            catalogue
                .getValue("vevo2")
                .getJSONObject("paramSchema")
                .getJSONObject("task_route")
                .getJSONArray("values")
        assertEquals(
            (0 until routes.length()).map { routes.getString(it) }.toSet(),
            hubVevoRoutes.keys,
        )
        for (route in hubVevoRoutes.keys) {
            val tool = HubToolInput(HubModels.get("vevo2"), text = "sample", route = route)
            val body = tool.request(tool.needsSource, true)
            assertEquals(route, body.getString("task_route"))
            assertFalse(body.getJSONObject("options").has("task_route"))
        }
    }

    @Test
    fun eachToolSubmitsOnlyItsInputsAndReceivesTheRightFormat() = local { hub ->
        for (model in hubToolModels.values.flatten()) {
            val id = model.id
            val tool = HubToolInput(model)
            val text =
                when {
                    id == "qwen3_asr" -> "context"
                    tool.needsText -> "rain on the roof"
                    else -> ""
                }
            val params =
                if (id == "stable_audio") """{"duration_seconds":2,"negative_prompt":"noise"}"""
                else ""
            val instance = HubInstance("chosen", "mock", "test", id)
            respond("""[{"id":"chosen","modelId":"$id","status":"READY"}]""")
            if (tool.needsSource) respond("""{"path":"uploaded-source.wav"}""")
            if (model.needsRef) respond("""{"path":"uploaded-ref.wav"}""")
            respond("""{"id":"task","modelId":"$id","instanceId":"chosen"}""")
            val task =
                tool
                    .copy(text = text, extra = params)
                    .submit(
                        hub,
                        instance,
                        wav.takeIf { tool.needsSource },
                        ref.takeIf { model.needsRef },
                    )
            take("instances")
            if (tool.needsSource)
                assertArrayEquals(wav, take("audio/upload", "POST").body.readByteArray())
            if (model.needsRef)
                assertArrayEquals(ref, take("audio/upload", "POST").body.readByteArray())
            val envelope = JSONObject(take("tasks", "POST").body.readUtf8())
            assertEquals("chosen", envelope.getString("instanceId"))
            val body = envelope.getJSONObject("request")
            assertEquals(if (tool.needsSource) "uploaded-source.wav" else null, body.opt("audio"))
            assertEquals(if (model.needsRef) "uploaded-ref.wav" else null, body.opt("voice_ref"))
            assertEquals(text, body.optString("text"))
            assertEquals(model.defaultLanguage, body.optString("language"))
            val options = body.getJSONObject("options")
            if (id == "stable_audio") {
                assertEquals(2, options.getInt("duration_seconds"))
                assertEquals("noise", options.getString("negative_prompt"))
                assertTrue(options.has("guidance_scale"))
            }
            if (id == "vevo2") assertEquals("style_preserved_vc", body.getString("task_route"))
            respond("""{"id":"task","status":"DONE","modelId":"$id"}""")
            respond(
                when (model.output) {
                    "text" -> """{"text":"ok","speaker_turns":[{"speaker":1}]}"""
                    "json" -> """{"words":[{"start":0,"end":1}]}"""
                    "stems" ->
                        """{"named_audio_outputs":[{"id":"vocals","audio":"$encoded"},{"id":"bass","audio":"$encoded"}]}"""
                    else -> """{"audio":"data:audio/wav;base64,$encoded"}"""
                }
            )
            val output = receiveHubTool(hub, model, task)
            take("tasks/task")
            take("tasks/task/result")
            when (model.output) {
                "text" -> {
                    assertEquals("ok", output.text)
                    assertTrue(JSONObject(output.json).has("speaker_turns"))
                }
                "json" -> assertTrue(JSONObject(output.json).has("words"))
                else -> {
                    assertEquals(if (model.output == "stems") 2 else 1, output.tracks.size)
                    for (track in output.tracks) assertArrayEquals(wav, track.wav())
                }
            }
        }
    }

    @Test
    fun malformedInputRejectsBeforeAnyUploadAndAStaleInstanceNeverFallsBackByName() = local { hub ->
        val tool = HubToolInput(HubModels.get("miocodec"))
        val selected = HubInstance("old", "demo", "test", "miocodec")
        assertTrue(runCatching { tool.submit(hub, selected, wav, null) }.isFailure)
        assertTrue(runCatching { tool.submit(hub, selected, wav, byteArrayOf(1)) }.isFailure)
        assertTrue(
            runCatching { tool.submit(hub, selected.copy(modelId = "stable_audio"), wav, ref) }
                .isFailure
        )
        assertEquals(0, server.requestCount)
        respond("""[{"id":"new","instanceName":"old","modelId":"miocodec","status":"READY"}]""")
        assertTrue(runCatching { tool.submit(hub, selected, wav, ref) }.isFailure)
        take("instances")
        assertEquals(1, server.requestCount)
    }

    @Test
    fun rejectInvalidPathsRoutesLanguageAndOutput() {
        val tool = HubToolInput(HubModels.get("qwen3_asr"))
        assertThrows(IllegalArgumentException::class.java) {
            tool.copy(language = "xx").request(true, false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            tool.copy(extra = """{"audio":"local"}""").request(true, false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            tool.copy(route = "other").request(true, false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HubToolInput(HubModels.get("qwen3_forced_aligner")).request(true, false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HubToolInput(HubModels.get("vevo2"), route = "invalid").request(true, true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            hubToolResult(HubModels.get("htdemucs"), JSONObject("""{"named_audio_outputs":[]}"""))
        }
        assertThrows(IllegalArgumentException::class.java) { HubToolTrack("bad", "AAAA").wav() }
    }

    @Test
    fun vevoKeepsAdditionalOutputAndExportsMetadataWithoutAudio() {
        val data =
            JSONObject(
                """{"audio":"$encoded","named_audio_outputs":[{"id":"voice","audio":"$encoded","sample_rate":22050}]}"""
            )
        val result = hubToolResult(HubModels.get("vevo2"), data)
        assertEquals(2, result.tracks.size)
        assertFalse(result.json.contains(encoded))
        assertEquals(
            22050,
            JSONObject(result.json)
                .getJSONArray("named_audio_outputs")
                .getJSONObject(0)
                .getInt("sample_rate"),
        )
        assertEquals(1, hubToolResult(HubModels.get("htdemucs"), data).tracks.size)
    }
}
