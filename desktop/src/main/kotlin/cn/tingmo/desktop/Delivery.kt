package cn.tingmo.desktop

import java.sql.Connection
import org.json.JSONArray
import org.json.JSONObject

// Keep timing and pronunciation tied to the final, dictionary-expanded text. An edit to
// the source or a dictionary can invalidate UTF-16 offsets without moving the original cue.
private val supportedLanguages =
    setOf("", "Chinese", "English", "Japanese", "Korean", "French", "German", "Spanish", "Russian")
private val translationKey = Regex("[0-9a-f]{64}")

internal fun JSONObject.delivery(): String? {
    val input = optJSONObject("delivery") ?: return null
    val language = input.optString("language")
    require(language in supportedLanguages) { "不支持的配音语种" }
    val text = input.optString("text")
    require(text.length <= 8500) { "朗读稿过长" }
    val values = JSONObject().put("language", language)
    input.optJSONObject("translation")?.let { row ->
        val target = row.getString("target")
        val original = row.getString("sourceLanguage")
        val words = row.getString("words")
        val use = row.getString("use")
        require(
            target.isNotEmpty() &&
                target in supportedLanguages &&
                original in supportedLanguages &&
                words.isNotBlank() &&
                words.length <= 1000 &&
                use in setOf("auto", "manual", "source")
        ) {
            "自动译稿或配音语种无效"
        }
        values.put(
            "translation",
            JSONObject()
                .put("target", target)
                .put("sourceLanguage", original)
                .put("words", words)
                .put("use", use),
        )
        if (row.has("inputKey") || row.has("role")) {
            val key = row.optString("inputKey")
            val role = row.optString("role")
            require(translationKey.matches(key) && role.isNotBlank() && role.length <= 64) {
                "自动译稿的说话人或输入记录无效"
            }
            values.getJSONObject("translation").put("role", role).put("inputKey", key)
        }
    }
    val rate = input.optInt("lineRate", 100)
    require(rate in 80..120) { "本句语速应在 80% 到 120% 之间" }
    if (rate != 100) values.put("lineRate", rate)
    val readings = input.optJSONArray("readings") ?: JSONArray()
    val pauses = input.optJSONArray("pauses") ?: JSONArray()
    require(readings.length() <= 10 && pauses.length() <= 32) { "每句最多 10 处注音、32 处停顿" }
    val words = mutableSetOf<String>()
    val output = JSONArray()
    for (i in 0 until readings.length()) {
        val row = readings.getJSONObject(i)
        val word = row.getString("word")
        val pinyin = row.getString("pinyin")
        require(
            word.isNotBlank() &&
                word.length <= 32 &&
                text.contains(word) &&
                words.add(word) &&
                pinyin.length <= 128 &&
                pinyin.matches(Regex("[A-Za-züÜvV]+[0-5]?( [A-Za-züÜvV]+[0-5]?)*"))
        ) {
            "注音词必须存在于朗读稿中，请用空格分隔拼音"
        }
        output.put(JSONObject().put("word", word).put("pinyin", pinyin))
    }
    val gaps = JSONArray()
    var last = 0
    for (i in 0 until pauses.length()) {
        val row = pauses.getJSONObject(i)
        val offset = row.getInt("offset")
        val ms = row.getInt("ms")
        require(
            offset > last &&
                offset < text.length &&
                !text[offset].isLowSurrogate() &&
                ms in 100..900 &&
                ms % 100 == 0
        ) {
            "句中停顿位置或时长无效"
        }
        last = offset
        gaps.put(JSONObject().put("offset", offset).put("ms", ms))
    }
    if (!gaps.isEmpty || !output.isEmpty)
        values.put("text", text).put("readings", output).put("pauses", gaps)
    return values.toString()
}

// Old databases contain only the effective speech. Only a matching automatic
// draft can give the translation worker permission to change an existing line.
internal fun CueEdit.checkTranslation() {
    val row = delivery?.let { JSONObject(it).optJSONObject("translation") } ?: return
    require(
        when (row.getString("use")) {
            "auto" -> speech == row.getString("words")
            "manual" -> !speech.isNullOrEmpty()
            "source" -> speech == ""
            else -> false
        }
    ) {
        "译稿与当前朗读稿不一致，请重新打开修订。"
    }
}

internal fun CueRecording.canTranslate(expected: CueEdit): Boolean {
    if (current != null || expected != script || expected.checked) return false
    if (expected.speech.isNullOrEmpty()) return true
    val old = expected.delivery?.let { JSONObject(it).optJSONObject("translation") }
    return old?.optString("use") == "auto" && old.optString("words") == expected.speech
}

