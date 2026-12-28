package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CustomAutoCastTest {
    private val server = MockWebServer()
    private lateinit var db: Library
    private lateinit var cloud: Cloud
    private lateinit var cfg: Options
    private val actor = Actor("小雨", "female", "adult", "清亮温和", priority = 1)

    @Before
    fun open() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val url = "http://127.0.0.1:" + server.port
        db = Library(RuntimeEnvironment.getApplication())
        cloud = Cloud(ds = url, moss = url)
        cfg = Options(
            provider = CustomSpeech,
            custom = CustomTts(
                ApiAccess("$url/speak"),
                voice = "main",
                template = RICH_TEMPLATE,
                describe = true,
                price = "1",
            ),
        )
    }

    @After
    fun close() {
        db.close()
        server.shutdown()
    }

    private fun chapter(text: String): Chapter {
        val book = db.add(Importer.text("试配", text))
        val ch = db.chapters(book).single()
        db.append(ch, Page(listOf(actor), listOf(Cue(1, db.body(ch.id), actor.name))), 1)
        return checkNotNull(db.chapter(ch.id))
    }

    @Test
    fun automaticProductionUsesLocalProfileAndReusesSeriesBindingWithoutLlm() = runBlocking {
        val one = chapter("天色已经放晴了。")
        val two = chapter("明天一起去看海吧。")
        db.saveSeries(Series(0, "试配", listOf(one.book, two.book)))
        val studio = Studio(db, cloud, interval = 0)
        val wave = Pcm(24000, ByteArray(48000), -1).wav()
        for (ch in listOf(one, two)) {
            val opts = if (ch == one) cfg else cfg.copy(custom = cfg.custom.copy(voice = "new"))
            assertEquals(1, db.estimateSpeech(listOf(ch), opts).missing)
            server.enqueue(MockResponse().setBody(Buffer().write(wave)))
            studio.produce(ch, opts, automatic = true) {}
            val request = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/speak", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertEquals("main", body.getString("voice"))
            assertTrue(body.getString("instructions").contains("青年，女声，清亮温和"))
            assertEquals(1, db.estimateSpeech(listOf(db.chapter(ch.id)!!), opts).reused)
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun manualChoiceWinsIfItArrivesDuringBriefGeneration() = runBlocking {
        val ch = chapter("我们就从这个路口转弯。")
        val chosen = CustomVoice("handpicked", "保留我的音色")
        val answer = """{"voices":[[1,"女声柔和，咬字清楚自然，平稳从容。"]]}"""
        server.enqueue(
            MockResponse().setBody(
                """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(answer)}}}],"usage":{"prompt_tokens":25,"completion_tokens":9}}"""
            )
        )
        val cast = customCast(db, cloud, ch, db.lines(ch.id), cfg.copy(llm = "test")) {
            db.actors(ch.book, listOf(actor.withHubBinding(cfg.voiceScope, chosen.encode())))
        }
        assertEquals(1, server.requestCount)
        assertEquals(chosen, CustomVoice.decode(cast.getValue(actor.name).voice))
        assertEquals(
            chosen.encode(),
            db.cast(ch.book).single { it.name == actor.name }.hubBinding(cfg.voiceScope),
        )
    }

    @Test
    fun preserveUserDefaultsAndTemplatesWithoutPrompt() {
        val settings = cfg.custom.copy(prompt = "自选描述")
        assertEquals("自选描述", CustomVoice.forActor(actor, settings).prompt)
        assertEquals(settings.solo(), CustomVoice.forActor(Actor(NARRATOR), settings))
        assertEquals(actor.style, CustomVoice.forActor(actor, CustomTts()).prompt)
    }
}
