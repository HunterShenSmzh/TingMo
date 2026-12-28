package cn.tingmo.app

import android.app.Application
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StudioTest {
    private val server = MockWebServer()
    private lateinit var db: Library

    @Before
    fun init() {
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        db = Library(RuntimeEnvironment.getApplication())
    }

    @After
    fun stop() {
        db.close()
        server.shutdown()
    }

    @Test
    fun recoverCorruptionAndKeepBookmarks() {
        val book = db.add(Importer.text("小岛", "第一章\n晴天。\n第二章\n下雨。"))
        val chapters = db.chapters(book)
        db.enqueue(chapters.map { it.id }, 2)
        val ch = chapters.first()
        db.append(ch, Page(db.cast(book), listOf(Cue(1, "晴天。"))), 1)
        val hash = "one".digest()
        val file = db.file(hash)
        file.parentFile!!.mkdirs()
        file.writeBytes(byteArrayOf(1, 2, 3))
        db.clip(ch.id, 1, hash, 5000, 4)
        db.position(book, ch.id, 1, 2100)
        db.recover()
        assertFalse(file.exists())
        assertNull(db.pending())
        assertEquals(0, db.chapter(ch.id)!!.ready)
        assertEquals(1, db.chapter(ch.id)!!.marked)
        assertEquals("晴天。", db.previous(chapters.last()).single().text)
        assertEquals(2100L, db.books().single().offset)
        assertTrue(db.chapters(book).all { it.error.isNotEmpty() })
    }

    @Test
    fun paginationAndErrors() = runBlocking {
        val base = server.url("/").toString().trimEnd('/')
        val cloud = Cloud(ds = base, moss = base)
        answer(
            """{"data":[{"id":"x","name":"一","characteristics":{"gender":"female","age_range":"adult"},"voice_tags":[{"tag_key":"audiobook","label_zh":"有声书"}]}],"has_more":true,"next_cursor":"abc+/xyz"}"""
        )
        answer("""{"data":[{"id":"y","name":"二"},{"id":"z","name":"失效","status":"DISABLED"}],"has_more":false}""")
        val pool = cloud.voices("key")
        assertEquals(2, pool.size)
        assertEquals(listOf("x", "y"), pool.map { it.id })
        assertEquals("female", pool.first().gender)
        assertTrue("有声书" in pool.first().tags)
        server.takeRequest()
        assertEquals("abc+/xyz", server.takeRequest().requestUrl!!.queryParameter("after"))
        answer("""{"message":"bad"}""")
        try {
            cloud.audio(JSONObject(), "test")
            fail()
        } catch (e: IllegalArgumentException) {
            assertTrue("MP3" in e.message.orEmpty())
        }
        Unit
    }

    @Test
    fun retryIsBoundedAndBilled() = runBlocking {
        val book = db.add(Importer.text("雨", "“雨停了。”"))
        val id = db.chapters(book).single().id
        db.enqueue(listOf(id), 1)
        val base = server.url("/").toString().trimEnd('/')
        val studio = Studio(db, Cloud(ds = base, moss = base), { 2000 }, 0)
        repeat(2) {
            answer(
                """{"choices":[{"finish_reason":"stop","message":{"content":"   "}}],"usage":{"prompt_tokens":800,"completion_tokens":20}}"""
            )
        }
        try {
            studio.produce(db.chapter(id)!!, Options(llm = "test")) {}
            fail()
        } catch (_: MarkError) {}
        assertEquals(2, server.requestCount)
        assertEquals(40L, db.bill().out)
        assertTrue(db.lines(id).isEmpty())
        Unit
    }

    private fun answer(s: String) = server.enqueue(MockResponse().setBody(s))

    @Test
    fun repairUsesOnlyMissingIdsAndKeepsOriginalMarks() = runBlocking {
        val batch = Script.segments("他问道：「天亮了？」\n她看了看表。\n「六点了。」\n「走吧。」")
        val first = """{"last":5,"r":[["钟明","male"]],"s":"清晨","m":[[2,"钟明",9,2,0]]}"""
        val patch = """{"last":5,"r":[["小鹿","female"]],"m":[[4,"小鹿",1,0,0],[5,"钟明",0,0,0]]}"""
        for (msg in listOf(first, patch)) {
            answer(
                """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(msg)}}}],"usage":{"completion_tokens":20}}"""
            )
        }
        var repaired = 0
        var billed = 0L
        val cfg = Options(llm = "test")
        val page =
            Cloud(ds = server.url("/").toString().trimEnd('/')).mark(
                batch,
                emptyList(),
                emptyList(),
                cfg,
                onRepair = { repaired = it },
            ) {
                billed += it.output
            }
        assertEquals(2, repaired)
        assertEquals(40L, billed)
        assertEquals(2, server.requestCount)
        server.takeRequest()
        val sent = JSONObject(server.takeRequest().body.readUtf8())
        val data = JSONObject(sent.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertEquals(listOf(4, 5), data.getJSONArray("units").items().map { it.getInt(0) })
        assertEquals("[4,5]", data.getJSONArray("required").toString())
        assertTrue("钟明" in data.getJSONArray("cast").toString())
        assertTrue("天亮" in data.getJSONArray("nearby").toString())
        assertEquals(listOf(NARRATOR, "钟明", NARRATOR, "小鹿", "钟明"), page.lines.map { it.role })
        assertEquals(9, page.lines[1].mood)
        assertEquals("清晨", page.summary)
        val gap =
            assertThrows(MissingQuotes::class.java) {
                Script.decode(first, batch, emptyList(), cfg)
            }
        for (bad in
            listOf(
                patch.replace("[4,", "[2,"),
                patch.replace("[4,", "[5,"),
                """{"last":5,"m":[]}""",
            )) {
            assertThrows(MarkError::class.java) {
                ChapterDirector.repair(first, bad, gap, batch, emptyList(), cfg)
            }
        }
        Unit
    }

    @Test
    fun longChapterOverlapsResumeWithoutDuplicateCalls() = runBlocking {
        val body = (1..135).joinToString("\n") { "他向前走了第${it}步。" }
        val book = db.add(Importer.text("长路", body))
        val ch = db.chapters(book).single()
        db.actors(book, listOf(Actor("明月", "female", "adult", "清亮", listOf("小月"), "locked", true)))
        db.enqueue(listOf(ch.id), 1)
        val base = server.url("/").toString().trimEnd('/')
        val api = Cloud(ds = base, moss = base)
        val cfg = Options(llm = "test")
        fun reply(msg: String) =
            answer(
                """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(msg)}}}]}"""
            )
        fun sent(): JSONObject {
            val envelope = JSONObject(server.takeRequest().body.readUtf8())
            return JSONObject(
                envelope.getJSONArray("messages").getJSONObject(1).getString("content")
            )
        }
        reply("""{"r":[["明月","female","adult","清冷",["月儿"]]],"s":"全章提要"}""")
        reply("""{"last":64,"r":[],"m":[],"s":"六十四步"}""")
        server.enqueue(MockResponse().setResponseCode(402))
        try {
            Studio(db, api).produce(db.chapter(ch.id)!!, cfg) {}
            fail()
        } catch (_: ServiceError) {}
        val survey = sent()
        assertTrue(survey.getString("chapter").contains("第135步"))
        assertTrue(survey.getJSONArray("cast").toString().contains("小月"))
        val first = sent()
        assertEquals("全章提要", first.getString("plan"))
        assertEquals(64, first.getJSONArray("units").length())
        assertTrue(first.getJSONArray("following").getString(0).contains("第65步"))
        val pending = sent()
        assertEquals(64, db.lines(ch.id).size)
        reply("""{"last":128,"r":[],"m":[],"s":"走到128步"}""")
        reply("""{"last":135,"r":[],"m":[],"s":"走完"}""")
        Studio(db, api).produce(db.chapter(ch.id)!!, cfg) {}
        val resumed = sent()
        assertEquals(pending.toString(), resumed.toString())
        assertEquals("六十四步", resumed.getString("summary"))
        assertEquals(8, resumed.getJSONArray("previous").length())
        assertEquals(65, resumed.getJSONArray("units").getJSONArray(0).getInt(0))
        assertEquals(129, sent().getJSONArray("units").getJSONArray(0).getInt(0))
        assertEquals(5, server.requestCount)
        assertEquals(body, db.lines(ch.id).joinToString("\n") { it.text })
        assertTrue(
            db.cast(book)
                .single { it.name == "明月" }
                .let { it.voice == "locked" && "月儿" in it.aliases }
        )
        db.reset(ch.id)
        assertTrue(db.continuity(ch).plan.isEmpty())
        Unit
    }

    @Test
    fun moodOnlyEditKeepsAudioAndMetadata() {
        val book = db.add(Importer.text("雨后", "清晨，雨停了。"))
        val ch = db.chapters(book).first()
        val cue = Cue(1, db.body(ch.id), hints = LineHints(listOf(3 to 4)), start = 0)
        db.append(ch, Page(db.cast(book), listOf(cue), "天晴"), 1)
        db.clip(ch.id, 1, "cached".digest(), 1200, 1234)
        db.edit(ch.id, cue.copy(mood = 6))
        assertEquals(1, db.chapter(ch.id)!!.ready)
        assertEquals(cue.hints, db.lines(ch.id).single().hints)
        db.edit(ch.id, cue.copy(pause = 2))
        assertEquals(0, db.chapter(ch.id)!!.ready)
        db.clip(ch.id, 1, "cached".digest(), 1200, 1234)
        db.edit(ch.id, cue.copy(pause = 2), true)
        assertEquals("", db.lines(ch.id).single().clip)
    }

    @Test
    fun resume() = runBlocking {
        val book = Importer.text("花", "第一章\n她说：“回来！”\n第二章\n她说：“回来！”")
        val id = db.add(book)
        assertEquals(id, db.add(book))
        val ids = db.chapters(id).map { it.id }
        db.enqueue(ids, 2)
        val ch = db.chapter(ids[0])!!
        val base = server.url("/").toString().trimEnd('/')
        val api = Cloud(ds = base, moss = base)
        val studio = Studio(db, api, { 2000 }, 0)
        val config = Options(llm = "a", moss = "b")
        val mark = """{"last":2,"r":[["小华","female","adult","温柔",[]]],"m":[[2,"小华",0,0,0]]}"""
        fun llm(content: String) =
            answer(
                """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(content)}}}],"usage":{"prompt_tokens":200,"completion_tokens":12}}"""
            )
        llm(mark)
        answer(
            """{"data":[{"id":"a","gender":"male","tags":["旁白"]},{"id":"b","gender":"female"}],"has_more":false}"""
        )
        answer("ID3" + "a".repeat(150))
        server.enqueue(MockResponse().setResponseCode(402))
        try {
            studio.produce(ch, config) {}
            fail()
        } catch (e: ServiceError) {
            assertEquals(402, e.code)
        }
        assertEquals(1, db.chapter(ch.id)!!.ready)
        assertEquals(2, db.lines(ch.id).size)
        answer("ID3" + "b".repeat(150))
        studio.produce(ch, config) {}
        assertTrue(db.chapter(ch.id)!!.done)
        assertEquals(5, server.requestCount)
        val ds = server.takeRequest()
        assertTrue(server.takeRequest().path!!.startsWith("/voices/public?"))
        assertEquals("Bearer a", ds.getHeader("Authorization"))
        assertEquals(
            "json_object",
            JSONObject(ds.body.readUtf8()).getJSONObject("response_format").getString("type"),
        )
        val first = server.takeRequest()
        assertEquals("Bearer b", first.getHeader("Authorization"))
        assertEquals("a", JSONObject(first.body.readUtf8()).getString("voice_id"))
        llm(mark)
        studio.produce(db.chapter(ids[1])!!, config) {}
        assertEquals(6, server.requestCount)
        assertEquals(2, db.books().single().ready)
        assertEquals(24L, db.bill(id).out)
        assertEquals(306L, db.bill().bytes)
        db.changeActor(id, db.cast(id).single { it.name == "小华" }.copy(voice = "test"))
        assertTrue(db.chapters(id).all { it.ready == 2 })
        assertEquals(mapOf("小华" to 2), db.revoiceCounts(id, false, db.cast(id)))
        db.clear(id)
        assertEquals(0L, db.bill().bytes)
        assertEquals(2, db.lines(ch.id).size)
        db.clear(id, true)
        assertTrue(db.books().isEmpty())
        Unit
    }
}
