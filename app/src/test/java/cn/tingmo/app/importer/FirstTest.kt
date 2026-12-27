package cn.tingmo.app

import java.io.File
import java.util.zip.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FirstTest {
    @Test
    fun importBooks() {
        val txt = "开场\n第一章 新雨\n张三道：“你来啦！”\n第二章\n晴了。"
        for (enc in listOf("UTF-8", "GB18030", "UTF-16")) {
            val file = File.createTempFile("book", "txt")
            try {
                file.writeText(txt, charset(enc))
                val m = Importer.fromFile(file, "雨.txt")
                assertEquals(listOf("前言", "第一章 新雨", "第二章"), m.parts.map { it.name })
                assertEquals("晴了。", m.parts.last().body)
            } finally {
                file.delete()
            }
        }
        val s = "雨".repeat(6999) + "🌧" + "雪".repeat(12000)
        val parts = Importer.text("集", s).parts
        assertEquals(s, parts.joinToString("") { it.body })
        assertTrue(parts.none { it.body.last().isHighSurrogate() })
    }

    @Test
    fun epub() {
        val f = File.createTempFile("book", "epub")
        try {
            ZipOutputStream(f.outputStream()).use { zip ->
                fun put(name: String, s: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(s.toByteArray())
                    zip.closeEntry()
                }
                put(
                    "META-INF/container.xml",
                    """<container><rootfile full-path="O/book.opf"/></container>""",
                )
                put(
                    "O/book.opf",
                    """<package><metadata><dc:title>月光</dc:title><dc:creator>路人</dc:creator></metadata><manifest>
                    <item id="p" href="text/c.xhtml" media-type="application/xhtml+xml"/>
                    <item id="n" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/>
                    <item id="q" href="after.xhtml" media-type="application/xhtml+xml"/></manifest>
                    <spine><itemref idref="p"/><itemref idref="q"/></spine></package>""",
                )
                put(
                    "O/nav.xhtml",
                    """<nav><a href="text/c.xhtml#a">春</a><a href="text/c.xhtml#b">夏</a></nav>""",
                )
                put(
                    "O/text/c.xhtml",
                    """<p id="a">初春<script>abc</script></p><p id="b">夏日<br/>正午</p>""",
                )
                put("O/after.xhtml", """<p>黄昏</p>""")
            }
            val m = Importer.fromFile(f, "abc.epub")
            assertEquals("月光", m.title)
            assertEquals("路人", m.author)
            assertEquals(listOf("春", "夏"), m.parts.map { it.name })
            assertFalse("abc" in m.parts[0].body)
            assertTrue("黄昏" in m.parts.last().body)
        } finally {
            f.delete()
        }
    }

    private val text = "姑娘说：“别走！”我回头。"
    private val units = Script.segments(text)
    private val json =
        """{"last":3,"r":[["姑娘","female","adult","温柔",["小夏"]]],"m":[[2,"小夏",3,5,0]]}"""

    @Test
    fun compactLabels() {
        val lines = Script.decode(json, units, emptyList(), Options()).lines
        assertEquals(listOf("旁白", "姑娘", "旁白"), lines.map { it.role })
        assertEquals(text, lines.joinToString("") { it.text })
        assertEquals(
            "json_object",
            Script.request(units, emptyList(), emptyList(), Options())
                .getJSONObject("response_format")
                .getString("type"),
        )
        val body = Script.speech(lines[1], "voice", Options())
        assertEquals("别走！[pause 0.5s]", body.getString("input"))
        assertFalse(body.has("emotion"))
        assertEquals(
            "到 yin2 hang2。",
            Script.speech(Cue(1, "到银行。"), "v", Options(dict = "银行=yin2 hang2")).getString("input"),
        )
    }

    @Test
    fun speechOnlyTypography() {
        val raw = Cue(1, "这是<专有词>。")
        assertEquals("这是〈专有词〉。", Script.speech(raw, "v", Options()).getString("input"))
        assertEquals("这是<专有词>。", raw.text)
    }

    @Test
    fun badLabels() {
        val bad =
            listOf(
                "",
                "{}",
                json.replace("2,", "1,"),
                json.replace("2,", "9,"),
                json.replace("3,5", "12,5"),
                json.replace("]]}", "],[2,\"旁白\",0,0,0]]}"),
            )
        bad.forEach {
            assertThrows(MarkError::class.java) { Script.decode(it, units, emptyList(), Options()) }
        }
    }

    @Test
    fun anonymousSpeakerKeepsTheQuoteAndRequiresReview() {
        val anonymous = json.replace("[2,\"小夏\"", "[2,\"某人\"")
        val page = Script.decode(anonymous, units, emptyList(), Options())
        assertEquals(text, page.lines.joinToString("") { it.text })
        val quote = page.lines[1]
        assertTrue(quote.role.startsWith("未具名·待确认·"))
        assertEquals(quote.role, quote.hints.checkSpeaker)
        assertEquals("", page.cast.single { it.name == quote.role }.voice)
        assertEquals(listOf("旁白", quote.role, "旁白"), page.lines.map { it.role })
    }

    @Test
    fun quotedTermDoesNotBlockResumingAtLine56() {
        val prefix = "轻轻走过。\n".repeat(55)
        val body = prefix + "小雨抬起头。\n风停了。\n她想起「多边形」这个词。\n「准备好了吗？」"
        val group = Script.segments(body).drop(55)
        val term = group.single { it.id == 59 }
        assertTrue(term.term)
        assertFalse(term.quoted)
        assertEquals(body.indexOf("「多"), term.start)
        val cfg = Options(freeDialogue = true)
        val request = Script.request(group, emptyList(), emptyList(), cfg)
        val data =
            org.json.JSONObject(
                request.getJSONArray("messages").getJSONObject(1).getString("content")
            )
        assertEquals("[61]", data.getJSONArray("required").toString())
        val good = """{"last":61,"r":[["小雨"]],"m":[[61,"小雨",9,0,0]]}"""
        val page = Script.decode(good, group, emptyList(), cfg)
        assertEquals(NARRATOR, page.lines.single { it.id == 59 }.role)
        assertEquals("小雨", page.lines.last().role)
        assertTrue(Script.segments("「再会」\n这个词由她写下。").first().quoted)
        assertTrue(Script.segments("「站住！」这个名字不属于你。").first().quoted)
    }

    @Test
    fun casting() {
        val cast =
            listOf(
                Actor("甲", "female", "adult", "温柔"),
                Actor("乙", "female", "adult"),
                Actor("丙", voice = "me", locked = true),
            )
        val voices =
            listOf(
                Voice("1", "一", "female", "adult", "温柔"),
                Voice("2", "二", "female", "adult"),
                Voice("3", "三", "male", "adult"),
            )
        val result = Script.assign(cast, voices)
        assertEquals(setOf("1", "2", "me"), result.map { it.voice }.toSet())
        assertEquals("1", result.first { it.name == "甲" }.voice)
    }

    @Test
    fun longBook() {
        val body = "潮水静静拍打着港口的石阶。".repeat(90)
        val novel = (1..1000).joinToString("\n") { "第${it}章 海岸\n$body" }
        assertTrue(novel.length > 1000000)
        val parts = Importer.text("长篇", novel).parts
        assertEquals(1000, parts.size)
        assertTrue(parts.all { it.body == body })
        val s = Script.segments(parts.last().body)
        assertEquals(body, s.joinToString("") { it.text })
        assertTrue(s.all { it.text.length <= 190 })
    }

    @Test
    fun seekTime() {
        val timeline = starts(listOf(Cue(1, "a", duration = 4000), Cue(2, "b", duration = 10000)))
        assertEquals(0, timeline.locate(3999))
        assertEquals(1, timeline.locate(4000))
        assertEquals(1, timeline.locate(14000))
    }
}
