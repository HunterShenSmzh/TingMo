package cn.tingmo.desktop

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TranslationDraftTest {
    @get:Rule val temp = TemporaryFolder()

    private fun key(book: Long) = JSONObject().put("book", book).put("chapter", 1).put("id", 1)

    private fun DesktopApi.line(book: Long) =
        call("open", key(book).put("mode", "peek").put("compact", true))
            .getJSONArray("cues")
            .getJSONObject(0)

    private fun JSONObject.translation() = getJSONObject("delivery").getJSONObject("translation")

    private fun edit(old: JSONObject, words: String = "Wind.", target: String = "English") =
        JSONObject()
            .put("id", 1)
            .put("speech", words)
            .put("expectedDraft", old)
            .put(
                "delivery",
                JSONObject()
                    .put("language", target)
                    .put(
                        "translation",
                        JSONObject()
                            .put("words", words)
                            .put("target", target)
                            .put("sourceLanguage", "Chinese")
                            .put("use", "auto"),
                    ),
            )

    private fun DesktopApi.apply(book: Long, edit: JSONObject) =
        call("updateCues", key(book).put("cues", JSONArray().put(edit)))

    @Test
    fun translationFollowsAnalysisThenVoiceAndRejectsAnInFlightChange() {
        DesktopApi(temp.newFolder()).use { api ->
            val book =
                api.call("importText", JSONObject().put("title", "测试").put("text", "风。"))
                    .getLong("id")
            fun rule(from: String, to: String, flags: Int) =
                JSONObject().put("pattern", from).put("replacement", to).put("flags", flags)
            fun configure(voice: String, display: String = "晴") {
                api.call(
                    "textTools",
                    key(book)
                        .put("action", "save")
                        .put("global", JSONArray().put(rule("风", "海风", 2)))
                        .put(
                            "local",
                            JSONArray().put(rule("海风", voice, 4)).put(rule("风", display, 1)),
                        ),
                )
            }
            fun signed(old: JSONObject) =
                edit(old).also {
                    it.translation()
                        .put("role", old.getString("role"))
                        .put("inputKey", old.getString("translationKey"))
                }
            configure("微风")
            val source = api.line(book)
            assertEquals("风。", source.getString("text"))
            assertEquals("海风。", source.getString("analysisText"))
            assertEquals("微风。", source.getString("translationText"))
            assertEquals(signatureOf("微风。"), source.getString("translationKey"))
            configure("微风", "云")
            api.apply(book, signed(source))
            val translated = api.line(book)
            assertEquals(
                source.getString("translationKey"),
                translated.translation().getString("inputKey"),
            )
            val inFlight =
                signed(translated).also {
                    it.put("speech", "Changed.")
                    it.translation().put("words", "Changed.")
                }
            configure("凉风")
            assertThrows(IllegalArgumentException::class.java) { api.apply(book, inFlight) }
            val stale = api.line(book)
            assertEquals("Wind.", stale.getString("speech"))
            assertNotEquals(
                stale.getString("translationKey"),
                stale.translation().getString("inputKey"),
            )
            for ((key, value) in listOf("inputKey" to "short", "role" to "其他人")) {
                val bad = signed(stale)
                bad.translation().put(key, value)
                assertThrows(IllegalArgumentException::class.java) { api.apply(book, bad) }
            }
            api.apply(book, signed(stale))
            api.call("updateCue", key(book).put("role", "船长"))
            val renamed = api.line(book)
            assertEquals("船长", renamed.getString("role"))
            assertEquals(source.getString("role"), renamed.translation().getString("role"))
            assertEquals("风。", renamed.getString("text"))
        }
    }

    @Test
    fun manualEditsAndRecordingsRemainProtectedAcrossRestarts() {
        val folder = temp.newFolder()
        val book =
            DesktopApi(folder).use { api ->
                val book =
                    api.call("importText", JSONObject().put("title", "海风").put("text", "风。"))
                        .getLong("id")
                val source = api.line(book)
                api.apply(book, edit(source))
                val english = api.line(book)
                assertEquals("auto", english.translation().getString("use"))
                api.apply(book, edit(english, "Vent.", "French"))
                val french = api.line(book)
                assertEquals("Vent.", french.getString("speech"))
                assertThrows(IllegalArgumentException::class.java) {
                    api.apply(book, edit(english))
                }
                api.call("setRecording", key(book).put("version", "a".repeat(64)))
                assertThrows(IllegalArgumentException::class.java) { api.apply(book, edit(french)) }
                api.call("updateCue", key(book).put("speech", "手写海风。"))
                val manual = api.line(book)
                assertEquals("manual", manual.translation().getString("use"))
                assertEquals("Vent.", manual.translation().getString("words"))
                api.call(
                    "setRecording",
                    key(book).put("version", "b".repeat(64)).put("expected", "a".repeat(64)),
                )
                book
            }
        DesktopApi(folder).use { api ->
            assertEquals("手写海风。", api.line(book).getString("speech"))
            api.call(
                "setRecording",
                key(book)
                    .put("version", "a".repeat(64))
                    .put("expected", "b".repeat(64))
                    .put("restore", true),
            )
            val restored = api.line(book)
            assertEquals("auto", restored.translation().getString("use"))
            assertEquals("Vent.", restored.getString("speech"))
            assertEquals("风。", restored.getString("text"))
            api.call(
                "updateCue",
                key(book)
                    .put("speech", "")
                    .put("clearTake", true)
                    .put("expectedCurrent", "a".repeat(64))
                    .put("expectedScript", restored),
            )
            val source = api.line(book)
            assertEquals("source", source.translation().getString("use"))
            assertEquals("Chinese", source.getJSONObject("delivery").getString("language"))
            api.apply(book, edit(source))
            assertEquals("Wind.", api.line(book).getString("speech"))
        }
    }

    @Test
    fun ambiguousSpeechCheckedLinesAndInvalidDraftsCannotBeOverwritten() {
        DesktopApi(temp.newFolder()).use { api ->
            val book =
                api.call("importText", JSONObject().put("title", "海风").put("text", "风。"))
                    .getLong("id")
            // Cue rows are materialized when the chapter is first opened.
            assertEquals(1, api.line(book).getInt("id"))
            api.call(
                "updateCue",
                key(book)
                    .put("speech", "Legacy.")
                    .put("delivery", JSONObject().put("language", "English")),
            )
            assertThrows(IllegalArgumentException::class.java) {
                api.apply(book, edit(api.line(book)))
            }
            assertEquals("Legacy.", api.line(book).getString("speech"))
            api.call("updateCue", key(book).put("speech", "").put("checked", true))
            assertThrows(IllegalArgumentException::class.java) {
                api.apply(book, edit(api.line(book)))
            }
            api.call("updateCue", key(book).put("checked", false))
            val source = api.line(book)
            for (invalid in
                listOf(
                    edit(source, "a".repeat(1001)),
                    edit(source, "draft", "bad"),
                    edit(source).put("speech", "other"),
                )) {
                assertThrows(IllegalArgumentException::class.java) { api.apply(book, invalid) }
            }
            assertEquals("", api.line(book).getString("speech"))
        }
    }
}
