package cn.tingmo.app

import android.app.Application
import java.io.*
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WorkshopTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private lateinit var db: Library

    @Before
    fun setup() {
        db = Library(app)
    }

    @After
    fun close() {
        db.close()
    }

    private fun volume(title: String): Long {
        val book = db.add(Importer.text(title, "“$title，回港吗？”"))
        val ch = db.chapters(book).single()
        val cast =
            listOf(
                Actor(NARRATOR, voice = "voice"),
                Actor("甲", aliases = listOf("船长")),
                Actor("乙", aliases = listOf("船长")),
            )
        db.append(ch, Page(cast, listOf(Cue(1, db.body(ch.id))), "$title 的事件"), 1)
        return book
    }

    @Test
    fun earlierFactsFollowSeriesOrderAndProfileRetrievalStaysBounded() {
        val one = volume("雾港")
        val two = volume("风浪")
        val next = volume("海灯")
        val sid = db.saveSeries(Series(0, "故事", listOf(one, two, next)))
        val ch = db.chapters(two).single()
        val cast =
            (1..290).map { Actor("旧人$it", locked = true) } +
                Actor("沈澜", profile = "领航员，小镇出身", voice = "do-not-send")
        val request =
            Script.request(
                Script.segments("领航员抬起头。"),
                cast,
                emptyList(),
                Options(),
                db.continuity(ch),
            )
        val input =
            JSONObject(request.getJSONArray("messages").getJSONObject(1).getString("content"))
        val rows = input.getJSONArray("cast")
        assertEquals("沈澜", rows.getJSONArray(0).getString(0))
        assertTrue(rows.length() <= 12 && !rows.toString().contains("do-not-send"))
        assertTrue(input.getJSONArray("earlier").getString(0).contains("雾港 的事件"))
        assertFalse(input.toString().contains("海灯 的事件"))
        db.saveSeries(Series(sid, "故事", listOf(next, two, one)))
        assertTrue(db.continuity(ch).earlier.single().contains("海灯"))
        db.reset(db.chapters(next).single().id)
        assertTrue(db.continuity(ch).earlier.isEmpty())
    }

    @Test
    fun proofAndRecordingMetadataSurviveBackupAndInvalidateAfterChange() = runBlocking {
        val book = volume("灯塔")
        val ch = db.chapters(book).single()
        val clip = "workshop".digest()
        val mp3 = javaClass.getResourceAsStream("/silence.mp3")!!.use { it.readBytes() }
        db.file(clip).parentFile!!.mkdirs()
        db.file(clip).writeBytes(mp3)
        db.commitClips(
            ch.id,
            listOf(Library.Saved(1, clip, 1248, mp3.size.toLong(), "before".digest())),
        )
        db.flagCue(ch.id, 1, true)
        val first = db.proofList(book)
        assertEquals(1, first.open)
        assertEquals(1, first.flags)
        assertTrue(first.collisions.single().contains("船长"))
        assertTrue(db.proofList(book, ProofFilter.ALL, "不存在").rows.isEmpty())
        db.acceptProof(first.rows.single(), true)
        val backup = ByteArrayOutputStream()
        LocalArchive.write(app, db, ArchiveSpec(settings = false), backup)
        db.reset(ch.id)
        LocalArchive.restore(app, db, backup.toByteArray().inputStream())
        assertEquals(0, db.proofList(book).open)
        assertEquals(1, db.proofList(book, ProofFilter.CHECKED).matches)
        assertFalse(db.retakeList(book, Options()).rows.single().legacy)
        db.edit(ch.id, db.lines(ch.id).single().copy(mood = 1))
        assertEquals(1, db.proofList(book).open)
        db.reset(ch.id)
        assertEquals(0, db.proofList(book).total)
    }

    @Test
    fun speechRateIsLimitedToSupportedAdapters() {
        val cfg =
            Options(
                provider = CustomSpeech,
                custom = CustomTts(template = RICH_TEMPLATE, voice = "test"),
            )
        val batch = Script.segments("“快跑！”")
        val json = """{"last":1,"r":[],"m":[[1,"旁白",7,0,0,108]]}"""
        val cue = Script.decode(json, batch, emptyList(), cfg).lines.single()
        assertEquals(108, LineHints.read(cue.hints.encode()).rate)
        assertEquals(
            100,
            Script.decode(json, batch, emptyList(), Options()).lines.single().hints.rate,
        )
        assertEquals(100, LineHints.read("""{"p":[],"d":[]}""").rate)
        assertEquals(1.08, cfg.provider.render(cue, "compare", cfg).body.getDouble("speed"), 0.001)
    }

    @Test
    fun mp3BookAndSeriesKeepOrderAndTimecodes() {
        val a = volume("晨雾")
        val b = volume("归灯")
        db.saveSeries(Series(0, "雾港", listOf(b, a)))
        val mp3 = javaClass.getResourceAsStream("/silence.mp3")!!.use { it.readBytes() }
        val hash = "mp3".digest()
        db.file(hash).parentFile!!.mkdirs()
        db.file(hash).writeBytes(mp3)
        for (id in listOf(a, b)) db.clip(
            db.chapters(id).single().id,
            1,
            hash,
            1248,
            mp3.size.toLong(),
        )
        val content = db.editionVolumes(a, true)
        assertEquals(listOf(b, a), content.map { it.book.id })
        val archive = ByteArrayOutputStream()
        AudioEdition.export(app, db, content, EditionFormat.MP3, archive, 0, false) {}
        val artifacts = File("build/reports/audio130").apply { mkdirs() }
        ZipInputStream(archive.toByteArray().inputStream()).use { zip ->
            val files = buildMap {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    put(entry.name, zip.readBytes())
                }
            }
            assertEquals(8, files.size)
            assertTrue(files.keys.first().contains("归灯"))
            assertTrue(
                files
                    .filterKeys { it.endsWith(".srt") }
                    .values
                    .first()
                    .decodeToString()
                    .contains("00:00:00,000 --> 00:00:01,")
            )
            File(artifacts, "sample.mp3")
                .writeBytes(files.filterKeys { it.endsWith(".mp3") }.values.first())
        }
        val ch = content.first().chapters.first()
        assertEquals(listOf(255, 1), List(256) { ch }.audioParts(EditionFormat.M4B).map { it.size })
        assertEquals(2, List(2) { ch.copy(duration = 25000000) }.audioParts(EditionFormat.M4B).size)
        val invalid = File(artifacts, "invalid.bin").apply { writeBytes(ByteArray(256)) }
        assertTrue(
            runCatching { Mp3Copies(ByteArrayOutputStream(), AudioTags("a", "b")).append(invalid) }
                .isFailure
        )
    }

    @Test
    fun m4bAndAdtsContainDecodableSilentAacAccessUnits() {
        val dir = File("build/reports/audio130").apply { mkdirs() }
        val frames = File(dir, "frames.bin")
        val index = File(dir, "sizes.bin")
        val silence = byteArrayOf(1, 24, 32, 7)
        frames.outputStream().use { raw ->
            DataOutputStream(index.outputStream()).use { sizes ->
                File(dir, "sample.aac").outputStream().use { aac ->
                    repeat(100) {
                        raw.write(silence)
                        sizes.writeInt(silence.size)
                        AacStream.adts(silence, aac)
                    }
                }
            }
        }
        File(dir, "sample.m4b").outputStream().use {
            M4b.write(
                it,
                frames,
                index,
                AudioTags("雾港", "听墨"),
                listOf(ChapterTime("出航", 0), ChapterTime("归灯", 1024)),
            )
        }
        assertEquals("25:01:01,234", srtTime(90061234))
    }
}
