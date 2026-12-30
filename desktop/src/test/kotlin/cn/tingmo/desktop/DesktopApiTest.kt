package cn.tingmo.desktop

import java.io.File
import java.sql.DriverManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopApiTest {
    @get:Rule val temp = TemporaryFolder()

    private fun DesktopApi.run(method: String, vararg args: Pair<String, Any>) =
        call(method, JSONObject(mapOf(*args)))

    private fun DesktopApi.add(file: File) = run("importTxt", "path" to file.path).getLong("id")

    @Test
    fun restoresEachChapterIndependentlyAndKeepsActiveBook() {
        val root = temp.newFolder()
        val source = temp.newFile("渡口.txt")
        source.writeText("第一章 灯塔\n走到𠀀之后。\n第二章 灯塔\n船来了。")
        val id =
            DesktopApi(root).use { api ->
                assertTrue(api.run("library").isNull("activeBook"))
                val id = api.add(source)
                val first = api.run("open", "book" to id)
                assertEquals(2, first.getJSONArray("chapters").length())
                assertEquals(1, first.getInt("chapter"))
                val saved = api.run("saveReading", "book" to id, "chapter" to 1, "offset" to 3)
                assertEquals(2, saved.getInt("offset"))
                assertEquals(0, api.run("open", "book" to id, "chapter" to 2).getInt("offset"))
                api.run("saveReading", "book" to id, "chapter" to 2, "offset" to 3)
                assertEquals(2, api.run("open", "book" to id, "chapter" to 1).getInt("offset"))
                val other = api.add(temp.newFile("序.txt").apply { writeText("另一本书。") })
                api.run("open", "book" to other)
                val restored = api.run("open", "book" to id)
                assertEquals(2, restored.getInt("offset"))
                val totalUnits = "走到𠀀之后。".length + "船来了。".length
                assertEquals(
                    "走到𠀀之后。".length,
                    restored.getJSONArray("chapters").getJSONObject(0).getInt("units"),
                )
                assertEquals(
                    "走到".length.toDouble() / totalUnits,
                    restored.getJSONObject("book").getDouble("progress"),
                    0.00001,
                )
                assertThrows(IllegalArgumentException::class.java) {
                    api.run("open", "book" to id, "chapter" to 99)
                }
                assertEquals(id, api.add(source))
                id
            }
        DesktopApi(root).use { api ->
            val shelf = api.run("library")
            assertEquals(id, shelf.getLong("activeBook"))
            assertEquals(2, shelf.getJSONArray("books").length())
            assertEquals(1, api.run("open", "book" to id).getInt("chapter"))
            assertEquals(3, api.run("open", "book" to id, "chapter" to 2).getInt("offset"))
        }
    }

    @Test
    fun editsAreLocalToOneCueAndPreserveTheSource() {
        val root = temp.newFolder()
        val source = temp.newFile("旧港.txt")
        val body = "林夏说：“你听见『𠀀』了吗？”，窗外又静了下来。"
        source.writeText("第一章 雨\n$body\n第二章 雨\n$body")
        val id =
            DesktopApi(root).use { api ->
                val id = api.add(source)
                val cues = api.run("open", "book" to id).getJSONArray("cues")
                assertEquals(3, cues.length())
                val second = cues.getJSONObject(1)
                assertEquals("对白", second.getString("role"))
                assertEquals("“你听见『𠀀』了吗？”，", second.getString("text"))
                val p =
                    second
                        .put("book", id)
                        .put("chapter", 1)
                        .put("role", "林夏")
                        .put("mood", "疑问")
                        .put("pause", 0.6)
                        .put("checked", true)
                        .put("speech", "听见了吗？")
                        .put("start", 0)
                        .put("text", "不能替换正文")
                val edited = api.call("updateCue", p).getJSONObject("cue")
                assertEquals(body.indexOf('“'), edited.getInt("start"))
                assertEquals(
                    body.substring(edited.getInt("start"), edited.getInt("end")),
                    edited.getString("text"),
                )
                assertThrows(IllegalArgumentException::class.java) {
                    api.call("updateCue", p.put("pause", -1))
                }
                assertThrows(IllegalArgumentException::class.java) {
                    api.call("updateCue", p.put("pause", 0.7).put("id", 99))
                }
                id
            }
        DesktopApi(root).use { api ->
            val reopened = api.run("open", "book" to id)
            assertEquals(body, reopened.getString("body"))
            val line = reopened.getJSONArray("cues").getJSONObject(1)
            assertEquals("林夏", line.getString("role"))
            assertEquals("疑问", line.getString("mood"))
            assertEquals(0.6, line.getDouble("pause"), 0.001)
            assertEquals("听见了吗？", line.getString("speech"))
            assertTrue(line.getBoolean("checked"))
            val other =
                api.run("open", "book" to id, "chapter" to 2).getJSONArray("cues").getJSONObject(1)
            assertFalse(other.getBoolean("checked"))
            assertEquals("", other.getString("speech"))
        }
    }

    @Test
    fun recordingVersionsAreCueScopedAndSurviveReopen() {
        val root = temp.newFolder()
        val source = temp.newFile("录音.txt").apply { writeText("第一章 港\n风吹过。\n第二章 港\n风吹过。") }
        val first = "a".repeat(64)
        val second = "b".repeat(64)
        val book =
            DesktopApi(root).use { api ->
                val id = api.add(source)
                val cue =
                    api.run("open", "book" to id).getJSONArray("cues").getJSONObject(0).getInt("id")
                val p = JSONObject().put("book", id).put("chapter", 1).put("id", cue)
                assertTrue(api.call("recording", p).isNull("current"))
                p.put("expected", JSONObject.NULL).put("version", first)
                assertEquals(first, api.call("setRecording", p).getString("current"))
                p.put("expected", first).put("version", second)
                assertEquals(first, api.call("setRecording", p).getString("previous"))
                p.put("expected", second)
                assertEquals(first, api.call("setRecording", p).getString("previous"))
                assertThrows(IllegalArgumentException::class.java) {
                    api.call(
                        "setRecording",
                        p.put("expected", first).put("version", "c".repeat(64)),
                    )
                }
                assertThrows(IllegalArgumentException::class.java) {
                    api.call("setRecording", p.put("expected", second).put("version", "../other"))
                }
                api.run("open", "book" to id, "chapter" to 2)
                assertTrue(api.call("recording", p.put("chapter", 2)).isNull("current"))
                assertThrows(IllegalArgumentException::class.java) {
                    api.call("recording", p.put("id", 999))
                }
                id
            }
        DesktopApi(root).use { api ->
            val cue =
                api.run("open", "book" to book, "chapter" to 1)
                    .getJSONArray("cues")
                    .getJSONObject(0)
                    .getInt("id")
            val p = JSONObject().put("book", book).put("chapter", 1).put("id", cue)
            assertEquals(second, api.call("recording", p).getString("current"))
            assertEquals(first, api.call("recording", p).getString("previous"))
            val restored = api.call("setRecording", p.put("expected", second).put("version", first))
            assertEquals(first, restored.getString("current"))
            assertEquals(second, restored.getString("previous"))
        }
    }

    @Test
    fun proofreadsAcrossChaptersWithSourceOffsetsAndCommitsDraftOnlyWithMatchingTake() {
        val root = temp.newFolder()
        val src = temp.newFile("旅途.txt").apply { writeText("第一章 港\n树叶🌿飘落。\n船已靠岸。\n第二章 晨\n天色渐明。") }
        DesktopApi(root).use { api ->
            val book = api.add(src)
            val p = JSONObject().put("book", book).put("chapter", 1).put("id", 2)
            api.call("open", p)
            api.run("open", "book" to book, "chapter" to 2)
            fun list(q: String, filter: String) =
                api.run(
                        "scriptPage",
                        "book" to book,
                        "filter" to filter,
                        "query" to q,
                        "start" to 0,
                    )
                    .getJSONArray("lines")
            val line = list("靠岸", "missing").getJSONObject(0)
            assertEquals("船已靠岸。", line.getString("text"))
            assertEquals(1, list("渐明", "all").length())
            val old = "a".repeat(64)
            val next = "b".repeat(64)
            api.call("setRecording", p.put("version", old))
            val draft = JSONObject(line.toString()).put("role", "船夫").put("speech", "已经到岸。")
            p.put("draft", draft)
                .put("expectedScript", line)
                .put("version", next)
                .put("expected", old)
            assertThrows(IllegalArgumentException::class.java) {
                api.call("setRecording", p.put("durationMs", -1))
            }
            assertEquals(0, list("船夫", "revised").length())
            api.call(
                "setRecording",
                p.put("durationMs", 250)
                    .put("route", JSONObject().put("voice", "山雀").put("direct", false)),
            )
            assertEquals("已经到岸。", list("船夫", "previous").getJSONObject(0).getString("speech"))
            val found =
                api.run("open", "book" to book, "chapter" to 1)
                    .getJSONArray("cues")
                    .getJSONObject(1)
            assertEquals("山雀", found.getJSONObject("route").getString("voice"))
            assertThrows(IllegalArgumentException::class.java) {
                api.call("updateCue", p.put("speech", "过期。"))
            }
            assertEquals("已经到岸。", list("到岸", "recorded").getJSONObject(0).getString("speech"))
        }
    }

    @Test
    fun swappingTakesRestoresTheRightScriptAndRejectsStaleSynthesis() {
        val root = temp.newFolder()
        val src = temp.newFile("回声.txt").apply { writeText("小船回来了。") }
        DesktopApi(root).use { api ->
            val book = api.add(src)
            val p = JSONObject().put("book", book).put("chapter", 1).put("id", 1)
            api.call("open", p)
            assertEquals(0, api.call("readyChapters", p).getJSONArray("chapters").length())
            val a = "a".repeat(64)
            val b = "b".repeat(64)
            val c = "c".repeat(64)
            api.call("updateCue", p.put("role", "小云").put("speech", "小船，回来了。").put("checked", true))
            val fish = JSONObject().put("voice", "在线 · 示例").put("renderedPauseMs", 700)
            api.call("setRecording", p.put("version", a).put("route", fish))
            p.remove("route")
            assertEquals(1, api.call("readyChapters", p).getJSONArray("chapters").getInt(0))
            val first = api.call("recording", p).getJSONObject("script")
            api.call("updateCue", p.put("role", "白鹭").put("speech", "归舟。").put("checked", false))
            assertThrows(IllegalArgumentException::class.java) {
                api.call(
                    "setRecording",
                    p.put("expectedScript", first).put("version", b).put("expected", a),
                )
            }
            p.remove("expectedScript")
            val edited = api.call("setRecording", p.put("editAudio", true))
            assertEquals(700, edited.getJSONObject("route").getInt("renderedPauseMs"))
            api.call("setRecording", p.put("version", c).put("expected", b).put("editAudio", false))
            val restored =
                api.call(
                    "setRecording",
                    p.put("expected", c).put("version", b).put("restore", true),
                )
            assertTrue(first.similar(restored.getJSONObject("script")))
            assertEquals(700, restored.getJSONObject("route").getInt("renderedPauseMs"))
            val newer = api.call("setRecording", p.put("expected", b).put("version", c))
            assertFalse(newer.has("route"))
            assertEquals("归舟。", newer.getJSONObject("script").getString("speech"))
            assertFalse(newer.getJSONObject("script").getBoolean("checked"))
        }
    }

    @Test
    fun bookmarksAndNonSensitivePreferencesPersist() {
        val root = temp.newFolder()
        val source = temp.newFile("潮汐.txt").apply { writeText("甲𠀀乙。") }
        val args =
            DesktopApi(root).use { api ->
                val id = api.add(source)
                val params =
                    JSONObject()
                        .put("book", id)
                        .put("chapter", 1)
                        .put("offset", 2)
                        .put("label", "潮声")
                        .put("enabled", true)
                val bookmarks = api.call("bookmark", params).getJSONArray("bookmarks")
                assertEquals(1, bookmarks.getJSONObject(0).getInt("offset"))
                assertEquals(
                    1,
                    api.call("bookmark", params.put("label", "回声"))
                        .getJSONArray("bookmarks")
                        .length(),
                )
                val settings = JSONObject().put("theme", "dark").put("fontSize", 23)
                api.run("saveSettings", "settings" to settings)
                for (bad in
                    listOf(
                        JSONObject()
                            .put(
                                "accounts",
                                JSONArray().put(JSONObject().put("api_key", "example")),
                            ),
                        JSONObject().put("value", "Bearer sample"),
                        JSONObject().put("oversize", "字".repeat(22000)),
                    )) {
                    assertThrows(IllegalArgumentException::class.java) {
                        api.run("saveSettings", "settings" to bad)
                    }
                }
                params
            }
        DesktopApi(root).use { api ->
            val settings = api.run("library").getJSONObject("settings")
            assertEquals("dark", settings.getString("theme"))
            assertEquals(23, settings.getInt("fontSize"))
            val marks = api.call("open", args).getJSONArray("bookmarks")
            assertEquals("回声", marks.getJSONObject(0).getString("label"))
            assertEquals(
                0,
                api.call("bookmark", args.put("enabled", false)).getJSONArray("bookmarks").length(),
            )
        }
    }

    @Test
    fun upgradingV1PreservesLegacyBookAndOffset() {
        val root = temp.newFolder()
        val path = File(root, "library.sqlite")
        DriverManager.getConnection("jdbc:sqlite:$path").use { db ->
            db.createStatement().use { s ->
                s.execute(
                    "CREATE TABLE books(id INTEGER PRIMARY KEY,title TEXT,format TEXT,fingerprint TEXT)"
                )
                s.execute(
                    "CREATE TABLE chapters(book INTEGER,num INTEGER,title TEXT,body TEXT,PRIMARY KEY(book,num))"
                )
                s.execute(
                    """CREATE TABLE reading(book INTEGER PRIMARY KEY,chapter INTEGER NOT NULL,
                    offset INTEGER NOT NULL,FOREIGN KEY(book,chapter) REFERENCES chapters(book,num) ON DELETE CASCADE)"""
                )
                s.execute("CREATE TABLE workspace(id INTEGER PRIMARY KEY,book INTEGER)")
                s.execute("INSERT INTO books VALUES(7,'旧书','TXT','original')")
                s.execute("INSERT INTO chapters VALUES(7,1,'风','风起。'),(7,2,'雨','𠀀落入雨中。')")
                s.execute("INSERT INTO reading VALUES(7,2,2)")
                s.execute("INSERT INTO workspace VALUES(1,7)")
                s.execute("PRAGMA user_version=1")
            }
        }
        DesktopApi(root).use { api ->
            assertEquals(7, api.run("library").getInt("activeBook"))
            val book = api.run("open", "book" to 7)
            assertEquals(2, book.getInt("chapter"))
            assertEquals(2, book.getInt("offset"))
            assertEquals("𠀀落入雨中。", book.getString("body"))
            val totalUnits = "风起。".length + "𠀀落入雨中。".length
            assertEquals(
                ("风起。".length + "𠀀".length).toDouble() / totalUnits,
                book.getJSONObject("book").getDouble("progress"),
                0.00001,
            )
            api.run("open", "book" to 7, "chapter" to 1)
        }
        DesktopApi(root).use { api ->
            assertEquals(2, api.run("open", "book" to 7, "chapter" to 2).getInt("offset"))
        }
    }

    @Test
    fun bilingualAnchorsPreserveSourceAndSentenceBoundaries() {
        val pieces = listOf("Mr. Lin paid 2.50.", "He said:", "‘It’s done!’", "𠀀停在岸上。", "“走吧。”")
        val body = "  " + pieces.take(3).joinToString(" ") + "\n" + pieces.drop(3).joinToString("")
        val cues = splitCues(body)
        assertEquals(pieces, cues.map { it.text })
        assertEquals(listOf("旁白", "旁白", "对白", "旁白", "对白"), cues.map { it.role })
        for ((i, cue) in cues.withIndex()) {
            assertEquals(i + 1, cue.id)
            assertEquals(body.indexOf(cue.text), cue.start)
            assertEquals(cue.text, body.substring(cue.start, cue.end))
        }
    }

    @Test
    fun punctuationReactionsPauseWithoutCreatingSpeechOrShiftingText() {
        val body = "“。”她停下。“……”\n“？”\n他走了。\n“𠀀！”"
        val cues = splitCues(body)
        assertEquals(listOf("她停下。", "他走了。", "“𠀀！”"), cues.map { it.text })
        assertEquals(listOf(0.4, 0.3, 0.3), cues.map { it.pause })
        assertEquals(listOf(1, 2, 3), cues.map { it.id })
        cues.forEach { assertEquals(it.text, body.substring(it.start, it.end)) }
        assertTrue(splitCues("“！？”\n……").isEmpty())
    }

    @Test
    fun termListsAndQuotedTitlesStayWithNarratorButUtterancesCanCrossLines() {
        val cues = splitCues("代号是“海”、‘风’。“灯塔”的作者说：“第一句。\n第二句” 。他停了。")
        assertEquals(listOf("“第一句。", "第二句” 。"), cues.filter { it.role == "对白" }.map { it.text })
        assertTrue(cues.any { it.text == "“海”、" && it.role == "旁白" })
        assertEquals(listOf("对白", "旁白"), splitCues("“没有收尾\n第二段是叙述。").map { it.role })
    }

    @Test
    fun longCuesNeverSplitSurrogatePairs() {
        val body = "甲".repeat(179) + "𠀀" + "乙".repeat(760) + "。"
        val cues = splitCues(body)
        assertEquals(body, cues.joinToString("") { it.text })
        assertTrue(cues.all { it.text.length in 1..190 && !it.text.last().isHighSurrogate() })
        assertTrue(cues.all { body.substring(it.start, it.end) == it.text })
    }
}
