package cn.tingmo.app

import android.app.Application
import java.io.*
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Optional suite for the original seven-book demo pack. Never contact real services. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EditionFlowTest {
    @Test
    fun sevenEpubsThroughBothQueuesAndRestore() = runBlocking {
        val root = System.getenv("TINGMO_DEMO_DIR")
        Assume.assumeTrue(!root.isNullOrBlank())
        val files =
            File(checkNotNull(root))
                .listFiles()
                .orEmpty()
                .filter { it.extension == "epub" }
                .sorted()
        assertEquals(7, files.size)
        val app = RuntimeEnvironment.getApplication()
        val marks = AtomicInteger()
        val reads = AtomicInteger()
        val memories = AtomicInteger()
        val voice = Base64.getEncoder().encodeToString(ByteArray(24000))
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val obj = JSONObject(request.body.readUtf8())
                        if (obj.has("messages")) {
                            if (obj.getString("model") != FLASH)
                                return MockResponse().setResponseCode(400)
                            val data =
                                JSONObject(
                                    obj.getJSONArray("messages")
                                        .getJSONObject(1)
                                        .getString("content")
                                )
                            if (data.has("earlier")) memories.incrementAndGet()
                            val units = data.getJSONArray("units").items()
                            val m =
                                units
                                    .filter { it.getInt(1) == 1 }
                                    .map { listOf(it.getInt(0), NARRATOR, 0, 0, 0) }
                            val page =
                                JSONObject()
                                    .put("m", JSONArray(m))
                                    .put("r", JSONArray())
                                    .put("last", units.last().getInt(0))
                                    .put("s", "一行人抵达目的地")
                            marks.incrementAndGet()
                            return MockResponse()
                                .setBody(
                                    """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(page.toString())}}}]}"""
                                )
                        }
                        reads.incrementAndGet()
                        val frames =
                            listOf(
                                """{"type":"speech.created","format":"pcm","channels":2,"bit_depth":16,"sample_rate":16000}""",
                                """{"type":"speech.audio.delta","audio":"$voice"}""",
                                """{"type":"speech.audio.done","usage":{"input_characters":${obj.getString("input").length}}}""",
                            )
                        return MockResponse().setBody(frames.joinToString("") { "data: $it\n\n" })
                    }
                }
            val url = server.url("/").toString().trimEnd('/')
            val cloud = Cloud(ds = url, moss = url)
            Library(app).use { db ->
                val ids = files.map { db.add(Importer.fromFile(it, it.name)) }
                val series = listOf(ids[0], ids[2], ids[1])
                db.saveSeries(Series(0, "雾港", series))
                db.saveSeries(Series(0, "长安夜笺", ids.subList(3, 5)))
                val all = series + ids.drop(3)
                val studio = Studio(db, cloud, { 800 }, 0L)
                val cfg = Options(llm = "test", streaming = true, merge = false)
                suspend fun drain(mode: Int, config: Options) {
                    while (true) {
                        val c = db.pending() ?: break
                        assertEquals(mode, c.queue)
                        studio.produce(c, config) {}
                        db.finish(c.id)
                    }
                }
                for (book in all) {
                    val chapters = db.chapters(book)
                    assertEquals(3, chapters.size)
                    db.enqueue(chapters.map { it.id }, 1)
                    drain(1, cfg)
                    assertTrue(db.proofList(book).analyze.isEmpty())
                    assertTrue(db.chapters(book).all { it.scripted && !it.done })
                    val first = chapters.first()
                    db.flagCue(first.id, 1, true)
                    db.acceptProof(db.proofList(book, ProofFilter.FLAG).rows.single(), true)
                    db.edit(first.id, db.lines(first.id).first().copy(speech = "灯火亮了。"))
                    db.changeActor(book, Actor(NARRATOR, voice = "narrator", locked = true))
                }
                assertEquals(0, reads.get())
                assertEquals(21, marks.get())
                assertEquals(9, memories.get())
                for (book in all) {
                    db.enqueue(db.chapters(book).map { it.id }, REVIEWED_AUDIO)
                    db.pauseAll()
                    val queue = db.jobs()
                    db.enqueue(queue.ids, queue.mode)
                    drain(REVIEWED_AUDIO, cfg.copy(llm = "", moss = "test"))
                }
                assertEquals(21, marks.get())
                assertTrue(reads.get() > 0)
                val backup = ByteArrayOutputStream()
                LocalArchive.write(app, db, ArchiveSpec(settings = false), backup)
                db.reset(db.chapters(ids.first()).first().id)
                LocalArchive.restore(app, db, backup.toByteArray().inputStream())
                assertTrue(db.books().all { it.ready == 3 })
                assertEquals(series, db.seriesFor(ids.first())!!.books)
                val volumes = db.editionVolumes(ids.first(), true)
                val rendered = ByteArrayOutputStream()
                ArchiveAudio.export(app, db, volumes.first().chapters, 0, rendered, false)
                val count =
                    ZipInputStream(rendered.toByteArray().inputStream()).use { zip ->
                        var n = 0
                        while (zip.nextEntry != null) {
                            assertEquals("RIFF", zip.readBytes().decodeToString(0, 4))
                            n++
                        }
                        n
                    }
                assertEquals(3, count)
                println(
                    "7 books, 21 chapters, $marks analyses, $memories with prior events, $reads speech requests"
                )
            }
        }
    }
}
