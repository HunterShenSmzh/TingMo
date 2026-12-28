package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import okio.Buffer
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoleReaderTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var db: Library
    private val server = MockWebServer()
    private val breeze = RoleReader("hub:$BREEZE_MODEL")
    private val calls = CopyOnWriteArrayList<String>()
    private val cfg get() = Options(moss = "test", merge = false, hub =
        HubSettings(address = "127.0.0.1:" + server.port, pin = false))
    private val api get() = Cloud(okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
        .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS).build(), moss = server.url("/").toString().trimEnd('/'))
    private val studio get() = Studio(db, api, { 1500L }, 0, emptyList())
    private var failHub = false

    @Before fun setup() {
        db = Library(app)
        val wave = Pcm(24000, ByteArray(48000) { if (it % 2 == 0) 37 else 1 }, -1).wav()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path != "/speech" && request.getHeader("Authorization") != null)
                    return MockResponse().setResponseCode(403)
                return when {
                    path == "/speech" -> {
                        calls += "moss:" + JSONObject(request.body.readUtf8()).optString("voice_id")
                        MockResponse().setBody("ID3" + "z".repeat(128))
                    }
                    path == "/api/instances" -> MockResponse().setBody(
                        """[{"id":"active","modelId":"$BREEZE_MODEL","status":"READY"}]""")
                    path == "/api/tasks" -> {
                        calls += "hub"
                        if (failHub) MockResponse().setResponseCode(400)
                        else MockResponse().setBody("""{"id":"take${calls.size}"}""")
                    }
                    path.startsWith("/api/tasks/") -> MockResponse().setBody(
                        """{"id":"${path.substringAfterLast('/')}","modelId":"$BREEZE_MODEL","status":"DONE"}""")
                    path.startsWith("/api/history/$BREEZE_MODEL/") -> MockResponse().setBody(Buffer().write(wave))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After fun close() {
        db.close()
        server.shutdown()
    }

    private fun book(): Long {
        val id = db.add(Manuscript("归航", "", "TXT",
            listOf(Part("一", "风停了。你听！"), Part("二", "明早出发。灯塔亮了。小心！"))))
        db.changeActor(id, Actor(NARRATOR, voice = "story", locked = true))
        db.actors(id, listOf(Actor("小云", voice = "cloud")))
        val chapters = db.chapters(id)
        db.append(chapters[0], Page(emptyList(), listOf(
            Cue(1, "风停了。"), Cue(2, "你听！", "小云", start = 4))), 2)
        db.saveVoices(listOf(Voice("new", "青山")))
        db.append(chapters[1], Page(listOf(Actor("新角色")), listOf(
            Cue(1, "明早出发。", "小云"), Cue(2, "灯塔亮了。", start = 5),
            Cue(3, "小心！", "新角色", start = 10))), 3)
        return id
    }

    @Test fun mixedChapterResumesInOrderAndOnlyTheNarratorChanges() = runBlocking {
        val book = book()
        val (first, second) = db.chapters(book)
        studio.produce(first, cfg) {}
        assertEquals(listOf("moss:story", "moss:cloud"), calls)
        val before = db.lines(first.id)
        db.setRoleReader(book, NARRATOR, breeze, cfg)
        assertEquals(before, db.lines(first.id))
        assertEquals(mapOf(NARRATOR to 1), db.revoiceCounts(book, false, db.cast(book)))
        val plan = db.revoicePlan(book, NARRATOR, cfg)
        assertEquals(1, plan.count)
        assertEquals(2, calls.size)
        studio.revoice(book, NARRATOR, plan.signature, cfg) {}
        assertEquals("hub", calls.last())
        val after = db.lines(first.id)
        assertNotEquals(before.first().clip, after.first().clip)
        assertEquals(before.last(), after.last())
        assertTrue(db.revoiceCounts(book, false, db.cast(book)).isEmpty())
        db.close()
        db = Library(app)
        assertEquals(breeze, db.roleReaders(book)[NARRATOR])
        calls.clear()
        val cost = db.estimateSpeech(listOf(second), cfg)
        assertEquals(3, cost.missing)
        assertTrue(calls.isEmpty())
        failHub = true
        assertTrue(runCatching { studio.produce(second, cfg, automatic = true) {} }.isFailure)
        assertEquals(listOf("moss:cloud", "hub"), calls)
        assertEquals(1, db.chapter(second.id)!!.ready)
        failHub = false
        calls.clear()
        studio.produce(db.chapter(second.id)!!, cfg, automatic = true) {}
        assertEquals(listOf("hub", "moss:new"), calls)
        assertEquals("new", db.cast(book).single { it.name == "新角色" }.voice)
        assertTrue(db.chapter(second.id)!!.done)
        assertEquals(0, db.estimateSpeech(listOf(db.chapter(second.id)!!), cfg).missing)
        assertTrue(db.retakeList(book, cfg).rows.isEmpty())
        calls.clear()
        studio.produce(db.chapter(second.id)!!, cfg, only = 2) {}
        assertEquals(listOf("hub"), calls)
        db.setRoleReader(book, NARRATOR, null, cfg)
        assertEquals(mapOf(NARRATOR to 2), db.revoiceCounts(book, false, db.cast(book)))
        assertEquals("story", db.cast(book).single { it.name == NARRATOR }.voice)
    }

    @Test fun retakeUsesBothReadersAndKeepsUnselectedClips() = runBlocking {
        val book = book()
        val second = db.chapters(book)[1]
        db.setRoleReader(book, NARRATOR, breeze, cfg)
        studio.produce(second, cfg, automatic = true) {}
        val original = db.lines(second.id)
        val people = db.cast(book).associateBy { it.name }
        db.changeActor(book, people.getValue("小云").copy(voice = "cloud-2", locked = true))
        db.changeActor(book, people.getValue(NARRATOR).withHubBinding(
            BREEZE_MODEL, HubVoice("清晰", 175, false).encode()))
        calls.clear()
        val plan = db.planRetakes(book, setOf(ScriptPlace(second.id, 1), ScriptPlace(second.id, 2)), cfg)
        studio.retake(plan, cfg) {}
        assertEquals(listOf("moss:cloud-2", "hub"), calls)
        val updated = db.lines(second.id)
        assertNotEquals(original[0].clip, updated[0].clip)
        assertNotEquals(original[1].clip, updated[1].clip)
        assertEquals(original[2], updated[2])
        assertTrue(db.revoiceCounts(book, false, db.cast(book)).isEmpty())
    }

    @Test fun lockIsBookLocalAndDoesNotAffectSoloOrOtherReaders() {
        val first = book()
        val other = db.add(Importer.text("夜空", "月亮升起来了。"))
        db.saveSeries(Series(0, "航程", listOf(first, other)))
        db.setRoleReader(first, NARRATOR, breeze, cfg)
        val altered = cfg.copy(provider = HubSpeech).chooseSamples(SampleSource.FISH, SampleSource.MOSS)
        assertEquals(SampleSource.BREEZE, db.roleRouting(first, altered)[NARRATOR].samples.primary)
        assertNull(db.roleRouting(first, altered)[NARRATOR].samples.fallback)
        val custom = RoleReader.initial(breeze.model, altered)
        assertEquals(SampleSource.FISH, custom.resolve(cfg).samples.primary)
        assertEquals(SampleSource.MOSS, custom.resolve(cfg).samples.fallback)
        val renamed = cfg.copy(hub = cfg.hub.switchModel("omnivoice"))
        assertEquals(BREEZE_MODEL, db.roleRouting(first, renamed)[NARRATOR].voiceScope)
        assertSame(MossSpeech, db.roleRouting(first, cfg)["新角色"].provider)
        assertSame(MossSpeech, db.roleRouting(other, cfg)[NARRATOR].provider)
        assertSame(MossSpeech, db.roleRouting(first, cfg.copy(singleVoice = "fixed"))[NARRATOR].provider)
        assertTrue(db.roleReaders(other).isEmpty())
        val clone = RoleReader("mimo:CLONE", SampleSource.BREEZE)
        val selected = clone.resolve(cfg)
        assertEquals(SampleSource.BREEZE, selected.samples.primary)
        assertEquals(MiMoMode.CLONE, selected.mimo.mode)
        assertEquals(clone.scope, selected.voiceScope)
        assertEquals("fish:S3_FREE", RoleReader("fish:S3_FREE").resolve(cfg).readerId)
        assertFalse(RoleReader(cfg.custom.scope).matches(cfg.copy(custom = cfg.custom.copy(model = "changed"))))
        assertTrue(runCatching { db.setRoleReader(first, NARRATOR, clone, cfg) }.isFailure)
        assertEquals(breeze, db.roleReaders(first)[NARRATOR])
    }

    @Test fun volumeCopiesAndSeriesRepairsKeepTheOriginalBindingState() {
        val id = book()
        val copy = db.add(Importer.text("雨声", "雨一直下。"))
        val old = db.cast(id).single { it.name == "小云" }
        val voice = HubVoice("明亮", 52, false).encode()
        db.changeActor(id, old.withHubBinding(BREEZE_MODEL, voice))
        db.inherit(copy, id)
        val cfgHub = breeze.resolve(cfg)
        fun state(volume: Long) = PageData(origins = db.roleOrigins(volume)).bindingState(
            db.cast(volume).single { it.name == "小云" }, cfgHub)
        assertEquals(BindingState.MANUAL, state(copy))
        val other = db.add(Importer.text("微风", "风吹过窗台。"))
        db.actors(other, listOf(Actor("小云")))
        db.saveSeries(Series(0, "归途", listOf(id, other)))
        assertEquals(BindingState.MANUAL, state(other))
        val replacement = HubVoice("清晰", 53, false).encode()
        db.bindSeriesVoice(db.seriesId(id)!!, "小云", BREEZE_MODEL, replacement,
            includeIndependent = false, manual = false)
        assertEquals(BindingState.AUTO, state(id))
        assertEquals(BindingState.AUTO, state(other))
        assertEquals(BindingState.MANUAL, state(copy))
    }

    @Test fun manualAutoAndEmptyOriginsSurviveReopening() {
        val id = book()
        db.close()
        db = Library(app)
        val people = db.cast(id).associateBy { it.name }
        val page = PageData(origins = db.roleOrigins(id))
        assertEquals(BindingState.MANUAL, page.bindingState(people.getValue(NARRATOR), cfg))
        assertEquals(BindingState.AUTO, page.bindingState(people.getValue("小云"), cfg))
        assertEquals(BindingState.EMPTY, page.bindingState(Actor("未选"), cfg))
        val hub = breeze.resolve(cfg)
        val v = people.getValue(NARRATOR).withHubBinding(BREEZE_MODEL, HubVoice("清晰", 50, false).encode())
        db.actors(id, listOf(v))
        assertEquals(BindingState.AUTO, PageData(origins = db.roleOrigins(id)).bindingState(v, hub))
        val manual = v.withHubBinding(BREEZE_MODEL, HubVoice("明亮", 52, false).encode())
        db.changeActor(id, manual)
        val latest = PageData(origins = db.roleOrigins(id))
        assertEquals(BindingState.MANUAL, latest.bindingState(manual, hub))
        assertEquals(BindingState.MANUAL, latest.bindingState(manual, cfg))
    }
}
