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

    @Test
    fun reviewedScriptFillsOnlyMissingVoicesWithoutReanalysis() = runBlocking {
        val book = db.add(Manuscript("已校对", "", "TXT", listOf(Part("一", "风起。"), Part("二", "风停。"))))
        val (first, second) = db.chapters(book)
        val narrator = Actor(NARRATOR, voice = "kept", locked = true)
        val other = Actor("船长", brief = calm)
        val actors = listOf(narrator, profile, other, Actor("未出场"))
        val lines =
            listOf(
                Cue(1, "风起。", speech = "风起了。"),
                Cue(2, "「好！」", profile.name),
                Cue(3, "「出发。」", other.name),
            )
        db.append(first, Page(actors, lines), 3)
        db.edit(first.id, lines.first())
        assertEquals("风起了。", db.lines(first.id).first().speech)
        db.append(second, Page(emptyList(), listOf(Cue(1, "「好的。」", profile.name))), 1)
        val chapters = db.chapters(book)
        val plan = db.reviewedVoices(chapters, cfg)
        assertEquals(setOf(profile.name, other.name), plan.designs)
        assertEquals(setOf(profile.name), plan.prompts)
        assertTrue(plan.publicVoices.isEmpty())
        assertEquals(0, server.requestCount)
        model("""{"voices":[[1,"$warm"]]}""")
        saved("new-a")
        saved("new-b")
        repeat(4) { speech() }
        db.enqueue(chapters.map { it.id }, REVIEWED_AUDIO)
        val engine = studio()
        assertEquals(0, db.processQueue { engine.produce(it, cfg) {} })
        assertEquals(7, server.requestCount)
        val desc = body("/chat/completions")
        val content =
            JSONObject(desc.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertTrue(content.has("roles") && !content.has("units") && !content.has("chapter"))
        assertEquals(warm, body("/voice/generations").getString("instruction"))
        assertEquals(calm, body("/voice/generations").getString("instruction"))
        val n = body("/speech")
        assertEquals("kept", n.getString("voice_id"))
        assertTrue("风起了。" in n.getString("input"))
        assertEquals(
            listOf("new-a", "new-b", "new-a"),
            List(3) { body("/speech").getString("voice_id") },
        )
        assertEquals(lines.map { it.text }, db.lines(first.id).map { it.text })
        assertEquals(warm, db.cast(book).single { it.name == profile.name }.brief)
        assertEquals(calm, db.cast(book).single { it.name == other.name }.brief)
        assertTrue(db.chapters(book).all { it.done })
        assertTrue(db.reviewedVoices(db.chapters(book), cfg).prompts.isEmpty())
    }

    @Test
    fun reviewedUnpickedAndExcessRolesUsePublicVoicesWithinCap() = runBlocking {
        val people =
            listOf(
                profile.copy(brief = warm),
                Actor("未选择", priority = 2),
                Actor("超限", priority = 3),
            )
        val ch = prepared(people)
        db.pauseAll()
        db.enqueue(listOf(ch.id), REVIEWED_AUDIO)
        db.saveVoices(listOf(Voice("pub", "公用"), Voice("other", "另一位")))
        val settings = cfg.copy(casting = cfg.casting.copy(support = VoiceMode.MANUAL, limit = 1))
        val plan = db.reviewedVoices(listOf(db.pending()!!), settings)
        assertEquals(1, plan.unpicked)
        assertEquals(1, plan.overLimit)
        assertEquals(setOf("未选择", "超限"), plan.publicVoices)
        assertTrue(plan.prompts.isEmpty())
        saved("designed")
        val voices = casting().resolve(db.pending()!!, db.lines(ch.id), settings) {}
        assertEquals("designed", voices.getValue(profile.name).voice)
        assertEquals(setOf("pub","other"), setOf(voices.getValue("未选择").voice, voices.getValue("超限").voice))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun reviewedFallbackDoesNotChargeForInvalidDesignOrRetryPending() = runBlocking {
        val ch = prepared(listOf(profile))
        db.pauseAll()
        db.enqueue(listOf(ch.id), REVIEWED_AUDIO)
        val active = db.pending()!!
        db.saveVoices(listOf(Voice("pub", "公用")))
        val noKey = db.reviewedVoices(listOf(active), cfg.copy(llm = ""))
        assertEquals(setOf(profile.name), noKey.publicVoices)
        assertEquals(1, noKey.unavailable)
        assertTrue(noKey.prompts.isEmpty())
        db.reserveVoice(ch.book, profile.name, "")
        assertTrue(runCatching { db.reviewedVoices(listOf(active), cfg) }.isFailure)
        assertTrue(runCatching { casting().resolve(active, db.lines(ch.id), cfg) {} }.isFailure)
        assertEquals(0, server.requestCount)
        db.releaseVoice(ch.book, profile.name)
        model("""{"voices":[]}""")
        val result = casting().resolve(active, db.lines(ch.id), cfg) {}
        assertEquals(1, server.requestCount)
        assertEquals("pub", result.getValue(profile.name).voice)
        assertTrue(db.personal("test").isEmpty())
    }

    @Test
    fun invalidBriefDoesNotTransferItsRequestToAnotherChapter() = runBlocking {
        val book = db.add(Manuscript("选声", "", "TXT", listOf(Part("一", "开场。"), Part("二", "结束。"))))
        val chapters = db.chapters(book)
        val settings = cfg.copy(casting = cfg.casting.copy(limit = 1))
        for ((ch, actor) in chapters.zip(listOf(profile, Actor("船长")))) {
            db.append(ch, Page(listOf(actor), listOf(Cue(1, "你好。", actor.name))), 1)
        }
        db.saveVoices(listOf(Voice("pub", "公用"), Voice("other", "另一位")))
        val plan = db.reviewedVoices(chapters, settings)
        assertEquals(setOf(profile.name), plan.prompts)
        assertEquals(setOf("船长"), plan.publicVoices)
        model("""{"voices":[]}""")
        server.enqueue(MockResponse().setResponseCode(403))
        db.enqueue(chapters.map { it.id }, REVIEWED_AUDIO)
        val engine = casting()
        for (ch in chapters) {
            engine.resolve(db.chapter(ch.id)!!, db.lines(ch.id), settings) {}
        }
        assertEquals(1, server.requestCount)
        assertEquals(setOf("pub","other"),
            db.cast(book).filter { it.name in setOf(profile.name, "船长") }.map { it.voice }.toSet())
    }

    @Test
    fun reviewedExternalVoicesRespectServiceScopeAndUseDefaultOnInvalidBrief() = runBlocking {
        val ch = prepared(listOf(profile.copy(voice = "moss-kept")))
        db.pauseAll()
        db.enqueue(listOf(ch.id), REVIEWED_AUDIO)
        val active = db.pending()!!
        val lines = db.lines(ch.id)
        val custom =
            cfg.copy(
                provider = CustomSpeech,
                custom = CustomTts(template = RICH_TEMPLATE, describe = true),
            )
        val hub = cfg.copy(provider = HubSpeech, hub = HubSettings(describe = true))
        assertTrue(db.reviewedVoices(listOf(active), custom.copy(llm = "")).prompts.isEmpty())
        assertEquals(setOf(profile.name), db.reviewedVoices(listOf(active), custom).prompts)
        model("""{"voices":[[1,"$warm"]]}""")
        val voice = customCast(db, api, active, lines, custom) {}.getValue(profile.name)
        assertEquals(warm, CustomVoice.decode(voice.voice).prompt)
        assertTrue(db.reviewedVoices(listOf(active), custom).prompts.isEmpty())
        assertEquals(setOf(profile.name), db.reviewedVoices(listOf(active), hub).prompts)
        model("""{"voices":[]}""")
        val default = hubCast(db, api, active, lines, hub) {}.getValue(profile.name)
        assertEquals(HubVoice.forActor(profile, hub.hub), HubVoice.decode(default.voice))
        assertTrue(db.reviewedVoices(listOf(active), hub).prompts.isEmpty())
        assertEquals("moss-kept", db.cast(ch.book).single { it.name == profile.name }.voice)
        assertEquals(2, server.requestCount)
    }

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
        assertEquals("林夏", db.personal("test").single().name)
        db.rememberVoices(
            "test",
            listOf(Voice("private-1", "257055322", personal = true)),
            sync = true,
        )
        assertEquals("林夏", db.personal("test").single().name)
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
    fun publicPoolRefreshesWithoutAssigningDuplicateVoicesAndHonorsManualChoices() = runBlocking {
        val ch = prepared(listOf(profile, profile.copy(name = "来客", aliases = emptyList())))
        db.saveVoices(listOf(Voice("first", "公用")))
        val options = cfg.copy(casting = VoicePolicy())
        val lines = db.lines(ch.id)
        answer("""{"data":[{"id":"first","name":"一号","gender":"female"}]}""")
        val failure = runCatching { casting().resolve(ch, lines, options) {} }.exceptionOrNull()
        assertTrue(failure.toString(), "公用音色不足" in failure?.message.orEmpty())
        assertTrue(db.cast(ch.book).all { it.voice.isBlank() })
        answer("""{"data":[{"id":"first","gender":"female"},{"id":"second","gender":"male"}]}""")
        val roles = casting().resolve(ch, lines, options) {}
        assertEquals(setOf("first","second"), setOf(roles.getValue("来客").voice, roles.getValue(profile.name).voice))
        for (name in listOf("来客", profile.name))
            db.changeActor(ch.book, roles.getValue(name).copy(voice = "first", locked = true))
        val kept = casting().resolve(ch, lines, options) {}
        assertTrue(listOf("来客", profile.name).all { kept.getValue(it).voice == "first" })
        assertEquals(2, server.requestCount)
        assertTrue(db.charges().isEmpty())
    }

    @Test
    fun previousVolumesPendingCreationBlocksASecondCharge() = runBlocking {
        val ch = prepared(listOf(profile.copy(brief = warm)))
        val next = db.add(Importer.text("第二卷", "雨停了。"))
        db.saveSeries(Series(0, "四季", listOf(ch.book, next)))
        db.reserveVoice(ch.book, profile.name, warm)
        val future = db.chapters(next).single()
        val lines = listOf(Cue(1, "雨停了。", profile.name))
        db.append(future, Page(listOf(profile.copy(brief = warm)), lines), 1)
        saved("unused")
        val options = cfg.copy(allowance = Allowance(1.0))
        val err = runCatching { casting().resolve(future, lines, options) {} }.exceptionOrNull()
        assertTrue(err.toString(), "其他卷" in err?.message.orEmpty())
        assertEquals(0, server.requestCount)
        assertEquals(0.0, options.allowance!!.total, 1e-9)
        assertTrue(db.charges().isEmpty())
    }

    @Test
    fun mossRejectedOrUndeliveredDesignReleasesFullHoldButUnknownResponseKeepsIt() = runBlocking {
        val ch = prepared(listOf(profile.copy(brief = warm)))
        val lines = db.lines(ch.id)
        val budget = Allowance(1.0)
        val options = cfg.copy(allowance = budget)
        val down = Cloud(okhttp3.OkHttpClient.Builder().addInterceptor {
            throw java.net.UnknownHostException()
        }.build())
        val missing = runCatching { VoiceCasting(db, down, RequestGate(0)).resolve(ch, lines, options) {} }
        assertTrue(missing.exceptionOrNull() is NetworkDrop)
        assertEquals(0.0, budget.total, 1e-10)
        assertFalse(db.cast(ch.book).single { it.name == profile.name }.designPending)
        server.enqueue(MockResponse().setResponseCode(402))
        val refusal = runCatching { casting().resolve(ch, lines, options) {} }.exceptionOrNull()
        assertEquals(402, (refusal as ServiceError).code)
        assertEquals(0.0, budget.total, 1e-10)
        assertFalse(db.cast(ch.book).single { it.name == profile.name }.designPending)
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        saved("must-not-repeat")
        val unknown = runCatching { casting().resolve(ch, lines, options) {} }.exceptionOrNull()
        assertTrue(unknown.toString(), "待核对" in unknown?.message.orEmpty())
        assertTrue(budget.total > 0.0)
        assertTrue(db.cast(ch.book).single { it.name == profile.name }.designPending)
        assertTrue(db.charges().isEmpty())
        assertEquals(2, server.requestCount)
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
        db.saveVoices(listOf(Voice("public", "公用")))
        val fallback = flow.resolve(b, db.lines(b.id), config) {}
        assertEquals("public", fallback["林叔"]?.voice)
        assertEquals(1, server.requestCount)
        val result = casting().resolve(b, db.lines(b.id), config) {}
        assertEquals("one", result["林夏"]?.voice)
        assertEquals("public", result["林叔"]?.voice)
        assertEquals(1, server.requestCount)
        Unit
    }

    @Test
    fun invalidBriefFallsBackToPublicVoicesWithoutBuyingDesigns() = runBlocking {
        val ch = prepared(listOf(profile, Actor(NARRATOR)))
        val lines = db.lines(ch.id)
        db.saveVoices(listOf(Voice("shared", "公用"), Voice("other", "另一位")))
        for (data in
            listOf(
                """[[1,"$calm"],[1,"$warm"]]""",
                """[[1,"$calm"]]""",
                """[[1,"$calm"],[3,"$warm"]]""",
                """[[1,"$calm"],[2," "]]""",
            )) {
            model("""{"voices":$data}""")
            val roles = casting().resolve(ch, lines, cfg) {}
            assertTrue(roles.values.all { !it.designPending && it.brief.isBlank() })
            assertEquals(setOf("shared","other"), roles.values.map { it.voice }.toSet())
            db.actors(ch.book, roles.values.map { it.copy(voice = "") })
        }
        assertTrue(
            db.cast(ch.book).all { it.brief.isBlank() && !it.designPending && it.voice.isBlank() }
        )
        assertEquals(4, server.requestCount)
        assertEquals(36L, db.bill().out)
        assertEquals(setOf("shared","other"),
            casting().resolve(ch, lines, cfg.copy(llm = "")) {}.values.map { it.voice }.toSet())
        assertEquals(4, server.requestCount)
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
