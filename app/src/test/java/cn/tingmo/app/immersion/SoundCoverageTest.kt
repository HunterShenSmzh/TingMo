package cn.tingmo.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SoundCoverageTest {
    private val hash = "f".repeat(64)
    private val base = "md_knock\t$hash\tshot\t敲门\t敲了敲门\t木门\t420"
    private val voiced = "qv_b\t$hash\tshot\t木门轻叩\t\t木门\t530\t木门近处轻叩\t敲门"
    private val fx = EffectLibrary.parse(
        "$base\t近处木质轻叩\t敲门\n$voiced\n" +
            "qh_iron\t$hash\tshot\t铁门震响\t铁门撞响\t金属\t570\t金属重响\t\n"
    )
    private val lib = DirectorLibrary(ScoreLibrary.Empty, fx, false)
    private val lines = (1..4).map { Cue(it, "他敲了敲门。", duration = 2000) }
    private val settings = ImmersionSettings(effects = true)

    @Test fun ambienceFollowsTheMoodOfTheRoomAndActionsRespectTheirSource() {
        val sounds = EffectLibrary.parse(
            "qb_loud\t$hash\tloop\t冒险者酒馆\t酒馆内正在庆祝\t酒馆与客栈\t11000\t热闹喧闹\t\n" +
                "qb_quiet\t$hash\tloop\t深夜小酒馆\t店里只剩酒保\t酒馆与客栈\t11000\t空荡冷清\t\n" +
                "qb_ship\t$hash\tloop\t舰桥战备\t舰队进入战备\t星舰\t11000\t紧张警报\t\n" +
                "qb_home\t$hash\tloop\t小区深夜\t深夜的小区\t住宅\t11000\t夜半寂静\t\n" +
                "fy_ball\t$hash\tshot\t弹珠滚动\t弹珠滚落\t手作\t410\t玻璃小珠\t\n" +
                "qc_rock\t$hash\tshot\t小石落地\t石头掉在地\t投掷\t520\t硬地石子碰撞\t"
        )
        val selector = SoundSelection(sounds, emptyMap())
        val room = selector.select(listOf("酒馆格外冷清，石头掉在地上滚动。"))
        assertEquals("qb_quiet", room.beds.first())
        assertFalse("qb_ship" in room.beds)
        assertEquals(listOf("qc_rock"), room.shots)
        assertEquals("qb_loud", selector.select(listOf("酒馆今天十分热闹。")).beds.first())
        val late = selector.select(listOf("冷清的深夜，小区里没有行人。"))
        assertEquals("qb_home", late.beds.first())
        assertFalse("qb_quiet" in late.beds)
        assertTrue("fy_ball" in selector.select(listOf("一颗弹珠滚落到桌子下面。")).shots)
    }

    @Test fun oneChoiceRotatesAndKeepsItsTimingAcrossSeekAndManualEdits() {
        val palette = lib.prepare(lines)
        val message = palette.request("fixture", "", lines)
            .getJSONArray("messages").getJSONObject(1).getString("content")
        val shots = JSONObject(message).getString("shots").split("|")
        assertEquals(1, shots.count { "轻叩" in it })
        val code = shots.first { "轻叩" in it }.substringBefore(' ')
        val events = (4 downTo 1).joinToString(",") { """{"p":$it,"a":"敲了敲门","id":$code}""" }
        val json = """{"music":[],"beds":[],"shots":[$events]}"""
        val plan = palette.parse(json, lines)
        val ids = listOf("md_knock", "qv_b", "md_knock", "qv_b")
        assertEquals(ids, plan.events.map { it.id })
        assertEquals(plan.events, DirectorPlan.decode(plan.encode("x"), "x")!!.events)
        val edited = DirectorPlan(plan.events.map { it.copy(id = "qv_b") }).validated(lines, lib)
        assertTrue(edited.events.all { it.id == "qv_b" })
        val scene = SceneTimeline().apply { useEffects(fx) }
        for (i in listOf(3, 1, 0, 2, 1)) assertEquals(ids[i], scene.at(lines, i, settings).shot)
        val changed = lines.toMutableList().also { it[1] = Cue(2, "他没有敲门。", duration = 3000) }
        assertEquals("qv_b", scene.at(changed, 2, settings).shot)
        scene.carry(scene.last(), follow = true)
        assertEquals("md_knock", scene.at(lines, 0, settings).shot)
        scene.carry(scene.last(), follow = true)
        assertEquals("qv_b", scene.at(lines, 0, settings).shot)
        scene.clear()
        assertEquals("md_knock", scene.at(lines, 0, settings).shot)
    }

    @Test fun aRecentTakeChangesTheFirstHitButNeverChangesItsMaterial() {
        val palette = lib.prepare(lines, SoundMemory(recent = listOf("md_knock")))
        val json = """{"music":[],"beds":[],"shots":[{"p":1,"id":1,"a":""}]}"""
        assertEquals("qv_b", palette.parse(json, lines).events.single().id)
    }

    @Test fun statisticsDoNotCreateAudioOrPersistRolesOrAnchors() {
        val text = listOf(Cue(1, "室外传来熟悉的敲击声", "小林", duration = 5000))
        val selection = DirectorPalette(ScoreLibrary.Empty, mapOf("shots" to emptyMap()), emptyMap(),
            SoundMemory(), fx, mapOf("shots" to fx.names))
        val raw = """{"shots":[],"missing":[["shots","铁门震响"],["shots","铁门震响"],
            ["beds","凌晨冷清街市"],["beds","小林家走廊"],["shots","室外传来熟悉的敲击声"],
            ["shots","../../x"],["shots","http://a"],["voice","假声"],null,{}]}"""
        val plan = selection.parse(raw, text)
        assertTrue(plan.events.isEmpty())
        assertEquals(listOf(SoundGap("shots", "铁门震响", true), SoundGap("beds", "凌晨冷清街市")), plan.gaps)
        val encoded = plan.encode("key")
        assertFalse("小林" in encoded || "敲击声" in encoded)
        assertEquals(plan.gaps, DirectorPlan.decode(encoded, "key")!!.gaps)
        assertTrue(DirectorPlan.decode("""{"events":[],"key":"old"}""", "old")!!.gaps.isEmpty())
        assertTrue(selection.parse("""{"shots":[],"missing":"bad"}""", text).gaps.isEmpty())
    }

    @Test fun rotatingTakesDoNotCreateArtificialGaps() {
        val palette = DirectorPalette(ScoreLibrary.Empty, mapOf("shots" to mapOf("qv_b" to "木门轻叩")),
            emptyMap(), SoundMemory(), fx, mapOf("shots" to fx.names))
        val response = """{"shots":[],"missing":[["shots","敲了敲门"],["shots","敲门"],["shots","擂鼓"]]}"""
        assertEquals(listOf(SoundGap("shots", "擂鼓")), palette.parse(response, lines).gaps)
    }

    @Test fun olderPacksWorkWithIndependentUpgradesAndLongScores() {
        val old = ScoreLibrary.parse("bg_n_a\t$hash\t旧歌\t日常\t30")
        val next = ScoreLibrary.parse("bg_n_a\t$hash\t旧歌\t日常\t30\nbg_q_b\t$hash\t远行\t旅途\t137")
        val prior = EffectLibrary.parse(base)
        val upgraded = EffectLibrary.parse("$base\t轻叩\t敲门\n$voiced")
        val combined = DirectorLibrary(next, upgraded, false)
        for ((music, effects) in listOf(old to prior, next to prior, old to upgraded)) {
            assertTrue(DirectorLibrary(music, effects, false).fingerprint in combined.priorFingerprints)
        }
        val request = combined.request("fixture", "", lines)
        assertTrue("长配" in request.toString())
        assertThrows(IllegalArgumentException::class.java) { EffectLibrary.parse(voiced) }
        assertThrows(IllegalArgumentException::class.java) { EffectLibrary.parse("$base\t危险|注入\t") }
        assertThrows(IllegalArgumentException::class.java) { ScoreLibrary.parse("bg_q_bad\t$hash\t曲子\t安静\t241") }
    }
}
