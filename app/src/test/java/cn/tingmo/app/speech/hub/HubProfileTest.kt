package cn.tingmo.app

import android.app.Application
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * These tests exercise the real app preferences, database, request renderer and ledger in a
 * Robolectric sandbox. They do not open a socket or need a Hub.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HubProfileTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private val preset = "qwen3_tts_customvoice"
    private val base = HubSettings(address = "127.0.0.1:52101", instance = "reader-a", pin = false)
    private val custom
        get() = base.switchModel(preset).copy(instance = "reader-b", speaker = "Dylan")

    private val role = "小夏"

    private fun config(settings: HubSettings) =
        Options(provider = HubSpeech, hub = settings, merge = false)

    private fun voice(speaker: String = "", prompt: String = "轻快自然") =
        HubVoice(prompt, 42, false, speaker = speaker).encode()

    private fun book(db: Library, count: Int) =
        db.add(
            Manuscript(
                "灯塔",
                "",
                "TXT",
                List(count) { Part("第${it+1}章", "出发吧。风停了。") },
            )
        )

    private fun mark(db: Library, ch: Chapter) {
        db.append(
            ch,
            Page(emptyList(), listOf(Cue(1, "出发吧。", role, start = 0), Cue(2, "风停了。", start = 4))),
            2,
        )
    }

    @Test
    fun switchingProfilesAndHostsRetainsTuningButIsolatesLocalResources() {
        val a =
            base.copy(
                seed = 58,
                narration = "只在本地使用的旁白",
                guidance = 1.8,
                extra = """{"top_p":0.82}""",
                reference = "a".repeat(64),
                describe = true,
            )
        val q = a.switchModel(preset)
        assertEquals("", q.instance)
        assertEquals("", q.reference)
        assertEquals("", q.extra)
        assertFalse(q.describe)
        assertEquals("Vivian", q.speaker)
        val b = q.copy(instance = "reader-b", speaker = "Serena", extra = """{"top_k":12}""")
        val c = b.switchModel("omnivoice").copy(instance = "reader-c", reference = "c".repeat(64))
        assertEquals(2.0, c.guidance, .00001)
        assertTrue(c.pin)
        val vault = Vault(app)
        vault.save(config(c))
        val saved = vault.read().hub
        assertEquals(c, saved)
        assertEquals(a, saved.switchModel(a.modelId).copy(profiles = ""))
        assertEquals(b.copy(profiles = ""), saved.switchModel(preset).copy(profiles = ""))
        val archive =
            ArchiveSettings.collect(
                    app,
                    ArchiveSpec(settings = true, library = false, audio = false),
                )
                .toString()
        for (value in
            listOf(a.address, a.narration, a.reference, b.instance, c.reference)) assertFalse(
            value in archive
        )

        val moved = saved.atAddress("127.0.0.1:52102")
        for (id in listOf(c.modelId, a.modelId, preset)) {
            val profile = moved.switchModel(id)
            assertTrue(profile.instance.isEmpty())
            assertTrue(profile.reference.isEmpty())
            assertEquals(moved.address, profile.address)
        }
        assertEquals(a.extra, moved.switchModel(a.modelId).extra)
        assertEquals(b.speaker, moved.switchModel(preset).speaker)
        assertTrue(runCatching { a.switchModel("qwen3_asr") }.isFailure)
    }

    @Test
    fun cacheKeysFollowActiveModelVoiceAndInstanceOnly() {
        val cue = Cue(1, "等等。", role)
        fun request(h: HubSettings, v: HubVoice = h.solo()) =
            HubSpeech.render(cue, v.encode(), config(h))
        val current = custom
        val first = request(current)
        assertEquals(preset, first.hubModel)
        assertEquals("Dylan", first.body.getString("speaker"))
        assertNotEquals(first.cacheKey, request(current.copy(speaker = "Ryan")).cacheKey)
        assertNotEquals(first.cacheKey, request(current.copy(instance = "another")).cacheKey)
        assertNotEquals(first.cacheKey, request(current.atAddress("127.0.0.1:52102")).cacheKey)
        assertNotEquals(
            first.cacheKey,
            request(current.copy(extra = """{"temperature":0.6}""")).cacheKey,
        )
        val changedOther = current.switchModel(BREEZE_MODEL).copy(seed = 94).switchModel(preset)
        assertEquals(first.cacheKey, request(changedOther).cacheKey)

        // Same request JSON and instance, different model IDs.
        val local = base.switchModel("moss_tts_local").copy(extra = """{"max_tokens":512}""")
        val nano = local.switchModel("moss_tts_nano").copy(extra = local.extra)
        val a = request(local)
        val b = request(nano)
        assertEquals(a.body.toString(), b.body.toString())
        assertNotEquals(a.cacheKey, b.cacheKey)
        assertFalse(HubSpeech.canMerge(a, b))
        val ref1 = request(local, local.solo().copy(ref = "a".repeat(64)))
        val ref2 = request(local, local.solo().copy(ref = "b".repeat(64)))
        assertNotEquals(ref1.cacheKey, ref2.cacheKey)
        assertFalse(HubSpeech.canMerge(ref1, ref2))
        assertFalse(ref1.body.has("voice_ref"))
        assertTrue(
            runCatching { request(current, current.solo().copy(ref = "c".repeat(64))) }.isFailure
        )
        assertTrue(runCatching { request(base.switchModel("qwen3_tts_base")) }.isFailure)
    }

    @Test
    fun bookCastRoundTripsPerModelAndCanRemoveJustOneBinding() {
        Library(app).use { db ->
            val book = book(db, 1)
            val original = Actor(role, voice = "cloud-voice", hubVoices = voice())
            val second = original.withHubBinding(preset, voice("Dylan"))
            val ref = HubVoice("自然", 48, false, ref = "a".repeat(64)).encode()
            val all = second.withHubBinding("index_tts2", ref)
            db.actors(book, listOf(all))
            fun read() = db.cast(book).single { it.name == role }
            val actor = read()
            assertEquals("cloud-voice", actor.voice)
            assertEquals(original.hubVoices, actor.hubBinding(BREEZE_MODEL))
            assertEquals(voice("Dylan"), actor.hubBinding(preset))
            assertEquals(ref, actor.hubBinding("index_tts2"))
            assertEquals("", actor.hubBinding("qwen3_tts_base"))
            db.changeActor(book, actor.withHubBinding(preset, ""))
            assertEquals(ref, read().hubBinding("index_tts2"))
            assertEquals("", read().hubBinding(preset))
            db.changeActor(book, read().withHubBinding("index_tts2", ""))
            assertEquals(original.hubVoices, read().hubVoices)
            db.changeActor(book, read().withHubBinding(BREEZE_MODEL, ""))
            assertTrue(read().hubVoices.isBlank())
            assertEquals(original.voice, read().voice)
        }
    }

    @Test
    fun upgradingAnExistingBreezeChapterLeavesCloudAndLocalEnginesDistinct() {
        val id =
            Library(app).use { db ->
                val book = book(db, 2)
                val first = db.chapters(book).first()
                db.writableDatabase.apply {
                    execSQL("UPDATE chapters SET breeze=1 WHERE id=?", arrayOf<Any>(first.id))
                    execSQL("ALTER TABLE chapters DROP COLUMN hub_model")
                    version = 13
                }
                book
            }
        Library(app).use { db ->
            val chapters = db.chapters(id)
            assertEquals(BREEZE_MODEL, chapters.first().hubModel)
            assertTrue(chapters.first().sameEngine(config(base)))
            assertFalse(chapters.first().sameEngine(config(custom)))
            assertEquals("", chapters.last().hubModel)
            assertTrue(chapters.last().sameEngine(Options()))
        }
    }

    @Test
    fun backupRestoresBookBindingsAndAppearanceWithoutExportingTheHubEndpoint() {
        Library(app).use { db ->
            val id = book(db, 1)
            val chapter = db.chapters(id).single()
            val actor =
                Actor(role, voice = "cloud-voice", hubVoices = voice())
                    .withHubBinding(preset, voice("Dylan"))
            db.actors(id, listOf(actor))
            db.ensureVoice(chapter, config(custom), false)
            Vault(app).save(config(custom))
            ReadingSettings(app).apply {
                theme(2)
                theme(6)
            }
            val archive = java.io.ByteArrayOutputStream()
            LocalArchive.write(app, db, ArchiveSpec(audio = false), archive, emptyList())
            db.clear(id, true)
            ReadingSettings(app).choose(1)
            Vault(app).save(config(base.copy(address = "127.0.0.1:52102")))
            LocalArchive.restore(app, db, archive.toByteArray().inputStream())
            val restored = db.cast(id).single { it.name == role }
            assertEquals(voice("Dylan"), restored.hubBinding(preset))
            assertEquals(voice(), restored.hubBinding(BREEZE_MODEL))
            assertEquals("cloud-voice", restored.voice)
            assertEquals(preset, db.chapter(chapter.id)!!.hubModel)
            assertNotEquals(base.address, Vault(app).read().hub.address)
            ReadingSettings(app).apply {
                assertEquals(2, mode)
                assertEquals(6, theme)
                toggleNight()
                assertEquals(2, theme)
            }
        }
    }

    @Test
    fun automaticPresetCastingHonorsPriorBindingsWithoutBorrowingOtherModels() {
        val actor = Actor(role, gender = "female").withHubBinding(BREEZE_MODEL, voice())
        val proposed = HubVoice.forActor(actor, custom)
        assertTrue(proposed.speaker in setOf("Vivian", "Serena", "Ono_anna", "Sohee"))
        val chosen = actor.withHubBinding(preset, voice("Ryan"))
        assertEquals("Ryan", HubVoice.forActor(chosen, custom).speaker)
        assertEquals("Dylan", HubVoice.forActor(Actor(NARRATOR), custom).speaker)
        val supertonic = base.switchModel("supertonic")
        assertTrue(HubVoice.forActor(chosen, supertonic).speaker.startsWith("F"))
        val index = base.switchModel("index_tts2")
        val unbound = HubVoice.forActor(chosen, index)
        assertTrue(unbound.speaker.isEmpty())
        assertTrue(runCatching { unbound.validateFor(index.model, role) }.isFailure)
    }

    @Test
    fun presetStyleAndJapaneseCaptionsDoNotInheritChineseCastingDirectives() {
        val actor = Actor(role, gender = "female", brief = "标准普通话，声音浑厚的成年男声。")
        val japanese = base.switchModel("irodori_tts")
        val line = Cue(1, "おはよう。", role, mood = 1)
        val voice = HubVoice.forActor(actor, japanese)
        val request = HubSpeech.render(line, voice.encode(), config(japanese))
        val caption = request.body.getJSONObject("options").getString("caption")
        assertTrue(caption.contains("喜び"))
        assertFalse(caption.contains("普通话"))
        assertFalse(japanese.solo().prompt.contains("普通话"))
        assertFalse(custom.solo().prompt.contains("男声"))
        assertFalse(HubVoice.forActor(actor, custom).prompt.contains("男声"))
        val roles = listOf(VoiceDirector.context(actor, listOf(line)))
        fun directive(h: HubSettings) =
            VoiceDirector.request(roles, emptyList(), config(h))
                .getJSONArray("messages")
                .getJSONObject(0)
                .getString("content")
        assertTrue(directive(japanese).contains("日语"))
        assertFalse(directive(japanese).contains("普通话"))
        assertTrue(directive(custom).contains("预设音色"))
    }

    @Test
    fun partialOrCompleteChaptersKeepTheirEngineWhileEmptyChaptersMaySwitch() {
        Library(app).use { db ->
            val book = book(db, 2)
            val (first, second) = db.chapters(book)
            val a = config(base)
            val b = config(custom)
            db.ensureVoice(first, a, false)
            mark(db, first)
            db.clip(first.id, 1, "part".digest(), 500, 150)
            fun updated() = db.chapter(first.id)!!
            assertEquals(1, updated().ready)
            assertTrue(updated().sameEngine(a))
            assertFalse(updated().sameEngine(b))
            db.ensureVoice(updated(), a, false)
            for (snapshot in listOf(updated(), first)) {
                for (other in listOf(b, Options())) {
                    assertTrue(runCatching { db.ensureVoice(snapshot, other, false) }.isFailure)
                    assertEquals(BREEZE_MODEL, updated().hubModel)
                }
            }
            db.clip(first.id, 2, "rest".digest(), 500, 180)
            assertTrue(updated().done)
            assertTrue(runCatching { db.ensureVoice(updated(), b, false) }.isFailure)
            db.ensureVoice(second, a, false)
            db.ensureVoice(db.chapter(second.id)!!, b, false)
            assertEquals(preset, db.chapter(second.id)!!.hubModel)
            assertEquals(BREEZE_MODEL, updated().hubModel)
            db.ensureVoice(db.chapter(second.id)!!, Options(), false)
            assertEquals("", db.chapter(second.id)!!.hubModel)
        }
    }

    @Test
    fun revoicePlansAreIndependentEvenWhenOneRoleUsesSeveralModels() = runBlocking {
        Library(app).use { db ->
            val book = book(db, 5)
            val original =
                Actor(role, voice = "old", hubVoices = voice())
                    .withHubBinding(preset, voice("Dylan"))
            db.actors(book, listOf(original))
            val chapters = db.chapters(book)
            val a = config(base)
            val b = config(custom)
            val cloud = Options(moss = "test")
            val configs = listOf(a, b, cloud, b.copy(singleVoice = "solo"), b)
            chapters.forEachIndexed { i, ch ->
                db.ensureVoice(ch, configs[i], false)
                mark(db, ch)
                if (i != 4) db.clip(ch.id, 1, "clip$i".digest(), 300, 100)
            }
            fun counts(cfg: Options) =
                db.revoiceCounts(book, cfg.usesHub, db.cast(book), cfg.hub.modelId)
            val revised = original.withHubBinding(preset, voice("Ryan"))
            db.changeActor(book, revised)
            assertEquals(mapOf(role to 1), counts(b))
            assertTrue(counts(a).isEmpty())
            assertTrue(counts(cloud).isEmpty())
            val plan = db.revoicePlan(book, role, b)
            assertEquals(listOf(chapters[1].id), plan.chapters)
            assertEquals(1, plan.count)
            assertEquals(0.0, plan.estimate, 0.0)
            val other =
                revised.withHubBinding(BREEZE_MODEL, voice(prompt = "沉稳")).copy(voice = "new")
            db.changeActor(book, other)
            assertEquals(plan.signature, db.revoicePlan(book, role, b).signature)
            assertEquals(listOf(chapters[0].id), db.revoicePlan(book, role, a).chapters)
            assertEquals(listOf(chapters[2].id), db.revoicePlan(book, role, cloud).chapters)
            db.changeActor(book, other.withHubBinding(preset, original.hubBinding(preset)))
            assertTrue(counts(b).isEmpty())
            assertEquals(mapOf(role to 1), counts(a))
            assertEquals(mapOf(role to 1), counts(cloud))
            assertEquals("clip1".digest(), db.lines(chapters[1].id).first().clip)
        }
    }

    @Test
    fun ledgerSeparatesEveryLocalModelAndNeverUsesCloudPrices() {
        Library(app).use { db ->
            val book = book(db, 1)
            val date = LocalDate.of(2026, 1, 23)
            for (model in HubModels.speech) {
                val h = base.switchModel(model.id)
                val v = h.solo().let { if (model.needsRef) it.copy(ref = "a".repeat(64)) else it }
                val req = HubSpeech.render(Cue(1, model.sample), v.encode(), config(h))
                assertEquals(model.id, req.hubModel)
                val charge = HubSpeech.charge(req.characters, req.hubModel)
                assertEquals(model.label, charge.meter.model)
                assertEquals(ServiceKind.TTS, charge.meter.kind)
                assertEquals(UsageOrigin.LOCAL, charge.origin)
                assertEquals(req.characters.toLong(), charge.quantity)
                db.spend(book, charge, date)
            }
            val ledger = db.charges(book).map { it.charge }
            assertEquals(
                HubModels.speech.map { it.label }.toSet(),
                ledger.map { it.meter.model }.toSet(),
            )
            assertEquals(15, ledger.size)
            assertTrue(ledger.all { it.high == 0.0 && it.low == 0.0 && it.quantity > 0 })
            assertEquals(1, ledger.map { it.meter.provider }.distinct().size)
        }
    }
}
