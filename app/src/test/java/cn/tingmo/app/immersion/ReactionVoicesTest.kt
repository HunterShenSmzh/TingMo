package cn.tingmo.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReactionVoicesTest {
    private val hash = "f".repeat(64)
    private val legacy = "qf_f084\t$hash\tshot\t一声叹息\t叹了口气|叹了一口气|轻轻叹气\n" +
        "md_door\t$hash\tshot\t敲门\t敲了敲门\n"
    private fun take(number: String, who: String, n: Int) =
        "qv_" + number + "_" + who + "_$n\t$hash\tshot\t特定人物$who$n\t\t人物反应\t900\t气声\tqv_" + number + "_" + who + "\n"

    private val fx = EffectLibrary.parse(legacy + take("084","fa",1) + take("084","fa",2) +
        take("084","me",2) + take("024","fa",1) + take("184","fa",1))
    private val people = listOf(
        Actor("阿青","female","adult",aliases=listOf("小青","老板")),
        Actor("老人","male","elder",aliases=listOf("老板")),
        Actor("阿青姐","female","middle"), Actor("小明","male","unknown")
    )
    private val cast = ReactionCast { people }
    private val lines = listOf(Cue(10,"阿青叹了口气。"),Cue(12,"小青轻轻叹气。"),Cue(15,"老人叹了口气。"))
    private val settings = ImmersionSettings(effects=true)
    private fun runLocal(text: String, people: ReactionCast = cast, library: EffectLibrary = fx): String =
        SceneTimeline().apply { useEffects(library); cast = people }
            .at(listOf(Cue(1,text)),0,settings).shot

    @Test fun removedGenericRecordingsKeepOnlyActionsWithSpecificTakes() {
        val library = EffectLibrary.parse(take("024", "fa", 1) + take("034", "me", 1))
        assertEquals(2, library.names.size)
        assertEquals(2, library.hashes.size)
        assertEquals(setOf("qf_f024", "qf_f034"), library.automaticNames.keys)
        assertNull(library.match("打了个喷嚏", false))
        assertEquals("qv_024_fa_1", runLocal("阿青松了口气。", library = library))
        assertEquals("qv_034_me_1", runLocal("老人吸了吸鼻子。", library = library))
        assertEquals("", runLocal("老人松了口气。", library = library))
        val lines = listOf(Cue(1, "阿青松了口气。"))
        val request = DirectorLibrary(ScoreLibrary.Empty, library, false).prepare(lines)
            .request(FLASH, "编排", lines).toString()
        assertTrue("缓缓呼气" in request)
        assertFalse("特定人物" in request)
    }

    @Test fun actorAndAliasMatchAcrossSeeksAndKeepTheirOwnVariants() {
        val timeline = SceneTimeline().apply { useEffects(fx); cast = this@ReactionVoicesTest.cast }
        assertEquals("qv_084_me_2",timeline.at(lines,2,settings).shot)
        assertEquals("qv_084_fa_1",timeline.at(lines,0,settings).shot)
        assertEquals("qv_084_fa_2",timeline.at(lines,1,settings).shot)
        assertEquals("qv_084_fa_2",timeline.at(lines.toList(),1,settings).shot)
        assertEquals("qv_184_fa_1",runLocal("阿青疲惫地叹了口气。"))
        assertEquals("qv_024_fa_1",runLocal("阿青如释重负地叹了口气。"))
        assertEquals("md_door",runLocal("老人敲了敲门。"))
    }

    @Test fun ambiguityOrUnavailableVoiceNeverFallsBackToTheGenericTrack() {
        for (text in listOf("老板叹了口气。","阿青姐叹了口气。","小明轻轻叹气。","她叹了口气。",
            "老人和阿青一起叹了口气。","阿青听见老人叹了口气。","阿青没有叹了口气。","「阿青叹了口气。」",
            "阿青忍住了，老人无声地叹了口气。","老人疲惫地叹了口气。"))
            assertEquals(text, "",runLocal(text))
        assertEquals("", runLocal(lines.first().text, library=EffectLibrary.parse(legacy)))
        assertEquals("", runLocal(lines.first().text, ReactionCast.Empty))
    }

    @Test fun directorsSeeOnlyActionsAndCanAttributePronounsToExistingDialogue() {
        val cues = listOf(Cue(1,"走吧。","阿青"),Cue(4,"她叹了口气。"),Cue(5,"走吧。","老人"))
        val lib = DirectorLibrary(ScoreLibrary.Empty,fx,false)
        val palette = lib.prepare(cues)
        val sent = JSONObject(palette.request(FLASH,"编排",cues).getJSONArray("messages")
            .getJSONObject(1).getString("content"))
        val shots = sent.getString("shots")
        assertFalse(shots.contains("特定人物"))
        val code = shots.split('|').single { "一声叹息" in it }.substringBefore(' ')
        fun resolve(who: Int, tone: String): List<String> {
            val json = """{"music":[],"beds":[],"shots":[{"p":2,"a":"叹","id":$code,"who":$who,"tone":"$tone"}]}"""
            val parsed = palette.parse(json,cues)
            val saved = parsed.encode(hash)
            assertFalse(saved.contains("阿青"))
            val copy = requireNotNull(DirectorPlan.decode(saved,hash))
            return cast.resolve(copy,cues,fx).events.map { it.id }
        }
        assertEquals(listOf("qv_184_fa_1"),resolve(1,"tired"))
        assertEquals(listOf("qv_024_fa_1"),resolve(1,"relief"))
        assertEquals(listOf("qv_084_fa_1"),resolve(1,"bogus"))
        assertTrue(resolve(3,"").isEmpty())
    }

    @Test fun oldPlansRemapWithoutInvalidatingPaidPlansAndManualIdsAreLiteral() {
        val old = DirectorLibrary(ScoreLibrary.Empty,EffectLibrary.parse(legacy),false)
        val now = DirectorLibrary(ScoreLibrary.Empty,fx,false)
        assertEquals(old.fingerprint,now.fingerprint)
        val events = lines.indices.map { SoundEvent("shots","qf_f084",it,0.0,0,0,2) }
        val cached = requireNotNull(DirectorPlan.decode(DirectorPlan(events).encode(hash),hash))
        val auto = cast.resolve(cached,lines,fx)
        assertEquals(listOf("qv_084_fa_1","qv_084_fa_2","qv_084_me_2"),auto.events.map { it.id })
        assertEquals(events,cached.validated(lines,now).events)
        assertTrue(auto.events.all(now::contains))
        assertFalse(old.contains(auto.events.first()))
        assertTrue(cast.resolve(cached,lines,EffectLibrary.parse(legacy)).events.isEmpty())
    }
}
