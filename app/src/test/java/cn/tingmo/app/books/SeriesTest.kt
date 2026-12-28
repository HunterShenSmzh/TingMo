package cn.tingmo.app

import android.app.Application
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SeriesTest {
    private lateinit var db: Library

    @Before
    fun start() {
        db = Library(RuntimeEnvironment.getApplication())
    }

    @After
    fun end() {
        db.close()
    }

    private fun book(name: String) = db.add(Importer.text(name, "$name，海风吹来。"))

    @Test fun longShelfTitlesDistinguishVolumesWithoutRenamingTheBook() {
        val name = "山海与群星之间的漫长旅程"
        assertEquals(VolumeCaption("归途", 12), shelfCaption("$name 012 归途"))
        assertEquals(VolumeCaption(name, 3), shelfCaption("$name 第三卷"))
        assertEquals(VolumeCaption("雨季", 3), shelfCaption("$name 第三卷：雨季"))
        assertEquals(VolumeCaption("归途", 12), shelfCaption("$name Vol.１２_归途"))
        assertEquals(VolumeCaption("山海 01"), shelfCaption("山海 01"))
        assertEquals(VolumeCaption(name + "独立篇"), shelfCaption(name + "独立篇"))
    }

    private fun cache(book: Long, actor: Actor): Chapter {
        val c = db.chapters(book).single()
        db.append(c, Page(listOf(actor), listOf(Cue(1, "海风吹来。", actor.name))), 1)
        val key = "voice-$book".digest()
        db.file(key).parentFile!!.mkdirs()
        db.file(key).writeBytes(ByteArray(150))
        db.clip(c.id, 1, key, 1000, 150, MossSpeech.charge(5))
        return db.chapter(c.id)!!
    }

    @Test
    fun mergeUsesVolumeNumbersAndStableExistingSeries() {
        val a = book("雾港 1")
        val b = book("雾港 2")
        val x = book("海上来信")
        val books = db.books().associateBy { it.id }
        val sorted = mergeVolumes(listOf(books.getValue(b), books.getValue(a)), emptyList())
        assertEquals(Series(0, "雾港", listOf(a, b)), sorted)
        val ordered = Series(7, "雾港", listOf(b, a))
        assertEquals(
            ordered.copy(books = listOf(b, a, x)),
            mergeVolumes(listOf(books.getValue(b), books.getValue(x)), listOf(ordered)),
        )
        assertTrue(
            runCatching { mergeVolumes(db.books(), listOf(ordered, Series(8, "外传", listOf(x)))) }
                .isFailure
        )
    }

    @Test
    fun shareFromPickerFollowsAliasesAndKeepsIndependentVoicesAndRecordings() {
        val a = book("甲")
        val b = book("乙")
        val c = book("丙")
        val first = cache(a, Actor("许舟", aliases = listOf("船长"), voice = "auto"))
        val clip = db.lines(first.id).single().clip
        db.rememberVoices(
            "key",
            listOf(Voice("auto", "默认", personal = true), Voice("mine", "许舟", personal = true)),
        )
        assertEquals(db.file(clip), db.privateVoiceClip("key", "auto")?.file)
        assertNull(db.privateVoiceClip("other", "auto"))
        val chosen = Actor("船长", voice = "mine", locked = true)
        db.changeActor(b, chosen)
        db.changeActor(c, Actor("许舟", voice = "unrelated", locked = true))
        val sid = db.saveSeries(Series(0, "雾港", listOf(a, b, c)))
        fun voice(book: Long) = db.cast(book).single { it.name != NARRATOR }.voice
        assertEquals("mine", voice(a))
        assertNull(db.privateVoiceClip("key", "mine"))
        assertEquals(db.file(clip), db.privateVoiceClip("key", "auto")?.file)
        assertEquals("unrelated", voice(c))
        db.chooseMossVoice(b, chosen.copy(voice = "better"), sid, true)
        assertEquals("better", voice(a))
        assertEquals("unrelated", voice(c))
        db.chooseMossVoice(b, chosen.copy(voice = "solo"), sid, false)
        assertEquals("better", voice(a))
        assertEquals("solo", voice(b))
        assertEquals(clip, db.lines(first.id).single().clip)
        assertEquals(setOf("船长"), db.localVoices(b))
        db.chooseMossVoice(b, chosen, sid, true)
        assertTrue(db.localVoices(b).isEmpty())
        assertEquals("mine", voice(a))
    }

    @Test
    fun directProfileBindingScopesKeepPendingVoicesAndOtherModels() {
        val a = book("一")
        val b = book("二")
        val c = book("三")
        val actor =
            Actor("同伴", voice = "original")
                .withHubBinding("tts-a", "one")
                .withHubBinding("tts-b", "two")
        db.actors(b, listOf(actor))
        db.actors(c, listOf(actor.copy(voice = "", designPending = true)))
        val sid = db.saveSeries(Series(0, "系列", listOf(a, b, c)))
        fun current() = db.cast(b).single { it.name == actor.name }
        db.bindSeriesVoice(sid, actor.name, "", "selected", false)
        assertTrue(current().locked)
        assertEquals("selected", current().voice)
        assertEquals(actor.hubVoices, current().hubVoices)
        db.bindSeriesVoice(sid, actor.name, "tts-a", "three", true)
        assertEquals("selected", current().voice)
        assertEquals("three", current().hubBinding("tts-a"))
        assertEquals("two", current().hubBinding("tts-b"))
        assertTrue(db.cast(a).none { it.name == actor.name })
        val pending = db.cast(c).single { it.name == actor.name }
        assertTrue(pending.designPending)
        assertEquals("", pending.voice)
        assertEquals("one", pending.hubBinding("tts-a"))
        assertTrue(runCatching { db.bindSeriesVoice(sid, "已移除", "", "unused", true) }.isFailure)
        db.actors(a, listOf(Actor(actor.name)))
        val added = db.cast(a).single { it.name == actor.name }
        assertTrue(added.locked)
        assertEquals("selected", added.voice)
        assertEquals("three", added.hubBinding("tts-a"))
    }

    @Test
    fun numbersSuggestionsFilteringAndUndo() {
        assertEquals("002 云海", volumeLabel("Sea of Mist 雾海 002 云海", "雾海"))
        assertEquals("第九卷", volumeLabel("雾海第九卷", "雾海"))
        assertEquals("番外 · 信", volumeLabel("番外 · 信", "雾海"))
        assertEquals("雾海", volumeLabel("雾海", "雾海"))
        assertEquals(VolumeCaption("云海", 2), volumeCaption("Sea of Mist 雾海 002 云海", "雾海"))
        assertEquals(VolumeCaption("第 28 卷"), volumeCaption("28", "雾海"))
        assertEquals(VolumeCaption("1984"), volumeCaption("1984", "雾海"))
        assertEquals(VolumeTitle("雾港", 12), volumeTitle("雾港 第十二卷 灯"))
        assertEquals(VolumeTitle("雾港", 2), volumeTitle("雾港 Vol.02_雾"))
        assertEquals(VolumeTitle("雾港", 101), volumeTitle("《雾港》第一百零一册"))
        assertEquals(VolumeTitle("Material", 1), volumeTitle("Material_1_甜蜜蜜日子"))
        assertNull(volumeTitle("1984"))
        assertNull(volumeTitle("夏日外传"))
        val second = book("雾港 第二卷")
        val side = book("旧信")
        val first = book("雾港 第一卷")
        val suggestion = seriesSuggestions(db.books(), emptyList()).single()
        assertEquals(listOf(first, second), suggestion.books)
        val sid = db.saveSeries(suggestion)
        val order = listOf(first, side, second)
        db.saveSeries(Series(sid, "航海故事", order))
        val index = db.shelfIndex()
        assertEquals(3, index.arrange(db.books(), 0, "航海", ShelfOrder.NAME, false).size)
        val folder = shelfRows(db.books(), index.series).single()
        assertEquals(order, folder.series?.books)
        assertEquals(first, folder.book.id)
        assertTrue(runCatching { db.saveSeries(Series(0, "重复", listOf(first))) }.isFailure)
        assertEquals(order, db.seriesFor(side)?.books)
        db.dissolveSeries(sid)
        assertNull(db.seriesFor(first))
        assertEquals(3, db.books().size)
    }

    @Test
    fun movingVolumeUpdatesOnlyTheOrderAndRejectsOutdatedDrops() {
        val ids = listOf(book("第一卷"), book("插曲"), book("第二卷"), book("终章"))
        val actor = Actor("玲", voice = "fixed", locked = true)
        val ch = cache(ids.first(), actor)
        val sid = db.saveSeries(Series(0, "雾港", ids))
        val series = db.allSeries().single()
        val cast = db.cast(ids.first())
        db.writableDatabase.execSQL("UPDATE series_books SET ord=8 WHERE ord=3")
        val moved = ids.moveVolume(ids[0], ids[3])
        assertEquals(ids.drop(1) + ids.first(), moved)
        assertEquals(ids, moved.moveVolume(ids[0], ids[1]))
        assertEquals(ids, ids.moveVolume(-1L, ids[1]))
        assertTrue(
            runCatching { db.reorderVolumes(series, listOf(ids.first()) + ids.dropLast(1)) }
                .isFailure
        )
        db.reorderVolumes(series, moved)
        assertEquals(moved, db.allSeries().single().books)
        assertEquals(sid, db.seriesId(ids.first()))
        assertEquals(cast, db.cast(ids.first()))
        assertTrue(db.file(db.lines(ch.id).single().clip).exists())
        assertTrue(runCatching { db.reorderVolumes(series, ids.reversed()) }.isFailure)
        assertEquals(moved, db.allSeries().single().books)
    }

    @Test
    fun acrossVolumesRespectsGapsAndPlaylistAndSummarizesUsage() {
        val one = book("一")
        val two = book("二")
        val side = book("外传")
        val sid = db.saveSeries(Series(0, "雾港", listOf(one, side, two)))
        val a = Actor(NARRATOR, voice = "v")
        val first = cache(one, a)
        val last = cache(two, a)
        assertNull(db.nextPlayable(first))
        assertEquals(side, db.volumeEdge(two, -1)?.book)
        val mid = cache(side, a)
        assertEquals(mid, db.nextPlayable(first))
        assertEquals(last, db.nextPlayable(mid))
        assertNull(db.nextPlayable(last))
        db.playlist(one, listOf(first.id))
        assertNull(db.nextPlayable(first))
        db.readPosition(one, first.id, first.chars)
        db.readPosition(side, mid.id, 2)
        val stats = db.seriesStats(sid)
        assertEquals(3, stats.cached)
        assertEquals(first.chars + 2L, stats.read)
        assertEquals((first.chars + mid.chars + last.chars).toLong(), stats.total)
        assertEquals(3 * MossSpeech.charge(5).high, stats.cost.high, 0.0000001)
    }

    @Test
    fun aliasesLockedExceptionsAndPromotionNeverReplaceExistingClips() {
        val one = book("雾港 1")
        val two = book("雾港 2")
        val third = book("雾港 3")
        val a = Actor("许舟", aliases = listOf("阿舟"), voice = "a", locked = true)
        val old = cache(one, a)
        val local = cache(two, Actor("阿舟", voice = "b", locked = true))
        val previous = db.lines(old.id).single().clip
        val sid = db.saveSeries(Series(0, "雾港", listOf(one, two, third)))
        assertEquals(setOf("阿舟"), db.localVoices(two))
        val p =
            db.seriesPeople(sid)
                .single { it.actor.name == "许舟" }
                .copy(traits = "领航员", relations = "许岚的妹妹", habits = "简短")
        db.savePerson(sid, p, one, VoiceChoice.KEEP)
        val inherited = db.analysisCast(third).single { it.name == "许舟" }
        assertTrue(inherited.locked)
        assertEquals("a", inherited.voice)
        assertTrue(inherited.profile.contains("许岚的妹妹"))
        assertEquals(listOf(NARRATOR), db.cast(third).map { it.name })
        assertEquals("b", db.analysisCast(two).single { it.name == "阿舟" }.voice)
        db.saveSeries(Series(sid, "雾港", listOf(two, one, third)))
        assertEquals(setOf("阿舟"), db.localVoices(two))
        db.savePerson(sid, p, two, VoiceChoice.SHARE)
        assertEquals("b", db.cast(one).single { it.name == "许舟" }.voice)
        assertTrue(db.localVoices(two).isEmpty())
        assertEquals(previous, db.lines(old.id).single().clip)
        assertTrue(db.lines(old.id).all(db::hasClip))
        assertTrue(db.lines(local.id).all(db::hasClip))
        db.changeActor(one, a.copy(voice = "c"))
        assertEquals(setOf("许舟"), db.localVoices(one))
        assertEquals("b", db.analysisCast(third).single { it.name == "许舟" }.voice)
        db.savePerson(sid, p, one, VoiceChoice.FOLLOW)
        assertEquals("b", db.cast(one).single { it.name == "许舟" }.voice)
        db.dissolveSeries(sid)
        assertEquals("b", db.cast(one).single { it.name == "许舟" }.voice)
        assertTrue(db.lines(old.id).all(db::hasClip))
    }

    @Test
    fun commonNicknameDoesNotMergeTwoNamedCharacters() {
        val one = book("第一天")
        val two = book("第二天")
        db.changeActor(one, Actor("许舟", aliases = listOf("船长"), voice = "a", locked = true))
        db.changeActor(two, Actor("魏然", aliases = listOf("船长"), voice = "b", locked = true))
        val sid = db.saveSeries(Series(0, "雾港", listOf(one, two)))
        val people = db.seriesPeople(sid)
        assertEquals(setOf("许舟", "魏然", NARRATOR), people.map { it.actor.name }.toSet())
        assertNull(people.match(Actor("船长")))
        assertEquals("b", db.cast(two).single { it.name == "魏然" }.voice)
    }

    @Test
    fun dictionariesLayerByWordAndSurviveDetachingVolume() {
        val a = book("A")
        val b = book("B")
        val sid = db.saveSeries(Series(0, "书", listOf(a, b)))
        val cfg = Options(dict = "行=xing2\n路=lu4")
        db.savePronunciation(a, sid, Pronunciation("行=hang2", "行=xing4\n银行=yin2 hang2"))
        assertEquals("hang2", db.forVolume(a, cfg).pronunciations().toMap()["行"])
        assertEquals("xing4", db.forVolume(b, cfg).pronunciations().toMap()["行"])
        assertEquals("银行", db.forVolume(a, cfg).pronunciations().first().first)
        assertTrue(
            runCatching { db.savePronunciation(a, sid, Pronunciation("行=错误", "")) }.isFailure
        )
        db.saveSeries(Series(sid, "书", listOf(b)))
        assertEquals(Pronunciation("行=hang2"), db.pronunciation(a))
        assertEquals("lu4", db.forVolume(b, cfg).pronunciations().toMap()["路"])
    }
}
