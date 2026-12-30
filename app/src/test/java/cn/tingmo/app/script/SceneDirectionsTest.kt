package cn.tingmo.app

import android.app.Application
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SceneDirectionsTest {
    private val batch =
        listOf(
            Segment(1, "两人冒着大雨在夜色中赶路。", false),
            Segment(2, "「我想起了海边。」", true),
            Segment(3, "他们走进小屋，听着雨点敲窗。", false),
            Segment(4, "雨停了。", false),
        )
    private val cfg = Options(sceneHints = true, scoreHints = true)
    private val reply =
        """{"last":4,"m":[[2,"旁白",0,0,0]],
            "scene":[[1,"rain"],[2,"sea"],[3,"window_rain"],[4,"none"]],
            "score":[[1,"tense"],[3,"tender"],[4,"none"]]}"""

    @Test
    fun lastQuoteIsNotNecessarilyTheLastLine() {
        val page = Script.decode(reply.replace("\"last\":4", "\"last\":2"), batch, emptyList(), cfg)
        assertEquals(batch.map { it.text }, page.lines.map { it.text })
        assertEquals("none", page.lines.last().scene)
        val later = batch.map { it.copy(id = it.id + 64) }
        val counted = """{"last":4,"m":[[66,"旁白",0,0,0]]}"""
        assertEquals(68, Script.decode(counted, later, emptyList(), cfg).lines.last().id)
        assertThrows(MarkError::class.java) {
            Script.decode(counted, later, emptyList(), cfg.copy(freeDialogue = true))
        }
        assertThrows(MarkError::class.java) {
            Script.decode("""{"last":2,"m":[]}""", batch, emptyList(), cfg)
        }
        assertThrows(MarkError::class.java) {
            Script.decode("""{"last":2,"m":[[2,"旁白",0,0,0],[2,"旁白",0,0,0]]}""", batch, emptyList(), cfg)
        }
    }

    @Test
    fun onlyOrdinaryMarkingReceivesTheSelectedLayers() {
        val ctx = Continuity(previousScene = "sea", previousScore = "calm")
        fun request(options: Options, context: Continuity = ctx, repair: Set<Int>? = null) =
            ChapterDirector.request(batch, emptyList(), emptyList(), options, context, repair)
                .getJSONArray("messages")
        val default = request(Options()).toString()
        assertEquals(request(Options(), Continuity()).toString(), default)
        assertFalse("previousScene" in default || "previousScore" in default)
        assertEquals(
            request(Options(), ctx.copy(survey = true)).toString(),
            request(cfg, ctx.copy(survey = true)).toString(),
        )
        assertEquals(
            request(Options(), repair = setOf(2)).toString(),
            request(cfg, repair = setOf(2)).toString(),
        )
        val environment = request(cfg.copy(scoreHints = false))
        assertTrue("window_rain" in environment.getJSONObject(0).getString("content"))
        assertEquals(
            "sea",
            JSONObject(environment.getJSONObject(1).getString("content"))
                .getString("previousScene"),
        )
        assertFalse("previousScore" in environment.toString())
        val music = request(cfg.copy(sceneHints = false))
        assertTrue("tense" in music.getJSONObject(0).getString("content"))
        assertEquals(
            "calm",
            JSONObject(music.getJSONObject(1).getString("content")).getString("previousScore"),
        )
        assertFalse("previousScene" in music.toString())
        assertFalse("untrusted" in request(cfg, ctx.copy(previousScore = "untrusted")).toString())
    }

    @Test
    fun optionalChangesDoNotModifySpeechOrInvalidateExistingProofs() {
        val off = Script.decode(reply, batch, emptyList(), Options()).lines
        val on = Script.decode(reply, batch, emptyList(), cfg).lines
        assertEquals(listOf("rain", "", "window_rain", "none"), on.map { it.scene })
        assertEquals(listOf("tense", "", "tender", "none"), on.map { it.score })
        assertTrue(off.all { it.scene.isEmpty() && it.score.isEmpty() })
        assertTrue(off.none { it.hints.keepScene || it.hints.keepScore })
        assertTrue(on.all { it.hints.keepScene && it.hints.keepScore })
        for ((old, current) in off.zip(on)) {
            assertEquals(old.toString(), current.toString())
            assertEquals(MossSpeech.input(old, Options()), MossSpeech.input(current, cfg))
            assertEquals(current.hints, LineHints.read(current.hints.encode()))
        }
        assertTrue(
            Script.decode(reply, batch, emptyList(), cfg.copy(scoreHints = false)).lines.all {
                it.score.isEmpty() && !it.hints.keepScore && it.hints.keepScene
            }
        )
        assertTrue(
            Script.decode(reply, batch, emptyList(), cfg.copy(sceneHints = false)).lines.all {
                it.scene.isEmpty() && !it.hints.keepScene && it.hints.keepScore
            }
        )
    }

    @Test
    fun emptyOrSparseListsKeepTheTrackButMissingOrInvalidListsAllowLocalDetection() {
        fun hints(layers: String) =
            Script.decode(
                    """{"last":4,"m":[[2,"旁白",0,0,0]],$layers}""",
                    batch,
                    emptyList(),
                    cfg,
                )
                .lines
                .map { LineHints.read(it.hints.encode()) }
        val silent = hints(""""scene":[],"score":[]""")
        assertTrue(
            silent.all { it.keepScene && it.keepScore && it.scene.isEmpty() && it.score.isEmpty() }
        )
        val sparse = hints(""""score":[[3,"calm"]]""")
        assertTrue(sparse.all { !it.keepScene && it.keepScore })
        assertEquals(listOf("", "", "calm", ""), sparse.map { it.score })
        val bad = hints(""""scene":[[2,"sea"],[5,"wind"]],"score":[[1,"unknown"],null]""")
        assertTrue(bad.none { it.keepScene || it.keepScore })
        val mixed = hints(""""scene":[],"score":null""")
        assertTrue(mixed.all { it.keepScene && !it.keepScore })
        assertFalse("keepScene" in LineHints().encode())
        assertFalse("keepScore" in LineHints().encode())
    }

    @Test
    fun ignoreUnknownTracksMalformedRowsAndNonNarrationWithoutRetrying() {
        val segments = batch + Segment(5, "雨夜", false, term = true) + Segment(6, "该走了。", false)
        val malformed =
            """{"last":6,"m":[[2,"林夏",0,0,0],[6,"林夏",0,0,0]],
                "scene":[{},null,[],[0,"sea"],["1","rain"],[1.5,"night"],[1,"../music"],
                [2,"sea"],[3,"calm"],[3,"forest",1],[4,"none"],[4,"rain"],[5,"sea"],[6,"sea"]],
                "score":{"1":"tense"}}"""
        val lines =
            Script.decode(malformed, segments, listOf(Actor("林夏")), cfg.copy(freeDialogue = true))
                .lines
        assertEquals(listOf("", "", "", "none", "", ""), lines.map { it.scene })
        assertTrue(lines.all { it.score.isEmpty() })
        assertTrue(lines.all { it.hints.keepScene && !it.hints.keepScore })
        assertEquals("林夏", lines.last().role)
        assertEquals(
            LineHints(),
            LineHints.read("""{"p":[],"d":[],"scene":"https://invalid","score":"rain"}"""),
        )
    }

    @Test
    fun requiredSpeechIsStillValidatedAndRepairCannotOverwriteScene() {
        val original = """{"last":4,"m":[],"scene":[[1,"rain"]],"score":[]}"""
        val missing =
            assertThrows(MissingQuotes::class.java) {
                Script.decode(original, batch, emptyList(), cfg)
            }
        val patch = """{"last":2,"m":[[2,"旁白",0,0,0]],"scene":[[1,"sea"]]}"""
        val repaired = ChapterDirector.repair(original, patch, missing, batch, emptyList(), cfg)
        assertEquals("rain", repaired.lines.first().scene)
        assertTrue(repaired.lines.all { it.hints.keepScene && it.hints.keepScore })
        assertThrows(MarkError::class.java) {
            Script.decode(reply.replace("\"last\":4", "\"last\":3"), batch, emptyList(), cfg)
        }
    }

    @Test
    fun resumePastSpeakerWindowAndCarryAcrossBatchesInTheSameTwoRequests() = runBlocking {
        val units = (1..110).map { Segment(it, "第${it}步。", false) }
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val first = """{"last":76,"m":[],"scene":[[13,"window_rain"]]}"""
            val second = """{"last":110,"m":[],"scene":false,"score":[[101,"none"]]}"""
            for (result in listOf(first, second)) {
                val body =
                    """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(result)}}}],"usage":{"completion_tokens":20}}"""
                server.enqueue(MockResponse().setBody(body))
            }
            server.enqueue(MockResponse().setResponseCode(400))
            Library(RuntimeEnvironment.getApplication()).use { db ->
                val book = db.add(Importer.text("归途", units.joinToString("\n") { it.text }))
                val chapter = db.chapters(book).single()
                db.survey(chapter, Survey(emptyList(), "途中"))
                val initial =
                    units.take(12).map {
                        val hints =
                            if (it.id == 1) LineHints(scene = "rain", score = "tense")
                            else LineHints()
                        Cue(it.id, it.text, hints = hints)
                    }
                db.append(chapter, Page(emptyList(), initial), units.size)
                ChapterMarking(
                        db,
                        Cloud(ds = server.url("/").toString().trimEnd('/')),
                        db.chapter(chapter.id)!!,
                        Options(llm = "test"),
                        listOf(TextRule(book, "第13步", "进屋", ANALYSIS)),
                        units,
                        db.lines(chapter.id).toMutableList(),
                        reportStep = { _, _ -> },
                        immersion = { ImmersionSettings("auto", "auto") },
                    )
                    .finish(false)
                val lines = db.lines(chapter.id)
                assertEquals(units.map { it.text }, lines.map { it.text })
                assertEquals("window_rain", lines[12].scene)
                assertEquals("none", lines[100].score)
                assertTrue(lines.subList(12, 76).all { it.hints.keepScene && !it.hints.keepScore })
                assertTrue(lines.drop(76).all { !it.hints.keepScene && it.hints.keepScore })
            }
            assertEquals(2, server.requestCount)
            for (expected in listOf("rain", "window_rain")) {
                val messages =
                    JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
                val input = JSONObject(messages.getJSONObject(1).getString("content"))
                assertEquals(expected, input.getString("previousScene"))
                assertEquals("tense", input.getString("previousScore"))
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun carryOnlyAdjacentCompleteChaptersAndVolumesAndPreserveRetakesAndBackups() {
        val app = RuntimeEnvironment.getApplication()
        Library(app).use { db ->
            val a =
                db.add(Manuscript("雨季", "", "TXT", listOf(Part("夜色", "大雨。赶路。"), Part("归家", "进屋。"))))
            val b = db.add(Importer.text("清晨", "天亮了。"))
            val (first, second) = db.chapters(a)
            val next = db.chapters(b).single()
            db.saveSeries(Series(0, "雨夜", listOf(a, b)))
            val origin =
                Cue(
                    1,
                    "大雨。",
                    hints =
                        LineHints(
                            scene = "rain",
                            score = "tense",
                            keepScene = true,
                            keepScore = true,
                        ),
                )
            db.append(first, Page(emptyList(), listOf(origin)), 2)
            assertEquals(SceneMix(), db.previousScene(second.id))
            val last = Cue(2, "赶路。", hints = LineHints(score = "none", keepScene = true))
            db.append(first, Page(emptyList(), listOf(last)), 2)
            assertEquals(SceneMix("rain", "none"), db.previousScene(second.id))
            assertEquals(SceneMix(), db.previousScene(next.id))
            val line = db.lines(first.id).first()
            val revision = CueRevision(line, line.copy(hints = line.hints.copy(rate = 95)))
            db.edit(first.id, CueRevision.read(line, revision.bundle()).after)
            assertEquals(origin.hints.copy(rate = 95), db.lines(first.id).first().hints)
            val indoor = Cue(1, "进屋。", hints = LineHints(scene = "window_rain"))
            db.append(second, Page(emptyList(), listOf(indoor)), 1)
            assertEquals(SceneMix("window_rain", ""), db.previousScene(next.id))
            val copy = ByteArrayOutputStream()
            LocalArchive.write(app, db, ArchiveSpec(settings = false, audio = false), copy)
            db.reorderVolumes(db.seriesFor(a)!!, listOf(b, a))
            assertEquals(SceneMix(), db.previousScene(next.id))
            LocalArchive.restore(app, db, copy.toByteArray().inputStream())
            assertEquals(SceneMix("window_rain", ""), db.previousScene(next.id))
            assertEquals(SceneMix("rain", "none"), db.previousScene(second.id))
            assertEquals(origin.hints.copy(rate = 95), db.lines(first.id).first().hints)
            assertTrue(db.lines(first.id).last().hints.keepScene)
        }
    }
}
