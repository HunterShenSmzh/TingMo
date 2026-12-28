package cn.tingmo.app

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioSafetyTest {
    private lateinit var db: Library
    private val words = listOf(Cue(1, "云开了。"), Cue(2, "月亮出来了。"))

    @Before
    fun open() {
        val app = RuntimeEnvironment.getApplication() as TingMo
        runBlocking { app.startup.await() }
        db = app.db
    }

    @After fun close() = db.close()

    private fun chapters(): List<Chapter> {
        val body = words.joinToString("\n") { it.text }
        val book = db.add(Manuscript("月色", "", "TXT", listOf(Part("甲", body), Part("乙", body))))
        for (ch in db.chapters(book)) {
            db.append(ch, Page(listOf(Actor(NARRATOR, voice = "v")), words), words.size)
        }
        return db.chapters(book)
    }

    private class TestSpeech : SpeechProvider by MossSpeech {
        var calls = 0
        override val pcm = object : StreamingSpeech by MossSpeech {
            override suspend fun receive(
                api: Cloud, request: SpeechRequest, options: Options, gate: RequestGate,
                progress: (String) -> Unit,
            ): Pcm {
                val size = 96000 * ++calls
                return Pcm(24000, ByteArray(size) { (it % 100).toByte() }, -1)
            }
        }
    }

    @Test
    fun anUndoSlotCompletesTheMergedCacheHitAndCanStillBeRestored() = runBlocking {
        val (first, second) = chapters()
        val speech = TestSpeech()
        val options = Options(provider = speech)
        val studio = Studio(db, Cloud(), interval = 0)
        studio.produce(first, options) {}
        val old = db.lines(first.id)
        db.edit(first.id, old.last().copy(speech = "夜深了。"), options = options)
        assertEquals(old.last(), db.previousRecording(first.id, 2))
        studio.produce(second, options) {}
        assertEquals(1, speech.calls)
        assertEquals(old.map { it.clip }, db.lines(second.id).map { it.clip })
        db.recover()
        db.restoreRecording(first.id, checkNotNull(db.previousRecording(first.id, 2)))
        assertTrue(db.chapters(first.book).all { it.done && db.lines(it.id).all(db::hasClip) })
    }

    @Test
    fun aPartialMergedCacheHitNeverOverwritesTheRemainingSharedClip() = runBlocking {
        val (first, second) = chapters()
        val speech = TestSpeech()
        val cfg = Options(provider = speech)
        val studio = Studio(db, Cloud(), interval = 0)
        studio.produce(first, cfg) {}
        val old = db.lines(first.id)
        val before = db.file(old.first().clip).readBytes()
        db.edit(first.id, old.last(), force = true, options = cfg)
        db.prune()
        studio.produce(second, cfg) {}
        assertEquals(2, speech.calls)
        assertArrayEquals(before, db.file(old.first().clip).readBytes())
        val next = db.lines(second.id)
        assertTrue(next.all(db::hasClip))
        assertTrue(old.indices.all { next[it].clip != old[it].clip })
        db.clip(first.id, 2, next.last().clip, 1000, next.last().size + 1)
        db.recover()
        assertEquals(1, db.chapter(first.id)!!.ready)
        assertTrue(db.chapter(second.id)!!.done)
    }

    @Test
    fun editingAReferenceOnlyModelUsesTheActualActorBinding() {
        val ch = chapters().first()
        val settings = Options(provider = HubSpeech, hub = HubSettings(modelId = "index_tts2_5"))
        db.ensureVoice(ch, settings, false)
        val voice = HubVoice("温柔", 17, false, "sample".digest())
        db.changeActor(ch.book, Actor(NARRATOR).withHubBinding(settings.voiceScope, voice.encode()))
        val hash = "clip".digest()
        db.file(hash).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(100)) }
        db.clip(ch.id, 1, hash, 1000L, 100L)
        val old = db.lines(ch.id).first()
        db.edit(ch.id, old, options = settings)
        assertTrue(db.hasClip(db.lines(ch.id).first()))
        db.edit(ch.id, old.copy(mood = 1), options = settings)
        assertEquals(1, db.lines(ch.id).first().mood)
        assertEquals(old, db.previousRecording(ch.id, 1))
    }

    @Test
    fun missingTranslationAndSoloSettingsStopBeforeCasting() = runBlocking {
        val ch = chapters().first()
        db.setListeningLanguage(ch.book, ListeningLanguage("English", "English"))
        val studio = Studio(db, Cloud(), interval = 0)
        val current = checkNotNull(db.chapter(ch.id))
        val missing = runCatching {
            studio.produce(current, Options(provider = FishSpeech, fish = FishSettings(design = true))) {}
        }.exceptionOrNull()
        assertTrue(missing?.message.orEmpty(), missing?.message?.contains("翻译") == true)
        val invalid = runCatching { studio.produce(current, Options(singleVoice = "@hub")) {} }.exceptionOrNull()
        assertTrue(invalid?.message?.contains("MOSS") == true)
        assertNull(db.soloInfo(ch.id))
        assertEquals(0, db.chapter(ch.id)!!.ready)
    }

    @Test
    fun missingSampleSourceStopsBeforeAnalysisAndLeavesSoloModeUnchanged() = runBlocking {
        val book = db.add(Importer.text("山色", "云散了。"))
        val ch = db.chapters(book).first()
        val cfg = Options(
            provider = CustomSpeech,
            custom = CustomTts(access = ApiAccess("https://voice.invalid"), template = REFERENCE_TEMPLATE),
        )
        for (settings in listOf(cfg, cfg.copy(singleVoice = "solo"))) {
            val failure = runCatching { Studio(db, Cloud()).produce(ch, settings) {} }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty(), failure?.message?.contains("样音来源") == true)
            assertTrue(db.lines(ch.id).isEmpty())
            assertNull(db.soloInfo(ch.id))
        }
    }

    @Test
    fun changingTheDestinationOrSampleProviderInvalidatesTheConfirmedRoute() {
        val base = Options(provider = HubSpeech, hub = HubSettings(modelId = "miotts", address = "127.0.0.1:6010"))
        val target = base.productionRoute()
        assertEquals(target, base.copy(streaming = true, allowance = Allowance(.5)).productionRoute())
        assertNotEquals(target, base.copy(hub = base.hub.copy(address = "127.0.0.1:6011")).productionRoute())
        assertNotEquals(target, base.copy(hub = base.hub.copy(modelId = "index_tts2")).productionRoute())
        assertNotEquals(target, base.copy(samples = SampleSettings(primary = SampleSource.FISH)).productionRoute())
        assertNotEquals(target, base.copy(provider = FishSpeech).productionRoute())
    }

    @Test
    fun plainSoloDevelopsLanguageTagsBeforeAnyHubOrScriptChange() = runBlocking {
        val cfg = Options(provider = HubSpeech, hub = HubSettings(modelId = "irodori_tts"), singleVoice = "solo")
        val book = db.add(Importer.text("山路", "山上的积雪慢慢化了。"))
        val ch = db.chapters(book).first()
        val failure = runCatching { Studio(db, Cloud()).produce(ch, cfg) {} }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty(), failure?.message?.contains("中文") == true)
        assertNull(db.soloInfo(ch.id))
        assertTrue(db.lines(ch.id).isEmpty())
        assertEquals("English", Segment(1, "Good morning.", false).soloCue().lang)
        assertEquals("Japanese", Segment(1, "朝です。", false).soloCue().lang)
        assertEquals("Korean", Segment(1, "아침입니다.", false).soloCue().lang)
        val old = Cue(1, "清晨。", speech = "Morning.", lang = "English")
        assertEquals("English", old.spokenLanguage(ListeningLanguage("Japanese", "Japanese")))
    }

    @Test
    fun untranslatedPartsMustAlsoMatchTheModelLanguage() {
        val ja = Options(provider = HubSpeech, hub = HubSettings(modelId = "irodori_tts"))
        val en = ja.copy(hub = HubSettings(modelId = "supertonic"))
        ja.checkLanguage(ListeningLanguage("", "Japanese"))
        ja.checkSpokenLanguages(listOf("Japanese"))
        en.checkSpokenLanguages(listOf("English", "Korean", "French", "Spanish"))
        for (model in listOf(ja, en)) {
            assertThrows(IllegalStateException::class.java) {
                model.checkSpokenLanguages(listOf("Chinese", "Japanese"))
            }
        }
    }
}
