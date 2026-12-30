package cn.tingmo.app

import org.junit.Assert.*
import org.junit.Test

class SoundSelectionTest {
    private val hash = "b".repeat(64)

    private fun asset(id: String, name: String, tags: String, kind: String = "shot") =
        "$id\t$hash\t$kind\t$name\t$tags\n"

    @Test fun sameNameKeepsBothIdsAndOnlyPackHintsAreReturned() {
        val fx = EffectLibrary.parse(
            asset("dx_rip_space", "空间撕裂", "撕开空间|虚空撕裂") +
                asset("sx_rift_tear", "空间撕裂", "空间出现裂缝|空间裂隙张开") +
                asset("nt_river", "溪流", "溪水潺潺", "loop") +
                asset("mx_warped_box", "诡异八音盒", "气氛变得诡异", "sting")
        )
        val selection = SoundSelection(fx, mapOf("rain" to "雨夜"))
        val result = selection.select(listOf("雨夜里那位陌生人施法撕开空间。"))
        assertEquals(listOf("dx_rip_space", "sx_rift_tear"), result.shots)
        assertEquals(setOf("nt_river", "rain"), result.beds.toSet())
        assertEquals(listOf("mx_warped_box"), result.stings)
        assertEquals("撕开空间", result.hints["dx_rip_space"])
        assertEquals("空间出现裂缝", result.hints["sx_rift_tear"])
        assertFalse(result.toString().contains("陌生人"))
    }

    @Test fun anUnrealizedActionDoesNotSuppressTheSameActionLater() {
        val fx = EffectLibrary.parse(
            asset("wx_draw_sword", "长剑出鞘", "拔剑|抽出长剑") +
                asset("md_open_door", "推门", "推开房门")
        )
        val selection = SoundSelection(fx, emptyMap())
        val opening = "他本想拔剑，却只推开了房门。"
        assertEquals(listOf("md_open_door"), selection.select(listOf(opening)).shots)
        val later = selection.select(listOf(opening, "他终于拔剑。"))
        assertTrue("wx_draw_sword" in later.shots)
    }

    @Test fun realObjectsAndMovementBeatCommonVerbPairsAcrossGenres() {
        val packs = buildString {
            repeat(130) { append(asset("sx_$it", "引擎$it", "发出蓝色信号$it")) }
            append(asset("wx_teleport", "瞬移", "遁入虚空"))
            append(asset("md_footsteps", "脚步", "由远及近"))
            append(asset("wd_wood", "木廊行步", "木板响动"))
            append(asset("wd_safe", "保险柜转盘", "转动密码盘"))
            append(asset("wd_hooves", "战马嘶鸣", "战马一声长嘶"))
        }
        val result = SoundSelection(EffectLibrary.parse(packs), emptyMap()).select(
            listOf("他走进木质走廊，发出一声轻笑。", "骑士瞬间移动到眼前，转动了密码盘。")
        )
        assertEquals("wd_safe", result.shots.first())
        assertTrue(result.shots.containsAll(listOf("wx_teleport", "wd_wood", "wd_hooves", "md_footsteps")))
        assertTrue(result.shots.none { it.startsWith("sx_") })
    }

    @Test fun chapterMemoryIsSoftAndNeverIntroducesMissingFiles() {
        val fx = EffectLibrary.parse(
            asset("md_a", "雨滴", "细雨如丝") +
                asset("md_b", "雨点", "雨滴拍窗") +
                asset("nt_train", "车厢", "火车驶过", "loop")
        )
        val selection = SoundSelection(fx, mapOf("sea" to "海浪"))
        val result = selection.select(
            listOf("下雨了。"), preferred = setOf("nt_train", "missing"), recent = listOf("md_a")
        )
        assertEquals(listOf("md_b", "md_a"), result.shots)
        assertEquals("nt_train", result.beds.first())
        assertFalse(result.toString().contains("missing"))
        assertTrue(selection.select(emptyList()).stings.isEmpty())
    }

    @Test fun sharedVerbsNeedAnObjectButCrossGenreAliasesStillWin() {
        val fx = EffectLibrary.parse(
            "wd_oven\t$hash\tshot\t烤箱开门\t拉开烤箱门\t备餐与烹调\t870\n" +
                "wd_intercom\t$hash\tshot\t对讲机收尾\t松开对讲机\t侦查与安防\t540\n" +
                "wd_door\t$hash\tshot\t木门开启\t推开木门\t古风与武侠\t1100\n"
        )
        val selection = SoundSelection(fx, emptyMap())
        val text = "骑士听到开门声，松开了缰绳。"
        assertEquals(listOf("wd_door"), selection.select(listOf(text)).shots)
        val later = selection.select(listOf(text, "他拉开烤箱门。"))
        assertEquals("wd_oven", later.shots.first())
        assertFalse("wd_intercom" in later.shots)
    }

    @Test fun denseChaptersRespectTrackLimitsAndUseStableIds() {
        val tags = listOf("shot" to 260, "loop" to 70, "sting" to 86)
        val words = mutableListOf<String>()
        val library = EffectLibrary.parse(buildString {
            for ((kind, count) in tags) repeat(count) {
                val name = "转场$kind$it"
                words.add(name)
                append(asset("wd_${kind}_$it", name, "素材$kind$it", kind))
            }
        })
        val selector = SoundSelection(library, emptyMap())
        val first = selector.select(words)
        assertEquals(150, first.shots.size)
        assertEquals(30, first.beds.size)
        assertEquals(50, first.stings.size)
        val all = first.shots + first.beds + first.stings
        assertEquals(all.size, all.toSet().size)
        assertTrue(all.all { it in library.names })
        assertEquals(first, selector.select(words))
    }
}
