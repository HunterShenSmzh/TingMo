package cn.tingmo.desktop

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScriptReviewTest {
    @get:Rule val temp = TemporaryFolder()

    private fun request(book: Long, action: String) =
        JSONObject().put("book", book).put("action", action)

    private fun Library.issues(id: Long, category: String = "all") =
        scriptReview(request(id, "issues").put("category", category)).rows("lines")

    private fun Library.accept(book: Long, row: JSONObject, value: Boolean = true) =
        scriptReview(
            request(book, "check")
                .put("chapter", row.getInt("chapter"))
                .put("id", row.getInt("id"))
                .put("signature", row.getString("signature"))
                .put("flagTime", row.getLong("flagTime"))
                .put("reviewed", value)
        )

    private fun String.asRole(id: Int, checked: Boolean = false) =
        CueEdit(id, this, null, null, checked, null)

    @Test
    fun anyLineCanBeCheckedAndUncheckedInWholeScript() {
        Library(temp.newFolder()).use { db ->
            val id = db.importText("小径", "第一章 山谷\n小路通往村子。")
            db.cues(id, db.openPassage(id, 1))
            assertTrue(db.issues(id).isEmpty())
            db.accept(id, db.issues(id, "script").single())
            db.accept(id, db.issues(id, "checked").single(), false)
            assertTrue(db.issues(id, "checked").isEmpty())
        }
    }

    @Test
    fun proofIsNotDirectionAndReappearsAfterRevision() {
        Library(temp.newFolder()).use { db ->
            val id = db.importText("渡船", "第一章 来信\n“阿江，你回来了吗？”\n“回来了！”\n“带来了什么？”")
            val lines = db.cues(id, db.openPassage(id, 1))
            assertTrue(lines.size >= 3)
            db.updateCues(id, 1, lines.map { "阿江".asRole(it.id) })
            val row = db.issues(id, "speaker").first()
            val warning = row.getString("issue")
            assertTrue(warning.contains("自己") && warning.contains("连续") && warning.contains("自问自答"))
            db.accept(id, row)
            assertFalse(db.cues(id, db.passage(id, 1)).first().checked)
            assertEquals(1, db.issues(id, "checked").size)
            db.journal.flagCue(id, 1, row.getInt("id"), "再确认")
            assertTrue(db.issues(id, "checked").isEmpty())
            assertThrows(IllegalArgumentException::class.java) { db.accept(id, row) }
            db.accept(id, db.issues(id, "flagged").single())
            assertTrue(db.journal.flags(id).isEmpty())
            db.updateCues(id, 1, listOf(CueEdit(1, null, "惊讶", null, true, "阿江，回来了吗？")))
            assertTrue(db.issues(id, "checked").isEmpty())
            val fresh = db.issues(id, "speaker").first()
            assertNotEquals(row.getString("signature"), fresh.getString("signature"))
            assertThrows(IllegalArgumentException::class.java) { db.accept(id, row) }
            db.accept(id, fresh)
            val target = File(temp.newFolder(), "books.sqlite")
            db.snapshot(target, false)
            assertEquals(1L, verifySnapshot(target).books)
        }
    }

    @Test
    fun flagsDialogueReadingMoodAndAliasesWithoutChangingTheScript() {
        Library(temp.newFolder()).use { db ->
            val id = db.importText("暮色", "第一章 海滩\n“已经回来了！！”\n“阿舟，小船靠岸了。”")
            val lines = db.cues(id, db.openPassage(id, 1))
            assertTrue(lines.size >= 2)
            db.updateCues(
                id,
                1,
                listOf(
                    CueEdit(
                        1,
                        "旁白",
                        "自然",
                        0.0,
                        true,
                        "",
                        """{"text":"已经回来了","readings":[{"word":"了","pinyin":"le5"}]}""",
                    ),
                    "阿舟".asRole(2),
                ),
            )
            db.state(
                "casting",
                """{"profiles":[{"book":$id,"role":"云舟","aliases":["阿舟"]},{"book":$id,"role":"月舟","aliases":["阿舟"]}]}""",
            )
            val page = db.scriptReview(request(id, "issues"))
            assertEquals(1, page.getJSONArray("collisions").length())
            assertTrue(page.rows("lines").first().getString("issue").contains("旁白"))
            assertTrue(db.issues(id, "mood").first().getString("issue").contains("语气"))
            assertTrue(db.issues(id, "speech").first().getString("issue").contains("读音"))
            assertTrue(db.issues(id, "speaker").any { it.getString("issue").contains("别名") })
            assertEquals("阿舟", db.cues(id, db.passage(id, 1))[1].role)
        }
    }

    @Test
    fun resetMustMatchPreviewAndNeverTouchesOtherChaptersOrOriginalBookmarks() {
        Library(temp.newFolder()).use { db ->
            val id = db.importText("清晨", "第一章 山林\n村庄安静了。\n第二章 日落\n月亮出来了。")
            val original = db.openPassage(id, 1)
            db.cues(id, original)
            db.cues(id, db.openPassage(id, 2))
            db.saveReading(id, 1, 2)
            db.bookmark(id, 1, 2, "清晨")
            for (chapter in 1..2) {
                db.setRecording(id, chapter, 1, null, "b".repeat(64), 500)
                db.journal.flagCue(id, chapter, 1, "核对")
                db.journal.saveListening(id, chapter, 1, 0, null, null, true)
            }
            val request = request(id, "planReset").put("chapters", JSONArray().put(1))
            fun reset() = db.scriptReview(request.put("action", "reset"))
            val plan = db.scriptReview(request)
            assertEquals(1, plan.getInt("recorded"))
            assertEquals(1, plan.getInt("jumps"))
            request.put("revision", plan.getString("revision"))
            assertThrows(IllegalArgumentException::class.java) { reset() }
            db.updateCues(id, 1, listOf("林山".asRole(1)))
            request.put("confirm", true)
            assertThrows(IllegalArgumentException::class.java) { reset() }
            val next = db.scriptReview(request.put("action", "planReset"))
            request.put("revision", next.getString("revision"))
            reset()
            assertEquals(
                listOf(2),
                db.scriptReview(this.request(id, "chapters")).rows("chapters").map {
                    it.getInt("chapter")
                },
            )
            assertEquals(listOf(2), db.journal.history(id).map { it.chapter })
            assertEquals(listOf(2), db.journal.flags(id).map { it.chapter })
            assertTrue(db.recordings(id, 1).isEmpty())
            assertEquals("b".repeat(64), db.recordings(id, 2).getValue(1).current)
            assertEquals(original.body, db.passage(id, 1).body)
            assertEquals(2, db.reading(id).offset)
            assertEquals(1, db.bookmarks(id).size)
        }
    }

    @Test
    fun wholeBookRenameKeepsSeriesAndRecordingAndRequiresFreshConfirmation() {
        Library(temp.newFolder()).use { db ->
            val id = db.importText("山海", "第一章 东湖\n“来吧。”\n第二章 西湖\n“好啊。”")
            db.updateBook(id, "山海", BookDetails(series = "湖"))
            for (i in 1..2) {
                db.cues(id, db.openPassage(id, i))
                db.updateCues(id, i, listOf("山青".asRole(1, true)))
            }
            db.setRecording(id, 1, 1, null, "c".repeat(64), 550)
            val casting =
                """{"version":1,"profiles":[{"series":"湖","role":"山青","aliases":[]},{"book":$id,"role":"蓝云","aliases":[]}],"bindings":[{"book":$id,"role":"山青","voice":"A"},{"book":$id,"role":"蓝云","voice":"B"}]}"""
            db.state("casting", casting)
            val params = request(id, "planRename").put("from", "山青").put("to", "蓝云")
            val plan = db.scriptReview(params)
            assertTrue(plan.getBoolean("merge"))
            assertEquals(2, plan.getInt("lines"))
            params
                .put("revision", plan.getString("revision"))
                .put("action", "rename")
                .put("confirm", true)
            db.state("casting", casting.replace("B", "Y"))
            assertThrows(IllegalArgumentException::class.java) { db.scriptReview(params) }
            db.state("casting", casting)
            db.scriptReview(params)
            assertEquals("c".repeat(64), db.recordings(id, 1).getValue(1).current)
            for (i in 1..2) {
                val line = db.cues(id, db.passage(id, i)).first()
                assertEquals("蓝云", line.role)
                assertFalse(line.checked)
            }
            val saved = JSONObject(db.state("casting"))
            assertEquals("B", saved.rows("bindings").single().getString("voice"))
            assertEquals("山青", saved.rows("profiles").first { it.has("series") }.getString("role"))
            assertTrue(saved.rows("profiles").first { it.has("book") }.aliases().contains("山青"))
        }
    }
}
