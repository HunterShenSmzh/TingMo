package cn.tingmo.app

import android.app.Application
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SoundMemoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val plans by lazy { ChapterSoundPlans(temp.root) }
    private val effects = EffectLibrary.parse("md_door\t${"f".repeat(64)}\tshot\t敲门\t他敲门")
    private val library = DirectorLibrary(ScoreLibrary.Original, effects, true)
    private val script = listOf(Cue(1, "谁？", "林川"), Cue(2, "出来。", "林川"), Cue(3, "风停了。"))
    private val score = SoundEvent("music", "tense", 0, 0.0, 0, 0, 2)
    private val bed = SoundEvent("beds", "rain", 0, 0.0, 0, 12_000, 3)
    private val hit = SoundEvent("shots", "md_door", 0, 0.0, 0, 0, 2)

    private fun Library.book(name: String, count: Int = 1): List<Chapter> {
        val parts = (1..count).map { Part("第${it}章", "$name。谁？出来。风停了。$it") }
        return chapters(add(Manuscript(name, "", "TXT", parts)))
    }

    private fun Library.save(
        ch: Chapter,
        events: List<SoundEvent>,
        source: PlanSource = PlanSource.MODEL,
        cues: List<Cue> = script,
    ) {
        if (lines(ch.id).isEmpty()) append(ch, Page(emptyList(), cues), cues.size)
        plans.write(ch.id, source, plans.key(ch, lines(ch.id), library, source), DirectorPlan(events))
    }

    @Test fun retakesRecomputeEndingAndEmptyEditsOverrideTheAutomaticPlan() {
        Library(RuntimeEnvironment.getApplication()).use { db ->
            val (first, current) = db.book("旧宅", 2)
            db.save(first, listOf(score, bed, hit, hit.copy(line = 1), score.copy(id = "calm", line = 2)))
            fun read() = db.soundMemory(current, script, plans, library)
            val memory = SoundMemory("calm", "rain", mapOf("林川" to "tense"), listOf("md_door"))
            assertEquals(memory, read())
            assertTrue(db.soundMemory(current, listOf(Cue(1, "走。", "别的角色")), plans, library).themes.isEmpty())
            db.clip(first.id, 1, "重配".digest(), 15_000, 100)
            assertEquals(memory.copy(scene = ""), read())
            db.save(first, emptyList(), PlanSource.MANUAL)
            assertEquals(SoundMemory(), read())
            plans.discardManual(first.id)
            assertEquals(memory.copy(scene = ""), read())
            db.reset(first.id)
            assertEquals(SoundMemory(), read())
            db.append(first, Page(emptyList(), script.map { it.copy(text = "改过的台本") }), script.size)
            assertEquals(SoundMemory(), read())
        }
    }

    @Test fun seriesUsesOnlyEarlierVolumesInCuratedOrderAndForgetsRemovedBooks() {
        Library(RuntimeEnvironment.getApplication()).use { db ->
            val future = db.book("终卷").single()
            val current = db.book("中卷").single()
            val past = db.book("初卷").single()
            val sid = db.saveSeries(Series(0, "旅途", listOf(past.book, current.book, future.book)))
            db.save(past, listOf(score))
            db.save(future, listOf(score.copy(id = "tender")))
            fun read() = db.soundMemory(current, script, plans, library)
            assertEquals(SoundMemory("tense", themes = mapOf("林川" to "tense")), read())
            db.reorderVolumes(db.seriesFor(current.book)!!, listOf(future.book, current.book, past.book))
            assertEquals(SoundMemory("tender", themes = mapOf("林川" to "tender")), read())
            db.dissolveSeries(sid)
            assertEquals(SoundMemory(), read())
            db.saveSeries(Series(0, "旅途", listOf(past.book, current.book, future.book)))
            db.clear(past.book, remove = true)
            assertEquals(SoundMemory(), read())
        }
    }

    @Test fun noFalseThemeForBalancedConversationLocalMatchesOrUninstalledTracks() {
        Library(RuntimeEnvironment.getApplication()).use { db ->
            val (one, two, three) = db.book("白塔", 3)
            db.save(one, listOf(score, bed, hit), cues = script + listOf(Cue(4, "风？", "晴"), Cue(5, "嗯。", "晴")))
            db.save(two, listOf(score.copy(id = "tender"), hit), PlanSource.LOCAL)
            assertEquals(SoundMemory("tender", recent = listOf("md_door")),
                db.soundMemory(three, script, plans, library))
            db.save(two, listOf(score, bed), PlanSource.MANUAL)
            val none = DirectorLibrary(ScoreLibrary.Empty, EffectLibrary.Empty, false)
            assertEquals(SoundMemory(), db.soundMemory(three, script, plans, none))
        }
    }

    @Test fun anUnfinishedChapterBreaksContinuityAndDistantHistoryExpires() {
        Library(RuntimeEnvironment.getApplication()).use { db ->
            val all = db.book("远行", 27)
            db.save(all.first(), listOf(score, bed))
            db.append(all[1], Page(emptyList(), script.take(1)), script.size)
            assertEquals(SoundMemory(themes = mapOf("林川" to "tense")),
                db.soundMemory(all[2], script, plans, library))
            assertEquals(SoundMemory(), db.soundMemory(all.last(), script, plans, library))
        }
    }
}
