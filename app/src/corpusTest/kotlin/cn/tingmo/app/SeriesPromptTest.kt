package cn.tingmo.app

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

// No credentials or network access. Only the request body is suitable for a model run.
class SeriesPromptTest {
    private val cast =
        listOf(
            Actor("许舟", "female", "adult", "沉静", listOf("阿舟"), profile = "性格与身份：领航员，谨慎；关系：许岚的妹妹"),
            Actor("许岚", "female", "adult", "干练", listOf("岚姐"), profile = "性格与身份：报务员；关系：许舟的姐姐"),
            Actor(
                "唐砚",
                "male",
                "adult",
                "温和",
                listOf("小唐"),
                profile = "性格与身份：修表师；关系：唐辰的哥哥；语言习惯：常说老规矩",
            ),
            Actor("唐辰", "male", "adult", "活泼", listOf("阿辰"), profile = "关系：唐砚的弟弟"),
        )
    private val cases =
        listOf(
            listOf(
                NARRATOR to "小唐把海图推给了阿舟。",
                "唐砚" to "“阿舟，你看这里。”",
                NARRATOR to "她没有接。",
                "许舟" to "“先说，你怎么进来的？”",
                "许舟" to "“还有，岚姐知道吗？”",
                NARRATOR to "她又追问。小唐摇了摇头。",
                "唐砚" to "“她不知道。”",
            ),
            listOf(
                NARRATOR to "许家的姐妹俩关上了报务室的门。姐姐开了口：",
                "许岚" to "“妹妹，今天的值班表呢？”",
                "许舟" to "“在桌上。”",
                NARRATOR to "妹妹指向桌角，又说：",
                "许舟" to "“你还没有签字。”",
                "许岚" to "“那就拿来吧。”",
                NARRATOR to "姐姐接过了笔。",
            ),
            listOf(
                NARRATOR to "雾里只看得到两道影子。领航员朝修表师挥手。",
                "许舟" to "“劳驾，校一下这块表。”",
                "唐砚" to "“老规矩，明天取。”",
                NARRATOR to "修表师刚把表放下，报务员就推开了门。",
                "许岚" to "“你们先别走，来电了！”",
                "唐砚" to "“老规矩，先登记。”",
                NARRATOR to "修表师说。",
            ),
            listOf(
                NARRATOR to "唐辰读到木箱上的标签",
                NARRATOR to "“易碎品”",
                NARRATOR to "，心想：",
                NARRATOR to "“这次可不能再摔了。”",
                NARRATOR to "他走到哥哥跟前，低声问：",
                "唐辰" to "“哥，你还生气吗？”",
                NARRATOR to "哥哥笑了。",
                "唐砚" to "“阿辰，小心台阶。”",
            ),
            // Held out from development of the profile prompt.
            listOf(
                NARRATOR to "这天许舟休假，代班的领航员魏然拿起喇叭。",
                "魏然" to "“岚姐，听得到吗？”",
                NARRATOR to "报务员对着话筒答道：",
                "许岚" to "“魏然，听得很清楚。”",
                NARRATOR to "代班领航员说：",
                "魏然" to "“那就好，准备起航。”",
            ),
            listOf(
                NARRATOR to "阿舟故意学着小唐的腔调说：",
                "许舟" to "“老规矩，先登记。”",
                NARRATOR to "修表师笑起来，转身叫住了弟弟。",
                "唐砚" to "“阿辰，她学得像不像？”",
                "唐辰" to "“简直一模一样！”",
                NARRATOR to "弟弟回答。",
            ),
            listOf(
                NARRATOR to "岚姐看着空荡荡的走廊，轻声问：",
                "许岚" to "“小唐，阿舟和你弟弟呢？”",
                NARRATOR to "修表师抬头。",
                "唐砚" to "“在楼上。”",
                NARRATOR to "楼梯上传来了领航员的声音：",
                "许舟" to "“姐，我在这里！”",
                NARRATOR to "她身边的唐辰也应了一声：",
                "唐辰" to "“哥，等我一下。”",
            ),
        )
    private val options = Options()
    private val dir = File("build/reports/series")

    private fun units(rows: List<Pair<String, String>>) = rows.mapIndexed { i, (_, text) ->
        Segment(i + 1, text, text.startsWith("“"))
    }

    @Test
    fun exportCases() {
        dir.mkdirs()
        cases.forEachIndexed { i, rows ->
            val req =
                Script.request(units(rows), cast, emptyList(), options, Continuity("雾港 · 第二卷"))
            File(dir, "request-$i.json").writeText(req.toString())
        }
    }

    @Test
    fun replayIfPresent() {
        cases.forEachIndexed { i, rows ->
            val f = File(dir, "response-$i.json")
            if (!f.exists()) return@forEachIndexed
            val text =
                JSONObject(f.readText())
                    .getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .getString("content")
            val page = Script.decode(text, units(rows), cast, options)
            assertEquals(rows.map { it.first }, page.lines.map { it.role })
            assertEquals(rows.map { it.second }, page.lines.map { it.text })
        }
    }
}
