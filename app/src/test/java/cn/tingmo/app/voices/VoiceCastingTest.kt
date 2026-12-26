package cn.tingmo.app

import android.app.Application
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VoiceCastingTest {
    private val server = MockWebServer()
    private lateinit var db: Library
    private lateinit var api: Cloud
    private val cfg =
        Options(llm = "test", moss = "test", merge = false, casting = VoicePolicy(enabled = true))
    private val warm = "青年女性，清亮温润，语气自然，气息平稳，尾音稍稍上扬。"
    private val calm = "男子中低音，语调舒缓，吐字清晰，适合克制的有声书叙述。"
    private val profile = Actor("林夏", "female", "adult", "清亮", listOf("小夏"), lead = true)

    @Before
    fun setUp() {
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        val root = server.url("/").toString().trimEnd('/')
        api = Cloud(ds = root, moss = root)
        db = Library(RuntimeEnvironment.getApplication())
    }

    @After
    fun close() {
        db.close()
        server.shutdown()
    }

    private fun answer(s: String) = server.enqueue(MockResponse().setBody(s))

    private fun model(json: String) =
        answer(
            """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(json)}}}],"usage":{"prompt_tokens":25,"completion_tokens":9}}"""
        )

    private fun saved(id: String) =
        answer(
            """{"status":"SUCCESS","voice_id":"$id","url":"https://example.invalid/sample.mp3"}"""
        )

    private fun speech() = answer("ID3" + "a".repeat(250))

    private fun body(path: String): JSONObject {
        val request = server.takeRequest()
        assertEquals(path, request.path)
        return JSONObject(request.body.readUtf8())
    }

    private fun studio() = Studio(db, api, { 900L }, 0)

    private fun casting() = VoiceCasting(db, api, RequestGate(0))

    private fun prepared(people: List<Actor>): Chapter {
        val book = db.add(Importer.text("试音", "测试原文。"))
        val ch = db.chapters(book).single()
        val cues = people.mapIndexed { i, a -> Cue(i + 1, "这是第${i+1}句有足够长度的试听台词。", a.name) }
        db.append(ch, Page(people, cues), cues.size)
        db.enqueue(listOf(ch.id), 2)
        return db.chapter(ch.id)!!
    }

    @Test
    fun markOnlyThenDesignAndReuseByAlias() = runBlocking {
        val book = db.add(Importer.text("灯塔", "第一章\n林夏笑了。“你知道我们今天要去哪里吗？”\n第二章\n小夏挥了挥手。“当然是去看灯塔呀。”"))
        val (first, second) = db.chapters(book)
        db.saveVoices(listOf(Voice("unwanted", "公用")))
        db.actors(
            book,
            listOf(Actor(NARRATOR, voice = "already-bound"), Actor("未出场", priority = 1)),
        )
        db.enqueue(listOf(first.id), 1)
        val config =
            cfg.copy(casting = cfg.casting.copy(guest = VoiceMode.PUBLIC, direction = "对白别夸张"))
        model("""{"last":2,"r":[["林夏","female","adult","清亮",["小夏"],1]],"m":[[2,"林夏",1,0,0]]}""")
        studio().produce(db.chapter(first.id)!!, config) {}
        assertEquals(1, server.requestCount)
        assertTrue(
            db.cast(book).single { it.name == "林夏" }.let { it.voice.isBlank() && it.rank == 1 }
        )
        val mark = body("/chat/completions")
        assertTrue(mark.toString().contains("第六项"))
        db.finish(first.id)
        db.enqueue(listOf(first.id, second.id), 2)
        model("""{"voices":[[1,"$warm"]]}""")
        saved("private-1")
        speech()
        speech()
        studio().produce(db.chapter(first.id)!!, config) {}
        val desc = body("/chat/completions")
        assertEquals("json_object", desc.getJSONObject("response_format").getString("type"))
        val content =
            JSONObject(desc.getJSONArray("messages").getJSONObject(1).getString("content"))
        val roles = content.getJSONArray("roles")
        assertEquals(1, roles.length())
        assertEquals("林夏", roles.getJSONObject(0).getString("name"))
        assertTrue("林夏笑了" in roles.toString() && "哪里吗" in roles.toString())
        assertEquals("对白别夸张", content.getString("preference"))
        assertFalse(content.toString().contains("already-bound"))
        val job = body("/voice/generations")
        assertTrue(job.getBoolean("create_voice"))
        assertEquals("url", job.getString("delivery_method"))
        assertEquals(warm, job.getString("instruction"))
        assertEquals("already-bound", body("/speech").getString("voice_id"))
        assertEquals("private-1", body("/speech").getString("voice_id"))
        assertEquals("private-1", db.personal("test").single().id)
        assertTrue(db.personal("other").isEmpty())
        assertEquals(18, db.bill(book).out.toInt())
        db.close()
        db = Library(RuntimeEnvironment.getApplication())
        val role = db.cast(book).single { it.name == "林夏" }
        assertTrue(role.locked && role.brief == warm && !role.designPending)
        db.changeActor(book, role.copy(priority = 3))
        model("""{"last":2,"r":[["小夏","female","adult","低沉",[],0]],"m":[[2,"小夏",0,0,0]]}""")
        speech()
        speech()
        studio().produce(db.chapter(second.id)!!, config) {}
        body("/chat/completions")
        assertEquals("already-bound", body("/speech").getString("voice_id"))
        assertEquals("private-1", body("/speech").getString("voice_id"))
        assertEquals(8, server.requestCount)
        assertTrue(db.cast(book).single { it.name == "未出场" }.voice.isBlank())
        assertEquals(3, db.cast(book).single { it.name == "林夏" }.rank)
        assertTrue(db.chapter(second.id)!!.done)
    }

    @Test
    fun explicitPublicOnlyAndManualStopsBeforeCreating() = runBlocking {
        val ch =
            prepared(
                listOf(
                    profile.copy(brief = warm),
                    Actor("船夫"),
                    Actor("阿青", priority = 2, lead = true),
                )
            )
        val policy = cfg.casting.copy(guest = VoiceMode.PUBLIC, support = VoiceMode.MANUAL)
        db.saveVoices(listOf(Voice("shared", "公用")))
        val lines = db.lines(ch.id)
        try {
            casting().resolve(ch, lines, cfg.copy(casting = policy)) {}
            fail()
        } catch (e: IllegalStateException) {
            assertTrue("阿青" in e.message.orEmpty())
        }
        assertEquals(0, server.requestCount)
        db.changeActor(ch.book, db.cast(ch.book).single { it.name == "阿青" }.copy(voice = "chosen"))
        saved("mine")
        val out = casting().resolve(ch, lines, cfg.copy(llm = "", casting = policy)) {}
        assertEquals("mine", out["林夏"]?.voice)
        assertEquals("shared", out["船夫"]?.voice)
        assertEquals("chosen", out["阿青"]?.voice)
        assertEquals("", out[NARRATOR]?.voice)
        assertEquals(1, server.requestCount)
        assertEquals(warm, body("/voice/generations").getString("instruction"))
        Unit
    }

    @Test
    fun failedCreationRetainsOtherBindingsAndBriefs() = runBlocking {
        val ch = prepared(listOf(Actor(NARRATOR), profile))
        val lines = db.lines(ch.id)
        model("""{"voices":[[2,"$warm"],[1,"$calm"]]}""")
        saved("n")
        server.enqueue(MockResponse().setResponseCode(402))
        try {
            casting().resolve(ch, lines, cfg) {}
            fail()
        } catch (e: ServiceError) {
            assertEquals(402, e.code)
        }
        val old = db.cast(ch.book).associateBy { it.name }
        assertEquals("n", old[NARRATOR]?.voice)
        assertEquals(warm, old["林夏"]?.brief)
        assertFalse(old.getValue("林夏").designPending)
        assertEquals(3, server.requestCount)
        saved("s")
        val roles = casting().resolve(ch, lines, cfg) {}
        assertEquals(4, server.requestCount)
        assertEquals("s", roles.getValue("林夏").voice)
        assertEquals(2, db.personal("test").size)
        body("/chat/completions")
        val first = body("/voice/generations")
        assertEquals(calm, first.getString("instruction"))
        val failed = body("/voice/generations")
        val last = body("/voice/generations")
        assertEquals(failed.getString("instruction"), last.getString("instruction"))
        assertEquals(
            (first.getString("input").length + last.getString("input").length).toLong(),
            db.bill().chars,
        )
        Unit
    }

    @Test
    fun unconfirmedRemoteResultBlocksSilentRepeatEvenAfterRestart() = runBlocking {
        val ch = prepared(listOf(profile.copy(brief = warm)))
        val lines = db.lines(ch.id)
        answer("""{"status":"SUCCESS","url":"https://example.invalid/only.mp3"}""")
        try {
            casting().resolve(ch, lines, cfg) {}
            fail()
        } catch (e: IllegalStateException) {
            assertTrue("待核对" in e.message.orEmpty())
        }
        db.close()
        db = Library(RuntimeEnvironment.getApplication())
        db.recover()
        val role = db.cast(ch.book).single { it.name == "林夏" }
        assertTrue(role.designPending)
        for (policy in listOf(cfg.casting, VoicePolicy())) {
            try {
                casting().resolve(ch, lines, cfg.copy(casting = policy)) {}
                fail()
            } catch (e: IllegalStateException) {
                assertTrue("待核对" in e.message.orEmpty())
            }
        }
        assertEquals(1, server.requestCount)
        db.changeActor(ch.book, role.copy(voice = "found-in-account", locked = true))
        val resolved = casting().resolve(ch, lines, cfg) {}
        assertFalse(resolved.getValue("林夏").designPending)
        assertEquals("found-in-account", resolved.getValue("林夏").voice)
        assertEquals(1, server.requestCount)
        Unit
    }

    @Test
    fun budgetAcrossChaptersOnlyCountsNewVoices() = runBlocking {
        val book = db.add(Importer.text("远行", "第一章\n回来。\n第二章\n再见。"))
        val (a, b) = db.chapters(book)
        db.append(a, Page(listOf(profile.copy(brief = warm)), listOf(Cue(1, "回来。", "林夏"))), 1)
        db.append(
            b,
            Page(
                listOf(Actor("林叔", brief = calm)),
                listOf(Cue(1, "走吧。", "林夏"), Cue(2, "再见。", "林叔")),
            ),
            2,
        )
        val flow = casting()
        val config = cfg.copy(casting = cfg.casting.copy(limit = 1))
        saved("one")
        flow.resolve(a, db.lines(a.id), config) {}
        try {
            flow.resolve(b, db.lines(b.id), config) {}
            fail()
        } catch (e: IllegalStateException) {
            assertTrue("上限" in e.message.orEmpty())
        }
        assertEquals(1, server.requestCount)
        saved("two")
        val result = casting().resolve(b, db.lines(b.id), config) {}
        assertEquals("one", result["林夏"]?.voice)
        assertEquals("two", result["林叔"]?.voice)
        assertEquals(2, server.requestCount)
        Unit
    }

    @Test
    fun invalidBriefDoesNotCreateAnyVoice() = runBlocking {
        val ch = prepared(listOf(profile, Actor(NARRATOR)))
        val lines = db.lines(ch.id)
        for (data in
            listOf(
                """[[1,"$calm"],[1,"$warm"]]""",
                """[[1,"$calm"]]""",
                """[[1,"$calm"],[3,"$warm"]]""",
                """[[1,"$calm"],[2," "]]""",
            )) {
            model("""{"voices":$data}""")
            try {
                casting().resolve(ch, lines, cfg) {}
                fail()
            } catch (_: MarkError) {}
        }
        assertTrue(
            db.cast(ch.book).all { it.brief.isBlank() && !it.designPending && it.voice.isBlank() }
        )
        assertEquals(4, server.requestCount)
        assertEquals(36L, db.bill().out)
        Unit
    }

    @Test
    fun batchIdsAreLocalAndNeverDisplaceBindings() = runBlocking {
        val actors = (1..8).map { profile.copy(name = "来客$it", aliases = emptyList()) }
        val ch = prepared(actors)
        val lines = db.lines(ch.id)
        for (chunk in actors.chunked(6)) {
            val rows = chunk.indices.reversed().map { listOf(it + 1, chunk[it].name + warm) }
            model(JSONObject().put("voices", org.json.JSONArray(rows)).toString())
            chunk.forEach { saved("id-" + it.name) }
        }
        val out = casting().resolve(ch, lines, cfg) {}
        assertEquals(10, server.requestCount)
        for (chunk in actors.chunked(6)) {
            val data =
                JSONObject(
                    body("/chat/completions")
                        .getJSONArray("messages")
                        .getJSONObject(1)
                        .getString("content")
                )
            assertEquals(chunk.size, data.getJSONArray("roles").length())
            if (chunk.size == 2) assertTrue(data.getJSONArray("otherVoices").length() > 0)
            for (a in chunk) {
                assertEquals(a.name + warm, body("/voice/generations").getString("instruction"))
                assertEquals("id-" + a.name, out.getValue(a.name).voice)
            }
        }
        assertEquals(8, db.personal("test").size)
        assertEquals(out, casting().resolve(ch, lines, cfg.copy(casting = VoicePolicy())) {})
        assertEquals(10, server.requestCount)
        Unit
    }

    @Test
    fun interruptedReservationMustBeExplicitlyReleased() = runBlocking {
        val ch = prepared(listOf(profile.copy(brief = warm)))
        db.reserveVoice(ch.book, profile.name, warm)
        assertThrows(IllegalStateException::class.java) {
            db.reserveVoice(ch.book, profile.name, warm)
        }
        db.releaseVoice(ch.book, profile.name)
        saved("verified")
        val out = casting().resolve(ch, db.lines(ch.id), cfg) {}
        assertEquals(1, server.requestCount)
        assertEquals("verified", out[profile.name]?.voice)
        assertThrows(IllegalStateException::class.java) {
            db.reserveVoice(ch.book, profile.name, warm)
        }
        Unit
    }

    @Test
    fun settingsAndNoPublicFallback() = runBlocking {
        val vault = Vault(RuntimeEnvironment.getApplication())
        assertFalse(vault.read().casting.enabled)
        val choice =
            VoicePolicy(
                true,
                false,
                VoiceMode.CUSTOM,
                VoiceMode.MANUAL,
                VoiceMode.PUBLIC,
                "安静自然",
                5,
            )
        vault.save(Options(casting = choice))
        assertEquals(choice, Vault(RuntimeEnvironment.getApplication()).read().casting)
        val ch = prepared(listOf(profile))
        val lines = db.lines(ch.id)
        db.saveVoices(listOf(Voice("p", "公用")))
        try {
            casting().resolve(ch, lines, cfg.copy(casting = VoicePolicy(publicWhenOff = false))) {}
            fail()
        } catch (e: IllegalStateException) {
            assertTrue("手动选声" in e.message.orEmpty())
        }
        assertEquals(0, server.requestCount)
        assertEquals(
            "p",
            casting().resolve(ch, lines, cfg.copy(casting = VoicePolicy())) {}["林夏"]?.voice,
        )
        assertEquals("p", casting().resolve(ch, lines, cfg) {}["林夏"]?.voice)
        assertEquals(0, server.requestCount)
        Unit
    }
}
