package cn.tingmo.app

import android.app.Application
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import okio.Buffer
import org.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PipelineTest {
    private val server = MockWebServer()
    private lateinit var db: Library
    private lateinit var cloud: Cloud
    private val cfg = Options(llm = "local", moss = "test", merge = false)

    @Before
    fun init() {
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        val root = server.url("/").toString().trimEnd('/')
        cloud = Cloud(ds = root, moss = root)
        db = Library(RuntimeEnvironment.getApplication())
    }

    @After
    fun stop() {
        db.close()
        server.shutdown()
    }

    private fun answer(body: String) = server.enqueue(MockResponse().setBody(body))

    @Test
    fun entireNovelChapter() = runBlocking {
        val source = (1..1800).joinToString("\n") { "第${it}次出发时，两人路过那条小河。他问：“今天还会下雨吗？”" }
        val m = Importer.text("长篇", source)
        assertTrue(m.parts.size >= 7)
        assertTrue(
            m.parts.all {
                it.body.length <= 8500 &&
                    it.body.count { c -> c == '“' } == it.body.count { c -> c == '”' }
            }
        )
        val book = db.add(m)
        val chapters = db.chapters(book)
        db.enqueue(chapters.map { it.id }, 1)
        val sent = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = JSONObject(request.body.readUtf8())
                    sent += body
                    val input =
                        JSONObject(
                            body.getJSONArray("messages").getJSONObject(1).getString("content")
                        )
                    val response =
                        JSONObject()
                            .put("s", "问天气")
                            .put(
                                "r",
                                JSONArray().put(JSONArray(listOf("旅人", "male", "adult", "温和"))),
                            )
                    input.optJSONArray("units")?.let { a ->
                        val rows = a.items()
                        response.put("last", rows.last().getInt(0))
                        response.put(
                            "m",
                            JSONArray(
                                rows
                                    .filter { it.getInt(1) == 1 }
                                    .map { listOf(it.getInt(0), "旅人", 0, 0, 0) }
                            ),
                        )
                    }
                    return MockResponse()
                        .setBody(
                            """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(response.toString())}}}]}"""
                        )
                }
            }
        val studio = Studio(db, cloud)
        val all = mutableListOf<Cue>()
        for (c in chapters) {
            studio.produce(db.chapter(c.id)!!, cfg) {}
            all += db.lines(c.id)
            db.finish(c.id)
        }
        val transcript = all.joinToString("") { it.text }
        assertEquals(source.replace("\n", ""), transcript)
        assertEquals(1800, all.count { it.role == "旅人" })
        assertTrue(all.all { (it.role == "旅人") == it.text.startsWith("“") })
        var surveys = 0
        var lookahead = 0
        var covered = 0
        sent.forEachIndexed { index, body ->
            val input =
                JSONObject(body.getJSONArray("messages").getJSONObject(1).getString("content"))
            val previous = input.getJSONArray("previous")
            assertTrue(previous.length() <= 8)
            if (covered >= 8) {
                assertEquals(8, previous.length())
                assertEquals("问天气", input.getString("summary"))
                assertEquals(all[covered - 1].text, previous.getJSONArray(7).getString(1))
            }
            if (input.has("chapter")) {
                assertEquals(4096, body.getInt("max_tokens"))
                surveys++
            } else {
                assertTrue(index > 0)
                assertEquals(6144, body.getInt("max_tokens"))
                assertEquals("问天气", input.getString("plan"))
                val rows = input.getJSONArray("units").items()
                assertTrue(rows.size in 1..64 && rows.sumOf { it.getString(2).length } <= 2800)
                covered += rows.size
                val after = input.getJSONArray("following")
                if (after.length() > 0) {
                    assertTrue(after.length() <= 4)
                    assertEquals(all[covered].text, after.getString(0))
                    lookahead++
                }
            }
        }
        assertEquals(all.size, covered)
        assertEquals(chapters.size, surveys)
        assertTrue(lookahead > surveys)
        println(
            "LONG source=${source.length} sections=${chapters.size} units=$covered surveys=$surveys marks=${sent.size-surveys}"
        )
        Unit
    }

    @Test
    fun oversizedCastAndQuoteContext() {
        val people = (1..3200).map { Actor("角色编号" + it.toString().padStart(4, '0'), style = "温柔") }
        val block = Script.segments("角色编号3199说：“明日\n带上雨具\n再去。”")
        val json = Script.request(block, people, listOf(Cue(1, "以前", "角色编号3200")), cfg)
        val cast =
            JSONObject(json.getJSONArray("messages").getJSONObject(1).getString("content"))
                .getJSONArray("cast")
        assertTrue(cast.length() in 2..1500)
        assertEquals("角色编号3199", cast.getJSONArray(0).getString(0))
        assertEquals("角色编号3200", cast.getJSONArray(1).getString(0))
        assertEquals(listOf(false, true, true, true), block.map { it.quoted })
    }

    @Test
    fun pronounsTermsAndPronunciation() {
        val quote = Script.segments("我点头。“好。”")
        val page =
            Script.decode(
                """{"r":[["我","male"]],"last":2,"m":[[1,"我",0,0,0],[2,"我",0,0,0]],"d":[[1,"点头","dian tou"]]}""",
                quote,
                emptyList(),
                cfg,
            )
        assertEquals(NARRATOR, page.lines.first().role)
        assertEquals("第一人称说话人", page.lines.last().role)
        assertTrue(page.lines.first().hints.readings.isEmpty())
        assertTrue(Script.segments("这个招式名为「飞花」的变体。").none { it.quoted })
        assertEquals("晴天。", MossSpeech.input(Cue(2, "晴\u200c天。"), cfg))
        fun unnamed(t: String) =
            Script.decode(
                    """{"r":[["她","female"]],"last":1,"m":[[1,"她",0,0,0]]}""",
                    Script.segments(t),
                    emptyList(),
                    cfg,
                )
                .lines
                .single()
                .role
        assertNotEquals(unnamed("“走吧。”"), unnamed("“停下。”"))
    }

    @Test
    fun quotedTitlesListsAndReview() {
        val terms = Script.segments("那就是「求真」、「好学」。『风雨！』的动画化启动。")
        assertEquals(3, terms.count { it.term })
        assertTrue(terms.none { it.quoted })
        val lines = (1..4).map { Cue(it, "“你来？”", "同一人") }
        assertEquals(4, CueReview.reasons(lines).size)
        assertTrue(CueReview.reasons(lines.map { it.copy(role = NARRATOR) }).isEmpty())
    }

    @Test
    fun castPrioritiesAndInheritance() {
        val people =
            listOf(
                Actor("临时", "female"),
                Actor("主角", "female", style = "清亮温柔", appearances = 7),
                Actor("老友", voice = "locked", locked = true),
            )
        val voices =
            listOf(
                Voice("1", "柔和", "female", tags = "甜美"),
                Voice("2", "柔和", "female"),
                Voice("mine", "清亮温柔", "female", personal = true),
            )
        val result = Casting.assign(people, voices)
        assertEquals("1", result.single { it.name == "主角" }.voice)
        assertEquals("2", result.single { it.name == "临时" }.voice)
        assertEquals("locked", result.single { it.name == "老友" }.voice)
        val a = db.add(Importer.text("卷一", "春雨。"))
        val b = db.add(Importer.text("卷二", "夏夜。"))
        db.actors(a, result)
        db.actors(b, listOf(Actor("在场", aliases = listOf("老友"))))
        assertEquals(2, db.inherit(b, a))
        assertEquals(0, db.inherit(b, a))
        assertTrue(db.cast(b).none { it.name == "老友" })
    }

    private fun stream(done: Boolean = true): String {
        val raw =
            ByteArray(64000) { i -> if ((i / 4) in 6900..9200) 0 else if (i % 2 == 0) 0 else 10 }
        val frames =
            listOf(
                """{"type":"speech.created","format":"pcm","channels":2,"bit_depth":16,"sample_rate":16000}""",
                """{"type":"speech.audio.delta","audio":"${Base64.getEncoder().encodeToString(raw)}"}""",
                """{"type":"speech.audio.done","usage":{"input_characters":23}}""",
            )
        return frames.take(if (done) 3 else 2).joinToString("") { "data: $it\n\n" }
    }

    private fun ready(texts: List<String>): Chapter {
        val b = db.add(Importer.text("示例", texts.joinToString("\n")))
        val c = db.chapters(b).single()
        db.append(
            c,
            Page(listOf(Actor(NARRATOR, voice = "v")), texts.mapIndexed { i, t -> Cue(i + 1, t) }),
            texts.size,
        )
        db.enqueue(listOf(c.id), 2)
        return db.chapter(c.id)!!
    }

    @Test
    fun estimateUsesActualMissingRequestsAndDoesNotSpend() = runBlocking {
        val c = ready(listOf("已配。", "手稿。", "复用。", "复用。", "静音。", "坏片。"))
        val hash = "old".digest()
        db.file(hash).parentFile!!.mkdirs()
        db.file(hash).writeBytes(ByteArray(200))
        db.clip(c.id, 1, hash, 1000, 200)
        db.clip(c.id, 6, "missing".digest(), 1000, 200)
        db.edit(c.id, db.lines(c.id)[1].copy(speech = "改写𠀀。", pause = 2))
        db.saveRule(TextRule(c.book, "静音。", "", VOICE))
        val chapter = db.chapter(c.id)!!
        val plan = db.estimateSpeech(listOf(chapter), cfg)
        assertEquals(1, plan.silent)
        assertEquals(2, plan.reused)
        assertEquals(3, plan.missing)
        assertEquals("改写𠀀。[pause 0.2s]复用。坏片。".characters().toLong(), plan.characters)
        assertEquals(0, server.requestCount)
        assertTrue(db.charges(c.book).isEmpty())
        repeat(3) { answer("ID3" + "b".repeat(150)) }
        Studio(db, cloud, { 900 }, 0).produce(chapter, cfg) {}
        assertEquals(3, server.requestCount)
        assertEquals(plan.characters, db.bill().chars)
        assertEquals(plan.price, db.bill().high, 1e-9)
        val finished = db.estimateSpeech(listOf(db.chapter(c.id)!!), cfg)
        assertEquals(6, finished.reused)
        assertEquals(0L, finished.characters)
        assertEquals(0.0, finished.price, 0.0)
    }

    @Test
    fun mergedPriceUsesPauseMarkersAndSkipsCompleteCachedTakes() = runBlocking {
        val c = ready(listOf("起风了。", "往回走。"))
        val options = cfg.copy(merge = true)
        val merged = db.estimateSpeech(listOf(c), options)
        assertEquals("起风了。[pause 0.3s]往回走。".characters().toLong(), merged.characters)
        val suffix = db.estimateSpeech(listOf(c), options, fromCue = 2)
        assertEquals("往回走。".characters().toLong(), suffix.characters)
        val otherBook = db.add(Importer.text("复用", "复用的音频。"))
        val other = db.chapters(otherBook).single()
        db.append(other, Page(emptyList(), db.lines(c.id)), 2)
        val hashes = Takes.plan(db.lines(c.id), mapOf(NARRATOR to "v"), options).single().hashes
        db.file(hashes.first()).parentFile!!.mkdirs()
        for ((index, hash) in hashes.withIndex()) {
            db.file(hash).writeBytes(ByteArray(150))
            db.clip(other.id, index + 1, hash, 850, 150)
        }
        val hit = db.estimateSpeech(listOf(c), options)
        assertEquals(2, hit.reused)
        assertEquals(0L, hit.characters)
        db.file(hashes.first()).writeBytes(ByteArray(100))
        assertEquals(merged, db.estimateSpeech(listOf(c), options))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun cancelledRetakeDoesNotLoseAudioOrPausedBatch() = runBlocking {
        val ch = ready(listOf("飞鸟。", "松林。"))
        val studio = Studio(db, cloud, { 1200 }, 0)
        answer("ID3" + "x".repeat(150))
        studio.produce(ch, cfg, only = 1) {}
        db.pauseAll()
        val paused = db.jobGroups()
        val old = db.lines(ch.id).first()
        val charges = db.charges(ch.book)
        db.enqueue(listOf(ch.id), 2, only = 1)
        val edit = CueRevision(old, old.copy(speech = "飞鸟归林。"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val work = launch { studio.produce(db.pending()!!, cfg, only = 1, revision = edit) {} }
        withTimeout(6000) { while (server.requestCount < 2) delay(20) }
        work.cancelAndJoin()
        db.recover()
        assertEquals(old, db.lines(ch.id).first())
        assertTrue(db.hasClip(old))
        assertEquals(charges, db.charges(ch.book))
        assertEquals(paused, db.jobGroups())
        assertNull(db.pending())
    }

    @Test
    fun editedRetakeIsAtomicAndRestorable() = runBlocking {
        val ch = ready(listOf("灯光。", "晚风。"))
        val studio = Studio(db, cloud, { 1200 }, 0)
        repeat(2) { answer("ID3" + "x".repeat(150)) }
        studio.produce(ch, cfg) {}
        val original = db.lines(ch.id)
        val old = original.first()
        val edit = CueRevision(old, old.copy(speech = "灯火。", mood = 4, pause = 2))
        val revision = CueRevision.read(old, edit.bundle())
        val quote =
            db.estimateSpeech(listOf(db.chapter(ch.id)!!), cfg, only = 1, revision = revision)
        assertEquals("灯火。[pause 0.2s]".characters().toLong(), quote.characters)
        val before = db.bill()
        server.enqueue(MockResponse().setResponseCode(402))
        suspend fun retake() =
            studio.produce(db.chapter(ch.id)!!, cfg, only = 1, revision = revision) {}
        assertTrue(runCatching { retake() }.exceptionOrNull() is ServiceError)
        db.prune()
        assertEquals(original, db.lines(ch.id))
        assertTrue(db.hasClip(old))
        assertEquals(before, db.bill())
        answer("ID3" + "y".repeat(250))
        retake()
        db.recover()
        assertEquals(old, db.previousRecording(ch.id, 1))
        val current = db.lines(ch.id)
        assertEquals(original.last(), current.last())
        assertNotEquals(old.clip, current.first().clip)
        assertEquals("灯火。", current.first().speech)
        assertEquals(before.chars + quote.characters, db.bill().chars)
        assertTrue(runCatching { retake() }.isFailure)
        assertEquals(4, server.requestCount)
        db.restoreRecording(ch.id, old)
        db.prune()
        assertEquals(original, db.lines(ch.id))
        assertFalse(db.hasClip(current.first()))
        assertTrue(db.chapter(ch.id)!!.done)
        assertEquals(before.chars + quote.characters, db.bill().chars)
    }

    @Test
    fun pageListenReusesGapsAndKeepsEarlierLinesAndPausedBatch() = runBlocking {
        val texts = listOf("灯塔熄灭了。", "海面起风了。", "船开了。", "灯塔熄灭了。", "终于靠岸了。")
        val ch = ready(texts)
        db.pauseAll()
        val batch = db.jobs()
        val raw = db.body(ch.id)
        val at = raw.indexOf(texts[1])
        assertEquals(2, db.pageListenPlan(ch.id, at - 1).first)
        assertEquals(4, db.pageListenPlan(ch.id, raw.lastIndexOf(texts[0]) + 1).first)
        fun cache(n: Int): String {
            val hash = "saved-$n".digest()
            db.file(hash).parentFile!!.mkdirs()
            db.file(hash).writeBytes(ByteArray(150))
            db.clip(ch.id, n, hash, 1234, 150)
            return hash
        }
        val saved2 = cache(2)
        val saved4 = cache(4)
        val plan = db.pageListenPlan(ch.id, at + 2)
        assertEquals(2, plan.first)
        assertEquals(2, plan.reuse)
        assertEquals(2, plan.missing)
        assertTrue(plan.cachedStart)
        assertEquals(texts[2].length + texts[4].length, plan.characters)
        db.beginPage(ch.id)
        val studio = Studio(db, cloud, { 0 }, 0)
        val opts = cfg.copy(streaming = true, merge = true)
        answer(stream())
        server.enqueue(MockResponse().setResponseCode(402))
        val fail = runCatching {
            studio.produce(db.chapter(ch.id)!!, opts, fromCue = plan.first) {}
        }
        assertEquals(402, (fail.exceptionOrNull() as? ServiceError)?.code)
        db.endPage(ch.id, "余额不足")
        db.recover()
        val again = db.pageListenPlan(ch.id, at)
        assertEquals(1, again.missing)
        assertEquals(3, again.reuse)
        db.beginPage(ch.id)
        answer(stream())
        studio.produce(db.chapter(ch.id)!!, opts, fromCue = again.first) {}
        db.endPage(ch.id)
        val rows = db.lines(ch.id)
        assertEquals("", rows[0].clip)
        assertEquals(saved2, rows[1].clip)
        assertEquals(saved4, rows[3].clip)
        assertEquals(0, db.pageListenPlan(ch.id, at).missing)
        assertEquals(batch, db.jobs())
        assertEquals(0, db.chapter(ch.id)!!.queue)
        assertEquals(3, server.requestCount)
        for (i in listOf(2, 4, 4)) assertEquals(
            texts[i],
            JSONObject(server.takeRequest().body.readUtf8()).getString("input"),
        )
        assertEquals(46L, db.bill().chars)
        Unit
    }

    @Test
    fun pageWaitsForRequestedCueAndExtendsOnlyThroughContiguousAudio() = runBlocking {
        val ch = ready(listOf("序。", "甲。", "乙。", "丙。", "丁。"))
        fun cache(n: Int) {
            val hash = "clip-$n".digest()
            db.file(hash).parentFile!!.mkdirs()
            db.file(hash).writeBytes(ByteArray(160))
            db.clip(ch.id, n, hash, 1000, 160)
        }
        cache(1)
        cache(4)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { db.awaitPlayable(ch.id, 2) }
        assertFalse(waiting.isCompleted)
        cache(5)
        yield()
        assertFalse(waiting.isCompleted)
        cache(2)
        withTimeout(2000) { waiting.await() }
        val list = db.contiguous(db.lines(ch.id), 1)
        assertEquals(listOf(2), list.map { it.id })
        val playing = Listening(db.books().single(), db.chapter(ch.id)!!, list, starts(list))
        assertTrue(playing.canGrow)
        cache(3)
        val next = db.contiguous(db.lines(ch.id), list.last().id)
        assertEquals(listOf(3, 4, 5), next.map { it.id })
        assertFalse(playing.copy(lines = list + next).canGrow)
        db.file(db.lines(ch.id)[2].clip).writeBytes(ByteArray(10))
        assertEquals(1, db.pageListenPlan(ch.id, 0).missing)
        db.pauseAll()
        assertTrue(runCatching { db.awaitPlayable(ch.id, 3) }.isFailure)
        Unit
    }

    @Test
    fun pageOnFreshBookAnalyzesInContextButOnlyVoicesTheSuffix() = runBlocking {
        val book = db.add(Importer.text("码头", "她说：“回来！”"))
        val ch = db.chapters(book).single()
        val plan = db.pageListenPlan(ch.id, db.body(ch.id).indexOf("来"))
        assertTrue(plan.needsScript)
        assertEquals(2, plan.first)
        assertEquals(1, plan.missing)
        db.beginPage(ch.id)
        val mark = """{"last":2,"r":[["小华","female","adult","温柔",[]]],"m":[[2,"小华",0,0,0]]}"""
        answer(
            """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(mark)}}}]}"""
        )
        answer(
            """{"data":[{"id":"a","gender":"male","tags":["旁白"]},{"id":"b","gender":"female"}],"has_more":false}"""
        )
        answer(stream())
        Studio(db, cloud, { 0 }, 0).produce(
            db.chapter(ch.id)!!,
            cfg.copy(streaming = true),
            fromCue = plan.first,
        ) {}
        val rows = db.lines(ch.id)
        assertEquals(2, rows.size)
        assertTrue(rows.first().clip.isBlank())
        assertTrue(db.hasClip(rows.last()))
        assertEquals("小华", rows.last().role)
        assertEquals(3, server.requestCount)
        assertTrue(server.takeRequest().body.readUtf8().contains("她说"))
        assertTrue(server.takeRequest().path!!.contains("voices/public"))
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("回来！", body.getString("input"))
        assertEquals("b", body.getString("voice_id"))
        Unit
    }

    @Test
    fun streamMergeResumeAndEdit() = runBlocking {
        val c = ready(listOf("下雨了。", "回家吧。"))
        val options = cfg.copy(merge = true)
        val studio = Studio(db, cloud, { 0 }, 0)
        answer(stream(false))
        try {
            studio.produce(c, options) {}
            fail()
        } catch (_: IOException) {}
        assertEquals(0, db.chapter(c.id)!!.ready)
        assertEquals(0L, db.bill().chars)
        answer(stream())
        studio.produce(c, options) {}
        val rows = db.lines(c.id)
        assertEquals(2, db.chapter(c.id)!!.ready)
        assertEquals(23L, db.bill().chars)
        assertEquals(UsageOrigin.API, db.charges().single().charge.origin)
        val request = JSONObject(server.takeRequest().body.readUtf8())
        assertTrue(request.getBoolean("stream"))
        assertEquals("sse", request.getString("stream_format"))
        assertEquals("下雨了。[pause 0.3s]回家吧。", request.getString("input"))
        assertFalse(request.has("delivery_method"))
        assertTrue(rows.all { it.duration in 430..570 && db.file(it.clip).extension == "wav" })
        val joined = rows.flatMap { db.file(it.clip).readBytes().drop(44) }.toByteArray()
        val original = SpeechStream.read(Buffer().writeUtf8(stream()))
        assertArrayEquals(original.bytes, joined)
        db.recover()
        studio.produce(db.chapter(c.id)!!, options) {}
        assertEquals(2, server.requestCount)
        db.edit(c.id, rows[1].copy(speech = "回去吧。"))
        assertEquals(1, db.chapter(c.id)!!.ready)
        assertEquals(rows[0].clip, db.lines(c.id).first().clip)
        Unit
    }

    @Test
    fun directSpeechCostsOneRequestAndCountsFinalUnicodeInput() = runBlocking {
        val c = ready(listOf("小船🚢。"))
        val first = db.lines(c.id).single()
        db.edit(c.id, first.copy(pause = 3))
        val options =
            cfg.copy(
                merge = false,
                streaming = false,
                prices = PriceBook.defaults.copy(speech = UnitPrice(.5, 10000)),
            )
        val studio = Studio(db, cloud, { 1080 }, 0)
        answer("ID3" + "a".repeat(130))
        studio.produce(c, options) {}
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("audio", body.getString("delivery_method"))
        assertEquals("小船🚢。[pause 0.3s]", body.getString("input"))
        assertEquals(16L, db.bill().chars)
        assertEquals(.0008, db.bill().high, 1e-12)
        assertEquals(UsageOrigin.LOCAL, db.charges().single().charge.origin)
        studio.produce(db.chapter(c.id)!!, options.copy(prices = PriceBook.defaults)) {}
        assertEquals(1, server.requestCount)
        assertEquals(.0008, db.bill().high, 1e-12)
        Unit
    }

    @Test
    fun retryTransientSpeechWithBoundedBackoffAndDebitSuccessOnce() = runBlocking {
        val ch = ready(listOf("慢慢走。"))
        val labels = mutableListOf<String>()
        val budget = Allowance(1.0)
        for (code in listOf(502, 503, 504)) server.enqueue(MockResponse().setResponseCode(code))
        answer("ID3" + "a".repeat(130))
        Studio(db, cloud, { 900 }, 0, listOf(20L, 30L, 40L)).produce(
            ch,
            cfg.copy(allowance = budget, parallelism = 3),
        ) {
            labels += it.label
        }
        assertEquals(4, server.requestCount)
        assertEquals(1, List(4) { server.takeRequest().body.readUtf8() }.distinct().size)
        assertEquals(3, labels.count { "秒后重试" in it })
        assertTrue(labels.any { "503" in it && "单路" in it })
        assertEquals(1, db.chapter(ch.id)!!.ready)
        assertEquals(4L, db.bill().chars)
        assertEquals(db.bill().high * 4, budget.total, 1e-10)
        Unit
    }

    @Test
    fun exhaustedSpeechRetryKeepsProgressAndIdentifiesFailedLine() = runBlocking {
        val ch = ready(listOf("第一句。", "第二句。", "第三句。"))
        val studio = Studio(db, cloud, { 850 }, 0, listOf(1L, 1L, 1L))
        answer("ID3" + "b".repeat(140))
        repeat(4) { server.enqueue(MockResponse().setResponseCode(502)) }
        val fail = runCatching { studio.produce(ch, cfg) {} }.exceptionOrNull() as ServiceError
        assertEquals(502, fail.code)
        val reason = fail.userMessage()
        listOf("第 1 章", "第 2 句", NARRATOR, "502", "已重试 3 次", "可能重复计费").forEach {
            assertTrue(reason, it in reason)
        }
        db.finish(ch.id, reason)
        db.pauseAll()
        assertEquals(listOf(ch.id), db.jobs().ids)
        assertEquals(1, db.chapter(ch.id)!!.ready)
        assertEquals(5, server.requestCount)
        val first = db.lines(ch.id).first().clip
        db.enqueue(db.jobs().ids, 2)
        repeat(2) { answer("ID3" + "c".repeat(140)) }
        studio.produce(db.pending()!!, cfg) {}
        assertEquals(7, server.requestCount)
        assertEquals(first, db.lines(ch.id).first().clip)
        assertTrue(db.chapter(ch.id)!!.done)
        Unit
    }

    @Test
    fun retryMergedAudioAndHonorRateLimitWithoutNestedRetries() = runBlocking {
        val ch = ready(listOf("下雨了。", "回家吧。"))
        val options = cfg.copy(merge = true, allowance = Allowance(.1))
        val studio = Studio(db, cloud, { 0 }, 0, listOf(1L, 1L, 1L))
        repeat(4) { server.enqueue(MockResponse().setResponseCode(429)) }
        val e = runCatching { studio.produce(ch, options) {} }.exceptionOrNull() as ServiceError
        assertEquals(429, e.code)
        assertTrue(e.userMessage(), "第 1–2 句" in e.userMessage())
        assertEquals(4, server.requestCount)
        assertEquals(0.0, options.allowance!!.total, 1e-10)
        server.enqueue(MockResponse().setResponseCode(503))
        answer(stream())
        studio.produce(ch, options) {}
        assertEquals(6, server.requestCount)
        assertEquals(2, db.chapter(ch.id)!!.ready)
        assertEquals(23L, db.bill().chars)
        Unit
    }

    @Test
    fun stopBeforeRetryIfReservationWouldExceedCap() = runBlocking {
        val ch = ready(listOf("小路。"))
        server.enqueue(MockResponse().setResponseCode(502))
        val budget = Allowance(MossSpeech.charge(3).high)
        val e =
            runCatching {
                Studio(db, cloud, { 0 }, 0, listOf(1L, 1L, 1L)).produce(
                    ch,
                    cfg.copy(allowance = budget),
                ) {}
            }
                .exceptionOrNull()!!
        assertTrue(e.message.orEmpty(), "预算" in e.message.orEmpty() && "502" in e.message.orEmpty())
        assertEquals(1, server.requestCount)
        assertEquals(0L, db.bill().chars)
        Unit
    }

    @Test
    fun retryAfterCanBeCancelledBeforeAnotherSend() = runBlocking {
        val ch = ready(listOf("春天。", "夏天。"))
        val waiting = CompletableDeferred<Unit>()
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "35"))
        val job = launch {
            Studio(db, cloud, { 0 }, 200, listOf(1L, 1L, 1L)).produce(
                ch,
                cfg.copy(parallelism = 2),
            ) {
                if ("35 秒后重试" in it.label) waiting.complete(Unit)
            }
        }
        withTimeout(5000) { waiting.await() }
        delay(300)
        withTimeout(2000) { job.cancelAndJoin() }
        assertEquals(1, server.requestCount)
        assertEquals(0, db.chapter(ch.id)!!.ready)
        Unit
    }

    @Test
    fun longProviderCooldownPausesAndDesignNeverRetries() = runBlocking {
        val ch = ready(listOf("夜色。"))
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "180"))
        val e =
            runCatching { Studio(db, cloud, { 0 }, 0).produce(ch, cfg) {} }.exceptionOrNull()
                as ServiceError
        assertTrue(e.userMessage(), "请稍后继续" in e.userMessage())
        assertEquals(1, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(502))
        val design = runCatching { cloud.design("test", "低沉男声", "这里是测试文本。", true) }
        assertEquals(502, (design.exceptionOrNull() as ServiceError).code)
        assertEquals(2, server.requestCount)
        Unit
    }

    @Test
    fun concurrencyOrderedReuse() = runBlocking {
        val c = ready(listOf("甲。", "乙。", "丙。", "甲。", "丁。", "戊。", "己。"))
        val peak = AtomicInteger()
        val active = AtomicInteger()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val t = JSONObject(request.body.readUtf8()).getString("input")
                    val now = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, now) }
                    Thread.sleep(if (t == "甲。") 350 else 100)
                    active.decrementAndGet()
                    return MockResponse().setBody("ID3" + t.repeat(90))
                }
            }
        Studio(db, cloud, { 1050 }, 0).produce(c, cfg.copy(parallelism = 3)) {}
        assertTrue(peak.get() in 2..3)
        assertEquals(6, server.requestCount)
        val rows = db.lines(c.id)
        assertEquals(rows[0].clip, rows[3].clip)
        assertEquals(12L, db.bill().chars)
        assertTrue(rows.all { db.file(it.clip).readText().startsWith("ID3" + it.text) })
        assertEquals(7, db.chapter(c.id)!!.ready)
        Unit
    }

    @Test
    fun cancelResumeQueue() = runBlocking {
        val c = ready(listOf("甲。", "乙。", "丙。"))
        val studio = Studio(db, cloud, { 900 }, 0)
        answer("ID3" + "a".repeat(130))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val work = launch { studio.produce(c, cfg) {} }
        withTimeout(6000) { while (server.requestCount < 2) delay(20) }
        work.cancelAndJoin()
        db.pauseAll()
        assertEquals(1, db.chapter(c.id)!!.ready)
        db.enqueue(listOf(c.id), 2)
        repeat(2) { answer("ID3" + "b".repeat(150)) }
        studio.produce(db.chapter(c.id)!!, cfg) {}
        assertEquals(4, server.requestCount)
        assertTrue(db.chapter(c.id)!!.done)
        Unit
    }

    @Test
    fun voiceLabContractAndIsolation() = runBlocking {
        answer("""{"status":"SUCCESS","url":"https://example.org/test.mp3"}""")
        assertNull(cloud.design("k", "年轻", "你好", false).voice)
        assertFalse(JSONObject(server.takeRequest().body.readUtf8()).getBoolean("create_voice"))
        answer("""{"status":"SUCCESS","url":"https://example.org/test.mp3","voice_id":"mine"}""")
        val v = cloud.design("k", "年轻", "你好", true).voice!!
        assertTrue(JSONObject(server.takeRequest().body.readUtf8()).getBoolean("create_voice"))
        db.rememberVoices("k", listOf(v))
        assertTrue(db.personal("b").isEmpty())
        assertEquals("mine", db.personal("k").single().id)
        answer(
            """{"data":[{"id":"a","name":"一","status":"ACTIVE","audio_sample_url":"https://example.org/1"}],"has_more":true,"next_cursor":"next"}"""
        )
        answer("""{"data":[{"id":"b","status":"PENDING"}]}""")
        val voices = cloud.voices("k", true)
        assertTrue(server.takeRequest().path!!.startsWith("/voices/private?limit="))
        assertTrue(server.takeRequest().path!!.contains("after=next"))
        assertEquals(1, voices.count { it.personal && it.available && it.sample.isNotBlank() })
        db.rememberVoices("k", voices, true)
        db.saveVoices(listOf(Voice("p", "公开")))
        assertEquals(2, db.personal("k").size)
        assertEquals(1, db.voices().size)
        try {
            cloud.register("k", "名", VoiceSample(byteArrayOf(10), "mp3", 30001))
            fail()
        } catch (_: IllegalArgumentException) {}
        answer("""{"id":"created","name":"测试"}""")
        assertEquals(
            "created",
            cloud.register("k", "名", VoiceSample("ID3test".toByteArray(), "mp3", 23000)).id,
        )
        val upload = server.takeRequest()
        assertEquals("/voices", upload.path)
        assertTrue(upload.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
        assertTrue(upload.body.readUtf8().contains("audio_sample"))
        Unit
    }
}
