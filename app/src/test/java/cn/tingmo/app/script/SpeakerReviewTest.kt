package cn.tingmo.app

import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SpeakerReviewTest {
    private val cast =
        listOf(
            Actor(NARRATOR),
            Actor("陈青", voice = "saved", locked = true),
            Actor("方雨", aliases = listOf("小雨")),
            Actor("外地来客"),
        )
    private val units =
        Script.segments(
            """
            “陈青，你还好吗？”
            “我没事，小雨。”
            我鼓起勇气，还是想问个明白。
            “你真的打算明天出发吗？”
            “陈青，我只是去送朋友。”
            方雨看着我。
            """
                .trimIndent()
        )
    private val wrong =
        """{"last":6,"r":[],"s":"方雨在发问","m":[[1,"方雨",9,0,0],[2,"陈青",0,0,0],[4,"小雨",7,3,0],[5,"小雨",0,0,0]]}"""
    private val page = Script.decode(wrong, units, cast, Options())

    private fun plan(p: Page = page) = SpeakerReview.plan(p, units, emptyList(), emptyList())

    private fun scene(review: SpeakerReview): JSONObject {
        val req = review.request(FLASH)
        assertEquals("json_object", req.getJSONObject("response_format").getString("type"))
        val scenes = JSONArray(req.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertEquals(1, scenes.length())
        return scenes.getJSONObject(0)
    }

    @Test
    fun onlyTheConflictingQuoteCanChange() {
        val review = plan()!!
        val input = scene(review)
        assertEquals("[4]", input.getJSONArray("ids").toString())
        assertEquals(2, input.getJSONArray("roles").length())
        assertFalse("saved" in input.toString() || "外地来客" in input.toString())
        assertEquals(2, input.getJSONArray("lines").getJSONArray(3).length())
        val fixed = review.applyTo(page, """{"m":[[4,"陈青"]]}""")
        assertEquals(page.lines.map { if (it.id == 4) it.copy(role = "陈青") else it }, fixed.lines)
        assertEquals(page.cast, fixed.cast)
        assertFalse("方雨在发问" in fixed.summary)
        assertNull(plan(fixed))
    }

    @Test
    fun swappedPairIsCheckedTogetherAndUntrustedMarksAreIgnored() {
        val swapped =
            page.copy(lines = page.lines.map { if (it.id == 5) it.copy(role = "陈青") else it })
        val review = plan(swapped)!!
        assertEquals("[4,5]", scene(review).getJSONArray("ids").toString())
        for (rows in
            listOf(
                """[[4,"陈青"]]""",
                """[[4,"陈青"],[4,"陈青"]]""",
                """[[4,"陈青"],[5,"外地来客"]]""",
                """[[4,"陈青"],[3,"方雨"]]""",
                """[["4","陈青"],[5,"方雨"]]""",
                """[[4,"陈青"],[5,"旁白"]]""",
            )) {
            assertSame(swapped, review.applyTo(swapped, """{"m":$rows}"""))
        }
        assertSame(swapped, review.applyTo(swapped, "{"))
        val fixed = review.applyTo(swapped, """{"m":[[5,"方雨"],[4,"陈青"]]}""")
        assertEquals(
            listOf("方雨", "陈青", NARRATOR, "陈青", "方雨", NARRATOR),
            fixed.lines.map { it.role },
        )
    }

    @Test
    fun neighbouringBatchesProvideEvidenceOnly() {
        val slice = page.copy(lines = page.lines.subList(3, 4))
        val review =
            SpeakerReview.plan(slice, units.subList(3, 4), page.lines.take(3), units.drop(4))!!
        val input = scene(review)
        assertEquals("[4]", input.getJSONArray("ids").toString())
        assertEquals(
            listOf(0, 0, 0, 4, 0, 0),
            input.getJSONArray("lines").items().map { it.getInt(0) },
        )
        assertSame(slice, review.applyTo(slice, """{"m":[[0,"陈青"]]}"""))
        assertSame(slice, review.applyTo(slice, """{"m":[[4,""]]}"""))
    }

    @Test
    fun unresolvedConflictsRemainVisibleInTheScript() {
        assertEquals(setOf(4), CueReview.reasons(page.lines, cast).keys)
        val swapped = page.lines.map { if (it.id == 5) it.copy(role = "陈青") else it }
        assertEquals(setOf(5), CueReview.reasons(swapped, cast).keys)
        val fixed = plan()!!.applyTo(page, """{"m":[[4,"陈青"]]}""")
        assertTrue(CueReview.reasons(fixed.lines, cast).isEmpty())
    }

    @Test
    fun noMechanicalAlternationOrNarrationChanges() {
        val lines = page.lines.map { if (it.id == 3) it.copy(text = "窗户半开着。") else it }
        assertNull(plan(page.copy(lines = lines)))
        assertNull(plan(page.copy(lines = page.lines.map { it.copy(role = NARRATOR) })))
        assertNull(plan(page.copy(cast = listOf(Actor(NARRATOR), Actor("方雨")))))
        val monologue =
            page.copy(lines = page.lines.map { if (it.id == 5) it.copy(text = "“我自己去。”") else it })
        assertSame(monologue, plan(monologue)!!.applyTo(monologue, """{"m":[[4,"方雨"]]}"""))
    }

    @Test
    fun oneExtraRequestWithUsageAndNoRemarkingOnMalformedReview() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val api = Cloud(ds = server.url("/").toString().trimEnd('/'))
            fun serve(content: String) {
                val reply =
                    """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(content)}}}],"usage":{"completion_tokens":11}}"""
                server.enqueue(MockResponse().setBody(reply))
            }
            var reviews = 0
            var tokens = 0L
            for (verdict in listOf("""{"m":[[4,"陈青"]]}""", "")) {
                serve(wrong)
                serve(verdict)
                val marked =
                    api.mark(
                        units,
                        cast,
                        emptyList(),
                        Options(llm = "test"),
                        onReview = { reviews++ },
                    ) {
                        tokens += it.output
                    }
                assertEquals(if (verdict.isEmpty()) "方雨" else "陈青", marked.lines[3].role)
            }
            assertEquals(2, reviews)
            assertEquals(4, server.requestCount)
            assertEquals(44L, tokens)
        }
    }
}
