package cn.tingmo.app

import android.app.Application
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProductionTest {
    private fun shelf() = Library(RuntimeEnvironment.getApplication())

    @Test
    fun speechQuoteDistinguishesTrialUnknownAndSmallPaidAmounts() {
        val quote = SpeechEstimate(1, 0, 0, 1, 0.0, false, false, false)
        val mimo = Options(provider = MiMoSpeech)
        assertEquals("约 ¥0 · 限时免费估算", quote.cost(mimo))
        assertEquals("冰糖", mimo.narratorLabel("custom-opaque", emptyList()))
        val custom = Options(provider = CustomSpeech)
        assertEquals("未设单价", quote.copy(unpriced = true).cost(custom))
        assertEquals("约 ¥0.00000015", quote.copy(price = 0.00000015).cost(custom))
        assertEquals("约 <¥0.00000001", quote.copy(price = 1e-10).cost(Options()))
        val fish = Options(provider = FishSpeech, fish = FishSettings(model = FishModel.S3))
        assertEquals("约 0.000015 美元", quote.copy(unpriced = true).cost(fish))
        assertTrue(quote.copy(fishDesigns = 1).fishNotice(fish).contains("另计 0.01 美元"))
    }

    @Test
    fun listeningQuoteUsesUncachedCountAndDisclosesCloneDestinations() {
        val chapter = Chapter(10, 1, 1, "渡口", 80, 3, 3, 1, 1200, 0, "")
        val plan = PageListenPlan(chapter, 2, 3, 2, 8, false)
        val quote = SpeechEstimate(1, 1, 0, 4, 0.0, false, false, false)
        assertEquals("第 2 句至章末 · 补配 1 句", plan.rangeLabel(quote))
        assertEquals("仅试配第 2 句 · 补配 1 句", plan.copy(sampleEnd = 2).rangeLabel(quote))
        val cfg = Options(
            provider = MiMoSpeech,
            mimo = MiMoSettings(mode = MiMoMode.CLONE),
            samples = SampleSettings(primary = SampleSource.FISH, fallback = SampleSource.CUSTOM),
        )
        assertTrue(cfg.speechDestination().contains("参考音 → 小米 MiMo"))
        assertTrue(cfg.sampleNotice().contains("Fish · S3 Pro 免费 → 自定义"))
        assertTrue(cfg.sampleNotice().contains("固定样句和音色参数"))
        assertFalse(Options(provider = MiMoSpeech).speechDestination().contains("参考音"))
        assertEquals("", Options(provider = MiMoSpeech).sampleNotice())
    }

    @Test
    fun explicitWorkshopRangeDoesNotPullInOtherChaptersOrRecordings() {
        val first = Chapter(10, 1, 1, "", 80, 2, 2, 1, 1200, 0, "")
        val complete = first.copy(id = 11, no = 2, ready = 2)
        val image = first.copy(id = 12, no = 3, chars = 0, total = 0, marked = 0, ready = 0)
        val missing = first.copy(id = 14, no = 5, total = 0, marked = 0, ready = 0)
        val selected = listOf(first, complete, image, missing)
        val proof =
            ProofList(listOf(12L, 13L, 14L), 0, 0, 0, emptyList(), 0, emptyList(), listOf(13L))
        val split = workshopPlan(selected, proof, false)
        assertEquals(1, split.mode)
        assertEquals(listOf(missing), split.targets)
        assertNull(split.gap)
        val direct = workshopPlan(selected, proof, true)
        assertEquals(2, direct.mode)
        assertEquals(listOf(first, missing), direct.targets)
        val ready = workshopPlan(selected.take(3), proof, false)
        assertEquals(REVIEWED_AUDIO, ready.mode)
        assertEquals(listOf(first), ready.targets)
        val translation =
            workshopPlan(selected.take(2), proof.copy(analyze = listOf(first.id)), false)
        assertEquals(1, translation.mode)
        assertEquals(listOf(first), translation.targets)
        assertEquals(first, workshopPlan(selected, proof.copy(gaps = listOf(first.id)), true).gap)
    }

    @Test
    fun temporaryCueLeavesPausedOrderAndScopeAlone() {
        shelf().use { db ->
            val book = db.add(Importer.text("顺序", "第一章\n风起。\n第二章\n夜来。"))
            val ids = db.chapters(book).map { it.id }.reversed()
            db.enqueue(ids, 2)
            db.pauseAll()
            val paused = db.jobs()
            db.enqueue(listOf(ids.last()), 2, only = 1)
            assertEquals(ids.last(), db.pending()!!.id)
            db.finish(ids.last())
            assertEquals(paused, db.jobs())
            assertNull(db.pending())
        }
    }

    @Test
    fun addedChaptersWaitForTheirOwnConfirmationAndSurviveRestart() {
        val db = shelf()
        val book = db.add(Manuscript("甲", "", "TXT", (1..4).map { Part("第${it}章", "正文$it。") }))
        val ids = db.chapters(book).map { it.id }
        val other = db.add(Importer.text("乙", "另一条路。"))
        val otherId = db.chapters(other).single().id
        val first = listOf(ids[1], ids[0])
        db.enqueue(first, 2)
        assertTrue(runCatching { db.enqueue(listOf(otherId), 2) }.isFailure)
        assertEquals(first, db.jobs().ids)
        db.pauseAll()
        db.enqueue(listOf(ids[0], ids[2]), 2, start = false)
        db.enqueue(listOf(ids[0]), 1, start = false)
        db.enqueue(listOf(otherId), 2, start = false)
        assertNull(db.pending())
        db.close()
        shelf().use { reopened ->
            reopened.recover()
            val all = reopened.jobGroups()
            assertEquals(3, all.size)
            val audio = all.single { it.book == book && it.mode == 2 }
            assertEquals(first + ids[2], audio.ids)
            val script = all.single { it.mode == 1 }
            val second = all.single { it.book == other }
            reopened.enqueue(listOf(ids[0]), 1)
            reopened.finish(ids[0])
            assertTrue(audio in reopened.jobGroups())
            assertFalse(script in reopened.jobGroups())
            reopened.reorderJobs(audio.ids.reversed(), audio)
            assertTrue(runCatching { reopened.reorderJobs(emptyList(), audio) }.isFailure)
            reopened.enqueue(listOf(ids[3], ids[0]), 2)
            assertEquals(ids[3], reopened.pending()!!.id)
            reopened.finish(ids[3])
            assertEquals(ids[0], reopened.pending()!!.id)
            reopened.finish(ids[0])
            assertNull(reopened.pending())
            assertEquals(
                listOf(ids[2], ids[1]),
                reopened.jobGroups().single { it.book == book }.ids,
            )
            reopened.reorderJobs(emptyList(), second)
            assertEquals(book, reopened.jobGroups().single().book)
        }
    }

    @Test
    fun v15WaitListMigratesWithoutRunningOrReordering() {
        val db = shelf()
        val book = db.add(Importer.text("旧版", "第一章\n等风。\n第二章\n等雨。"))
        val ids = db.chapters(book).map { it.id }.reversed()
        db.writableDatabase.apply {
            seriesTables.asReversed().forEach { execSQL("DROP TABLE $it") }
            execSQL("DROP TABLE cue_flags")
            execSQL("DROP TABLE listen_history")
            execSQL("DROP TABLE cue_history")
            execSQL("DROP TABLE production_jobs")
            execSQL(
                "CREATE TABLE production_jobs(ch INTEGER PRIMARY KEY REFERENCES chapters(id) ON DELETE CASCADE,ord INTEGER NOT NULL,mode INTEGER NOT NULL,only_cue INTEGER NOT NULL)"
            )
            ids.forEachIndexed { i, id ->
                execSQL("INSERT INTO production_jobs VALUES(?,?,2,0)", arrayOf<Any>(id, i))
            }
            version = 15
        }
        db.close()
        shelf().use { upgraded ->
            assertEquals(Library.VERSION, upgraded.readableDatabase.version)
            assertTrue(upgraded.allSeries().isEmpty())
            assertNull(upgraded.pending())
            assertEquals(ids, upgraded.jobGroups().single().ids)
            upgraded.enqueue(ids, 2)
            assertEquals(ids.first(), upgraded.pending()!!.id)
        }
    }

    @Test
    fun savedRevisionKeepsOriginalFileUntilExplicitClear() {
        shelf().use { db ->
            val book = db.add(Importer.text("修订", "风起。"))
            val ch = db.chapters(book).single()
            db.append(ch, Page(emptyList(), listOf(Cue(1, "风起。"))), 1)
            val file = db.file("old".digest())
            file.parentFile!!.mkdirs()
            file.writeBytes(ByteArray(200))
            db.clip(ch.id, 1, "old".digest(), 1234L, 200L)
            db.edit(ch.id, db.lines(ch.id).single().copy(speech = "起风了。"))
            db.recover()
            assertTrue(file.exists())
            db.clearChapterAudio(ch.id)
            db.prune()
            assertFalse(file.exists())
        }
    }

    @Test
    fun budgetIsAtomicAndSettles() {
        val limit = Allowance(1.0)
        val count = AtomicInteger()
        val jobs =
            List(4) {
                Thread {
                    repeat(15) {
                        if (runCatching { limit.reserve(.04) }.isSuccess) count.incrementAndGet()
                    }
                }
            }
        jobs.forEach { it.start() }
        jobs.forEach { it.join() }
        assertEquals(25, count.get())
        limit.settle(.04, .01)
        assertEquals(.97, limit.total, .0001)
        val hold =
            DeepSeekBilling.reservation(
                FLASH,
                PriceBook.defaults,
                JSONObject().put("max_tokens", 6144),
            )
        assertTrue(runCatching { limit.reserve(hold) }.isFailure)
    }

    @Test
    fun waitListSurvivesPauseAndRespectsExplicitOrder() {
        shelf().use { db ->
            val book =
                db.add(Manuscript("顺序", "", "TXT", (1..5).map { Part("第${it}章", "正文第${it}句。") }))
            val all = db.chapters(book)
            val plan = Production(2, .8).expand(all.take(1), all)
            assertEquals(3, plan.size)
            assertEquals(1, Production().expand(all.take(1), all).size)
            val ids = plan.map { it.id }
            db.enqueue(ids, 2)
            db.finish(ids.first())
            db.pauseAll()
            assertNull(db.pending())
            assertEquals(ids.drop(1), db.jobs().ids)
            db.reorderJobs(ids.drop(1).reversed())
            db.enqueue(db.jobs().ids, 2)
            assertEquals(ids.last(), db.pending()?.id)
            db.finish(ids.last())
            assertEquals(ids[1], db.pending()?.id)
            db.pauseAll()
            db.reorderJobs(emptyList())
            assertTrue(db.jobs().ids.isEmpty())
            for (c in plan) {
                db.append(c, Page(emptyList(), listOf(Cue(1, db.body(c.id)))), 1)
                db.clip(c.id, 1, "0".repeat(64), 500, 30)
            }
            db.playlist(book, ids.reversed())
            assertEquals(ids[1], db.nextPlayable(plan[2])?.id)
            assertNull(db.nextPlayable(plan[0]))
            db.playlist(book, emptyList())
            assertEquals(ids[1], db.nextPlayable(plan[0])?.id)
        }
    }

    @Test
    fun soloMakesNoModelCallAndStopsBeforeOverspend() = runBlocking {
        shelf().use { db ->
            val book = db.add(Importer.text("朗读", "一片寂静。\n山谷里起了风。"))
            val ch = db.chapters(book).single()
            val requests = mutableListOf<JSONObject>()
            val fake =
                object : SpeechProvider by MossSpeech {
                    override suspend fun synthesize(
                        api: Cloud,
                        request: SpeechRequest,
                        options: Options,
                        gate: RequestGate?,
                    ): ByteArray {
                        requests += request.body
                        return ByteArray(1024)
                    }
                }
            val cfg =
                Options(
                    merge = false,
                    provider = fake,
                    singleVoice = "solo1",
                    allowance = Allowance(.00001),
                )
            val studio = Studio(db, Cloud(), { 1000L }, 0)
            assertTrue(
                runCatching { studio.produce(ch, cfg) {} }
                    .exceptionOrNull()
                    ?.message
                    ?.contains("预算") == true
            )
            assertTrue(requests.isEmpty())
            assertTrue(db.lines(ch.id).size >= 2)
            studio.produce(db.chapter(ch.id)!!, cfg.copy(allowance = Allowance(.3))) {}
            assertEquals(db.lines(ch.id).size, requests.size)
            assertTrue(requests.all { it.toString().contains("solo1") })
            assertTrue(db.cast(book).single().voice.isEmpty())
            db.reset(ch.id)
            assertNull(db.soloInfo(ch.id))
        }
    }
}
