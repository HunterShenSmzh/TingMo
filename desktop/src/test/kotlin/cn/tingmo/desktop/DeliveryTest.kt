package cn.tingmo.desktop

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeliveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun draftVsVersion() {
        DesktopApi(temp.newFolder()).use { api ->
            val book =
                api.call("importText", JSONObject().put("title", "山城").put("text", "重庆下雨了。"))
                    .getLong("id")
            fun key() = JSONObject().put("book", book).put("chapter", 1).put("id", 1)
            fun line() =
                api.call("open", key().put("mode", "peek")).getJSONArray("cues").getJSONObject(0)
            val first = line()
            val spec =
                JSONObject(
                    """{"language":"Chinese","lineRate":95,"text":"重庆下雨了。","pauses":[{"offset":2,"ms":300}],"readings":[{"word":"重庆","pinyin":"chong2 qing4"}]}"""
                )
            fun version(c: String, old: String? = null, restore: Boolean = false) {
                api.call(
                    "setRecording",
                    key()
                        .put("version", c.repeat(64))
                        .put("expected", old?.repeat(64) ?: JSONObject.NULL)
                        .put("durationMs", 1234)
                        .put("restore", restore)
                        .put("route", JSONObject().put("voice", "本机")),
                )
            }
            api.call("updateCue", key().put("delivery", spec).put("checked", true))
            version("a")
            val script = line()
            assertTrue(spec.similar(script.getJSONObject("delivery")))
            val change =
                key()
                    .put("speech", "雨落山城。")
                    .put("delivery", JSONObject().put("language", "Chinese"))
                    .put("expectedScript", script)
                    .put("expectedCurrent", "a".repeat(64))
                    .put("markPending", true)
            api.call("updateCue", change)
            assertTrue(line().isNull("current"))
            assertEquals("a".repeat(64), line().getString("pendingVersion"))
            assertEquals(0, api.call("readyChapters", key()).getJSONArray("chapters").length())
            assertTrue(api.call("recording", key()).getBoolean("pending"))
            version("b", "a")
            assertEquals(1, api.call("readyChapters", key()).getJSONArray("chapters").length())
            assertThrows(IllegalArgumentException::class.java) {
                api.call("updateCue", change.put("clearTake", true))
            }
            version("a", "b", true)
            val restored = line()
            assertEquals(first.getString("text"), restored.getString("text"))
            assertTrue(spec.similar(restored.getJSONObject("delivery")))
            assertEquals("", restored.getString("speech"))
            api.call(
                "updateCue",
                key()
                    .put("checked", true)
                    .put("expectedScript", restored)
                    .put("expectedCurrent", "a".repeat(64))
                    .put("clearTake", true),
            )
            assertTrue(line().isNull("current"))
            assertTrue(line().isNull("previous"))
            assertTrue(spec.similar(line().getJSONObject("delivery")))
        }
    }

    @Test
    fun rejectBrokenOffsets() {
        for (gap in listOf("""{"ms":400,"offset":1}""", """{"ms":150,"offset":2}""")) {
            val p = JSONObject("""{"delivery":{"text":"🌊归来","pauses":[$gap]}}""")
            assertThrows(IllegalArgumentException::class.java) { p.delivery() }
        }
    }
}
