package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import okio.Buffer
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TranslationTest {
    private val server = MockWebServer()
    private lateinit var db: Library
    private val base
        get() = "http://127.0.0.1:" + server.port

    private val studio
        get() = Studio(db, Cloud(ds = base + "/ds", moss = base + "/wrong"), interval = 0)

    private val cfg
        get() =
            Options(
                llm = "test",
                provider = CustomSpeech,
                custom = CustomTts(ApiAccess(base + "/voice"), template = RICH_TEMPLATE),
            )

    @Before
    fun init() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        db = Library(RuntimeEnvironment.getApplication())
    }

    @After
    fun stop() {
        db.close()
        server.shutdown()
    }

    private fun reply(json: String) {
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(json)}}}],"usage":{"prompt_tokens":20,"completion_tokens":12}}"""
                )
        )
    }

    private fun wav() =
        server.enqueue(
            MockResponse().setBody(Buffer().write(Pcm(24000, ByteArray(48000), -1).wav()))
        )

    private fun take(path: String): JSONObject {
        val req = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        assertEquals(path, req.path)
        return JSONObject(req.body.readUtf8())
    }

    private fun script(): Long {
        val book = db.add(Importer.text("雨", "It rained.\n「走吧！」"))
        val ch = db.chapters(book).single()
        db.append(
            ch,
            Page(
                listOf(Actor("小雨")),
                listOf(
                    Cue(1, "It rained.", lang = "English", start = 0),
                    Cue(2, "「走吧！」", "小雨", mood = 1, start = 11),
                ),
            ),
            2,
        )
        return book
    }

    @Test
    fun bilingualDraftKeepsSourceAndReusesTranslatedWordsForAudioAndRevoice() = runBlocking {
        val book = script()
        val id = db.chapters(book).single().id
        val original = db.body(id)
        db.setListeningLanguage(book, ListeningLanguage("Chinese", "Japanese"))
        reply("""{"lines":[[1,"下雨了。"],[2,"行こう！"]]}""")
        db.enqueue(listOf(id), 1)
        studio.produce(db.chapter(id)!!, cfg) {}
        db.finish(id)
        val request = take("/ds/chat/completions")
        val rows =
            JSONObject(request.getJSONArray("messages").getJSONObject(1).getString("content"))
                .getJSONArray("rows")
        assertEquals("Chinese", rows.getJSONArray(0).getString(2))
        assertEquals("Japanese", rows.getJSONArray(1).getString(2))
        assertEquals(original, db.body(id))
        val drafts = db.lines(id)
        assertEquals(listOf("下雨了。", "行こう！"), drafts.map { it.transcript })
        assertEquals(11, drafts.last().start)
        assertTrue(drafts.all { it.clip.isEmpty() && it.speech.isEmpty() })
        wav()
        wav()
        studio.produce(db.chapter(id)!!, cfg.copy(llm = "")) {}
        val a = take("/voice")
        val b = take("/voice")
        assertEquals("下雨了。", a.getString("text"))
        assertEquals("zh", a.getString("language"))
        assertEquals("行こう！", b.getString("text"))
        assertEquals("ja", b.getString("language"))
        assertEquals("小雨", b.getString("speaker"))
        val actor = db.cast(book).single { it.name == "小雨" }
        db.changeActor(book, actor.withHubBinding(cfg.voiceScope, CustomVoice("new", "").encode()))
        val plan = db.revoicePlan(book, actor.name, cfg)
        wav()
        studio.revoice(book, actor.name, plan.signature, cfg.copy(llm = "")) {}
        assertEquals("行こう！", take("/voice").getString("text"))
        db.setListeningLanguage(book, ListeningLanguage())
        assertTrue(db.chapter(id)!!.languageConflict)
        assertTrue(runCatching { studio.produce(db.chapter(id)!!, cfg, only = 1) {} }.isFailure)
        assertEquals(2, db.chapter(id)!!.ready)
        db.clearChapterAudio(id)
        wav()
        studio.produce(db.chapter(id)!!, cfg, only = 1) {}
        assertEquals("It rained.", take("/voice").getString("text"))
        assertNull(db.lines(id).first().dub)
        assertEquals(5, server.requestCount)
    }

    @Test
    fun pageTranslationSkipsEarlierLinesAndHonorsManualEdits() = runBlocking {
        val book = script()
        db.setListeningLanguage(book, ListeningLanguage("Chinese", "Chinese"))
        val ch = db.chapters(book).single()
        reply("""{"lines":[[2,"出发吧！"]]}""")
        wav()
        studio.produce(ch, cfg, fromCue = 2) {}
        val request = take("/ds/chat/completions")
        val rows =
            JSONObject(request.getJSONArray("messages").getJSONObject(1).getString("content"))
                .getJSONArray("rows")
        assertEquals(1, rows.length())
        assertEquals(2, rows.getJSONArray(0).getInt(0))
        assertEquals("出发吧！", take("/voice").getString("text"))
        val first = db.lines(ch.id).first()
        assertNull(first.dub)
        db.edit(ch.id, first.copy(speech = "落雨了。", lang = "Chinese"))
        wav()
        studio.produce(db.chapter(ch.id)!!, cfg.copy(llm = "")) {}
        assertEquals("落雨了。", take("/voice").getString("text"))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun misalignedTranslationStopsBeforeAudioButRecordsUsage() = runBlocking {
        val book = script()
        db.setListeningLanguage(book, ListeningLanguage("Chinese", "Japanese"))
        val ch = db.chapters(book).single()
        reply("""{"lines":[[2,"错位"],[1,"错位"]]}""")
        assertTrue(runCatching { studio.produce(ch, cfg) {} }.exceptionOrNull() is MarkError)
        assertTrue(db.lines(ch.id).all { it.dub == null && it.clip.isBlank() })
        assertEquals(1, server.requestCount)
        assertEquals("DeepSeek", db.charges(book).single().charge.meter.provider)
    }

    @Test
    fun onlyDialogueTranslatesAndChangingToNarratorInvalidatesTheDraft() = runBlocking {
        val book = script()
        db.setListeningLanguage(book, ListeningLanguage("", "Japanese"))
        val ch = db.chapters(book).single()
        db.enqueue(listOf(ch.id), 1)
        reply("""{"lines":[[2,"行こう！"]]}""")
        studio.produce(db.chapter(ch.id)!!, cfg) {}
        db.finish(ch.id)
        val request = take("/ds/chat/completions")
        val rows =
            JSONObject(request.getJSONArray("messages").getJSONObject(1).getString("content"))
                .getJSONArray("rows")
        assertEquals(1, rows.length())
        assertEquals(2, rows.getJSONArray(0).getInt(0))
        val lines = db.lines(ch.id)
        assertEquals("It rained.", lines.first().transcript)
        assertNull(lines.first().dub)
        assertEquals("行こう！", lines.last().transcript)
        db.edit(ch.id, lines.last().copy(role = NARRATOR))
        assertNull(db.lines(ch.id).last().dub)
        studio.produce(db.chapter(ch.id)!!.copy(queue = 1), cfg.copy(llm = "")) {}
        assertEquals(1, server.requestCount)
    }

    @Test
    fun onlyDialogueAndHubRestrictions() {
        val plan = ListeningLanguage("", "Japanese")
        assertEquals("", plan.target(NARRATOR))
        assertEquals("Japanese", plan.target("小星"))
        assertEquals(plan, ListeningLanguage.read(plan.encode()))
        val mio = Options(provider = HubSpeech, hub = HubSettings(modelId = "irodori_tts"))
        mio.checkLanguage(plan)
        assertTrue(
            runCatching { mio.checkLanguage(ListeningLanguage("Chinese", "Japanese")) }.isFailure
        )
    }
}
