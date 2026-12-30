package cn.tingmo.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordingGroupTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun onlyMatchingChapterRetakeCanUndoAndRedoAcrossEngines() {
        DesktopApi(temp.newFolder()).use { api ->
            val id =
                api.call("importText", JSONObject().put("title", "桥").put("text", "等我。"))
                    .getLong("id")
            fun key() = JSONObject().put("book", id).put("chapter", 1).put("id", 1)
            val cue =
                api.call("open", key().put("mode", "studio")).getJSONArray("cues").getJSONObject(0)
            val a = "a".repeat(64)
            val b = "b".repeat(64)
            val c = "c".repeat(64)
            fun save(old: String?, next: String, voice: String) =
                key()
                    .put("expected", old)
                    .put("version", next)
                    .put("route", JSONObject().put("voice", voice))
            fun undo(old: String, next: String) =
                api.call(
                    "setRecording",
                    key().put("expected", old).put("version", next).put("restore", true),
                )
            api.call("setRecording", save(null, a, "本机"))
            api.call(
                "setRecording",
                save(a, b, "在线 · 清晨")
                    .put("localRetake", true)
                    .put("expectedScript", cue)
                    .put("draft", JSONObject(cue.toString()).put("role", "小夏")),
            )
            assertEquals(a, undo(b, a).getString("current"))
            assertEquals(b, undo(a, b).getString("current"))
            api.call("setRecording", save(b, c, "本机"))
            assertThrows(IllegalArgumentException::class.java) { undo(c, b) }
        }
    }

    @Test
    fun priorAudioRemainsAvailableButCannotReplaceIncompatibleTake() {
        DesktopApi(temp.newFolder()).use { api ->
            val id =
                api.call("importText", JSONObject().put("title", "散步").put("text", "海岸。"))
                    .getLong("id")
            fun key() = JSONObject().put("book", id).put("chapter", 1).put("id", 1)
            api.call("open", key().put("mode", "studio"))
            fun set(prev: String?, version: String, route: JSONObject, restore: Boolean = false) =
                api.call(
                    "setRecording",
                    key()
                        .put("expected", prev)
                        .put("version", version)
                        .put("route", route)
                        .put("restore", restore),
                )
            val a = "a".repeat(64)
            val b = "b".repeat(64)
            val old = JSONObject().put("voice", "本机").put("language", "Japanese")
            set(null, a, old)
            set(a, b, JSONObject().put("voice", "本机").put("language", "English"))
            assertThrows(IllegalArgumentException::class.java) { set(b, a, old, true) }
            val state = api.call("recording", key())
            assertEquals(b, state.getString("current"))
            assertEquals(a, state.getString("previous"))
            set(b, b, old)
            assertEquals(a, set(b, a, old, true).getString("current"))
        }
    }

    @Test
    fun rejectStaleSecondLineAndRollBackFirst() {
        DesktopApi(temp.newFolder()).use { api ->
            val id =
                api.call("importText", JSONObject().put("title", "启程").put("text", "出发。\n入夜。"))
                    .getLong("id")
            fun key() = JSONObject().put("book", id).put("chapter", 1)
            fun cues() = api.call("open", key().put("mode", "peek")).getJSONArray("cues")
            val source = cues()
            val items = JSONArray()
            for (i in 1..2) items.put(
                key()
                    .put("id", i)
                    .put("version", i.toString().repeat(64))
                    .put("expectedScript", source.getJSONObject(i - 1))
            )
            val request = key().put("items", items)
            api.call("updateCue", key().put("id", 2).put("speech", "风停了。"))
            assertThrows(IllegalArgumentException::class.java) {
                api.call("setRecordingGroup", request)
            }
            val fresh = cues()
            assertTrue(fresh.getJSONObject(0).isNull("current"))
            items.getJSONObject(1).put("expectedScript", fresh.getJSONObject(1))
            assertEquals(2, api.call("setRecordingGroup", request).getJSONArray("items").length())
            val ready = cues()
            assertEquals("1".repeat(64), ready.getJSONObject(0).getString("current"))
            assertEquals("2".repeat(64), ready.getJSONObject(1).getString("current"))
        }
    }
}
