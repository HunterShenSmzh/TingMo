package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HubAllModelsCastTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private val actors =
        listOf(Actor("小雨", "female", priority = 1), Actor("阿海", "male", priority = 1))
    private val roles = listOf(NARRATOR) + actors.map { it.name }
    private val wave = Pcm(24000, ByteArray(48000) { if (it % 2 == 0) 37 else 1 }, -1).wav()

    // Voice IDs survive a server restart. Paths and listing order deliberately change.
    private inner class Routes(val model: String, val volume: Int) : Dispatcher() {
        val tasks = CopyOnWriteArrayList<JSONObject>()
        val calls = CopyOnWriteArrayList<String>()
        val directory = "library/volume-$volume/"

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            calls += path
            if (request.getHeader("Authorization") != null) return MockResponse().setResponseCode(403)
            return when {
                path == "/api/instances" ->
                    MockResponse().setBody(
                        """[{"id":"active","modelId":"$model","status":"READY"}]"""
                    )
                path == "/api/voices" -> {
                    val rows =
                        listOf("sea" to "阿海 男声", "story" to "旁白", "rain" to "小雨 女声")
                            .map { (id, name) ->
                                """{"vid":"$id","name":"$name","path":"$directory$id.wav","reference_text":"样音$id"}"""
                            }
                    val voices = if (volume == 0) rows else rows.reversed()
                    MockResponse().setBody(voices.joinToString(prefix = "[", postfix = "]"))
                }
                path == "/api/tasks" && request.method == "POST" -> {
                    tasks += JSONObject(request.body.readUtf8())
                    MockResponse().setBody("""{"id":"take${tasks.size}"}""")
                }
                path.endsWith("/result") && model == "vevo2" ->
                    MockResponse().setBody("""{"audio":"${Base64.getEncoder().encodeToString(wave)}"}""")
                path.startsWith("/api/tasks/") ->
                    MockResponse().setBody(
                        """{"id":"${path.substringAfterLast('/')}","modelId":"$model","status":"DONE"}"""
                    )
                path.startsWith("/api/history/$model/") && model != "vevo2" ->
                    MockResponse().setBody(Buffer().write(wave))
                // No uploads, model loading or reference downloads in this flow.
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private fun verifyTask(routes: Routes, envelope: JSONObject, cue: Cue, voice: HubVoice) {
        val id = routes.model
        assertEquals(id, "active", envelope.getString("instanceId"))
        val body = envelope.getJSONObject("request")
        val options = body.getJSONObject("options")
        val model = HubModels.get(id)
        assertEquals(id, cue.text, HubRequests.plainText(model, body))
        if (model.acceptsRef && !model.allowsPrompt) {
            val key = checkNotNull(HubReferences(app).serverId(voice.ref)) { "$id · ${cue.role}" }
            val path = routes.directory + key + ".wav"
            assertFalse(id, envelope.toString().contains(voice.ref))
            if (id == "vibevoice") {
                assertEquals(id, "Speaker 1: " + cue.text, body.getString("text"))
                assertEquals(id, path, options.getString("voice_samples"))
                assertFalse(id, body.has("voice_ref"))
            } else assertEquals(id, path, body.getString("voice_ref"))
            assertEquals(id, model.acceptsTranscript, body.has("reference_text"))
            if (model.acceptsTranscript) assertEquals(id, "样音$key", body.getString("reference_text"))
        } else assertFalse(id, body.has("voice_ref") || body.has("reference_text"))
        when (id) {
            BREEZE_MODEL -> assertTrue(id, options.getString("instruction").contains(voice.prompt))
            "irodori_tts" -> assertTrue(id, options.getString("caption").contains(voice.prompt))
            "omnivoice",
            "qwen3_tts_voicedesign",
            "qwen3_tts_customvoice" ->
                assertTrue(id, body.getString("instruct").contains(voice.prompt))
            "vevo2" -> assertEquals("zero_shot_tts", body.getString("task_route"))
            "index_tts2",
            "index_tts2_5" ->
                if (cue.mood != 0) assertEquals(moods[cue.mood], options.getString("emotion_text"))
        }
        if (model.voices.isNotEmpty()) {
            assertTrue(id, voice.speaker in model.voices)
            val field = if (id == "supertonic") "voice_id" else "speaker"
            assertEquals(id, voice.speaker, body.getString(field))
        }
    }

    @Test
    fun optionalReferenceSoloUsesTheSameAutomaticNarratorAsPreview() = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            Library(app).use { db ->
                val settings = HubSettings(address = "127.0.0.1:" + server.port)
                val models = HubModels.speech.filter { it.autoReference && !it.needsRef }
                assertEquals(4, models.size)
                for (model in models) {
                    val h = settings.switchModel(model.id)
                    val cfg = Options(provider = HubSpeech, hub = h, singleVoice = h.soloKey())
                    val routes = Routes(model.id, 0)
                    server.dispatcher = routes
                    val book = db.add(Importer.text("傍晚 " + model.id, "第 " + models.indexOf(model) + " 天，天快黑了。"))
                    val chapter = db.chapters(book).single()
                    assertTrue(model.id, db.estimateSpeech(listOf(chapter), cfg).provisional)
                    assertTrue(routes.calls.isEmpty())
                    Studio(db, Cloud(), interval = 0).produce(chapter, cfg) {}
                    assertTrue(db.chapter(chapter.id)!!.done)
                    val body = routes.tasks.single().getJSONObject("request")
                    val path = if (model.id == "vibevoice") body.getJSONObject("options").getString("voice_samples")
                        else body.getString("voice_ref")
                    assertEquals(model.id, "library/volume-0/story.wav", path)
                    assertEquals(1, routes.calls.count { it == "/api/voices" })
                    assertFalse("/api/audio/upload" in routes.calls)
                }
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun unboundCastIsAssignedAndReusedInNextVolumeWithoutManualUploads() = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            Library(app).use { db ->
                assertEquals(15, HubModels.speech.size)
                val cfg = HubSettings(address = "127.0.0.1:" + server.port)
                for (model in HubModels.speech) checkVolumes(db, server, cfg.switchModel(model.id))
            }
        } finally {
            server.shutdown()
        }
    }

    private suspend fun checkVolumes(db: Library, server: MockWebServer, h: HubSettings) {
        val api = Cloud(OkHttpClient.Builder().addInterceptor { error("Unexpected cloud request") }.build())
        val cfg = Options(provider = HubSpeech, hub = h.copy(pin = false))
        val id = h.modelId
        val library = h.model.acceptsRef && !h.model.allowsPrompt
        val (language, words) =
            when (id) {
                "irodori_tts" ->
                    "Japanese" to listOf("朝です。", "行こう。", "待って。", "夜です。", "帰ろう。", "そうだね。")
                "supertonic" ->
                    "English" to listOf("Morning.", "Go now.", "Wait.", "Night.", "Go home.", "All right.")
                else -> "Chinese" to listOf("天亮了。", "出发吧。", "等一等。", "天黑了。", "回家吧。", "好啊。")
            }
        val volumes = words.chunked(3)
        val books = volumes.mapIndexed { n, lines ->
            val part = Part("$id-$n", lines.joinToString("\n"))
            db.add(Manuscript("旅途 $n", "", "TXT", listOf(part)))
        }
        db.saveSeries(Series(0, "旅途 $id", books))
        var previous = emptyMap<String, String>()
        for ((n, book) in books.withIndex()) {
            val routes = Routes(id, n)
            server.dispatcher = routes
            val lines = volumes[n].mapIndexed { i, text ->
                Cue(i + 1, text, roles[i], mood = if (i == 1) 1 else 0, lang = language)
            }
            val ch = db.chapters(book).single()
            db.append(ch, Page(actors, lines), lines.size)
            fun bindings() = db.cast(book).associate { it.name to it.hubBinding(id) }
            if (n == 0) assertTrue(id, bindings().values.all { it.isBlank() })
            else assertEquals(id, previous, bindings())
            val ready = db.chapter(ch.id)!!
            assertEquals(id, 3, db.estimateSpeech(listOf(ready), cfg).missing)
            assertTrue(id, routes.calls.isEmpty())
            val studio = Studio(db, api, interval = 0)
            if (n == 0) {
                db.enqueue(listOf(ch.id), REVIEWED_AUDIO)
                assertEquals(id, 0, db.processQueue { studio.produce(it, cfg) {} })
            } else studio.produce(ready, cfg, automatic = true) {}
            assertTrue(id, db.chapter(ch.id)!!.done)
            assertEquals(id, 0.0, db.bill(book).high, 0.0)
            assertEquals(id, library, "/api/voices" in routes.calls)
            assertFalse(id, "/api/audio/upload" in routes.calls)
            assertEquals(id, lines.size, routes.tasks.size)
            val bound = bindings()
            assertEquals(id, roles.toSet(), bound.keys)
            assertTrue(id, bound.values.all { it.isNotBlank() })
            if (n > 0) assertEquals(id, previous, bound)
            previous = bound
            val voices = bound.mapValues { HubVoice.decode(it.value) }
            if (library) assertEquals(id, 3, voices.values.map { it.ref }.distinct().size)
            for ((i, line) in lines.withIndex()) {
                verifyTask(routes, routes.tasks[i], line, voices.getValue(line.role))
            }
        }
    }
}