// A partial edit from an older client may have changed speech without knowing
// the current draft. Keep the proposal, but never make the new text replaceable.
internal fun CueEdit.withPriorDraft(before: CueEdit?): CueEdit {
    if (before?.delivery == null || speech == null) return this
    val original = JSONObject(before.delivery)
    val saved = original.optJSONObject("translation") ?: return this
    val next = delivery?.let { JSONObject(it) }
    if (next?.has("translation") == true) return this
    if (next == null && before.speech == speech) return this
    val spec = next ?: original
    if (before.speech != speech) {
        saved.put("use", if (speech.isEmpty()) "source" else "manual")
        if (next == null) {
            listOf("text", "readings", "pauses").forEach { spec.remove(it) }
            if (speech.isEmpty()) spec.put("language", saved.getString("sourceLanguage"))
        }
    }
    spec.put("translation", saved)
    return copy(delivery = JSONObject().put("delivery", spec).delivery())
}

internal fun Connection.deliveryTable() {
    createStatement().use {
        it.execute(
            """CREATE TABLE IF NOT EXISTS cue_delivery(
        book INTEGER NOT NULL,chapter INTEGER NOT NULL,cue INTEGER NOT NULL,spec TEXT,pending INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY(book,chapter,cue),FOREIGN KEY(book,chapter,cue) REFERENCES cues(book,chapter,id) ON DELETE CASCADE)"""
        )
    }
}

internal fun Connection.setDelivery(
    book: Long,
    chapter: Int,
    cue: Int,
    spec: String?,
    pending: Boolean? = null,
) {
    if (spec == null && pending == null) return
    prepareStatement(
            """INSERT INTO cue_delivery(book,chapter,cue,spec,pending) VALUES(?1,?2,?3,?4,coalesce(?5,0))
       ON CONFLICT(book,chapter,cue) DO UPDATE SET spec=coalesce(?4,spec),pending=coalesce(?5,pending)"""
        )
        .use {
            it.setLong(1, book)
            it.setInt(2, chapter)
            it.setInt(3, cue)
            it.setString(4, spec)
            it.setObject(5, pending?.let { p -> if (p) 1 else 0 })
            it.executeUpdate()
        }
}

internal fun Connection.includeDelivery(payload: JSONObject): JSONObject {
    val book = payload.getJSONObject("book").getLong("id")
    val chapter = payload.getInt("chapter")
    val cues = payload.getJSONArray("cues")
    prepareStatement("SELECT cue,spec,pending FROM cue_delivery WHERE book=? AND chapter=?").use {
        it.setLong(1, book)
        it.setInt(2, chapter)
        it.executeQuery().use { rows ->
            while (rows.next()) {
                val index = rows.getInt(1) - 1
                val row = cues.optJSONObject(index) ?: continue
                require(row.getInt("id") == index + 1) { "台本顺序无效" }
                rows.getString(2)?.let { raw -> row.put("delivery", JSONObject(raw)) }
                if (rows.getBoolean(3) && !row.isNull("current")) {
                    row.put("pendingVersion", row.getString("current"))
                        .put("current", JSONObject.NULL)
                        .put("durationMs", JSONObject.NULL)
                }
            }
        }
    }
    return payload
}

internal fun Connection.resetPending(book: Long, chapter: Int, cue: Int) {
    prepareStatement(
            "UPDATE cue_delivery SET pending=0 WHERE book=? AND chapter=? AND cue=? AND pending<>0"
        )
        .use {
            it.setLong(1, book)
            it.setInt(2, chapter)
            it.setInt(3, cue)
            it.executeUpdate()
        }
}

internal fun Connection.restoreDelivery(book: Long, chapter: Int, cue: Int, version: String) {
    prepareStatement("DELETE FROM cue_delivery WHERE book=? AND chapter=? AND cue=?").use {
        it.setLong(1, book)
        it.setInt(2, chapter)
        it.setInt(3, cue)
        it.executeUpdate()
    }
    val saved =
        prepareStatement(
                "SELECT routing FROM recording_scripts WHERE book=? AND chapter=? AND cue=? AND version=?"
            )
            .use {
                it.setLong(1, book)
                it.setInt(2, chapter)
                it.setInt(3, cue)
                it.setString(4, version)
                it.executeQuery().use { r -> if (r.next()) r.getString(1) else null }
            }
    if (!saved.isNullOrEmpty()) setDelivery(book, chapter, cue, JSONObject(saved).delivery())
}

internal fun Connection.removeTake(book: Long, chapter: Int, cue: Int) {
    prepareStatement("DELETE FROM cue_recordings WHERE book=? AND chapter=? AND cue=?").use {
        it.setLong(1, book)
        it.setInt(2, chapter)
        it.setInt(3, cue)
        it.executeUpdate()
    }
    resetPending(book, chapter, cue)
}
