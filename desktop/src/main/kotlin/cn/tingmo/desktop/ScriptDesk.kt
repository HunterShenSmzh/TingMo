package cn.tingmo.desktop

import java.sql.Connection
import org.json.JSONArray
import org.json.JSONObject

/** Search initialized scripts without changing the last reading, listening or editing location. */
internal fun Connection.scriptPage(
    book: Long,
    query: String,
    filter: String,
    start: Int,
    textFor: (Int) -> String,
): JSONObject {
    require(start >= 0 && start <= 8_000_000) { "起始位置无效" }
    val where =
        when (filter) {
            "all" -> "1=1"
            "takes" -> "r.current IS NOT NULL"
            "recorded" -> "r.current IS NOT NULL AND coalesce(d.pending,0)=0"
            "missing" -> "r.current IS NULL OR d.pending=1"
            "outdated" -> "r.current IS NOT NULL AND d.pending=1"
            "revised" -> "c.speech<>''"
            "pending" -> "c.checked=0"
            "previous" -> "r.previous IS NOT NULL"
            "flagged" -> "f.cue IS NOT NULL"
            else -> throw IllegalArgumentException("校对范围无效")
        }
    val result = JSONArray()
    val page = JSONObject().put("lines", result).put("more", false)
    val needle = query.trim()
    val skip = if (needle.isEmpty()) " LIMIT 61 OFFSET $start" else ""
    var found = 0
    var body = ""
    var chapter = -1
    prepareStatement(
            """SELECT c.chapter,c.id,c.start,c.end,c.role,c.mood,c.pause,c.checked,c.speech,
           r.current,r.previous,f.note,h.title,d.spec,d.pending,s.routing FROM cues c
           JOIN chapters h ON c.book=h.book AND c.chapter=h.num
           LEFT JOIN cue_recordings r ON c.book=r.book AND c.chapter=r.chapter AND c.id=r.cue
           LEFT JOIN recording_scripts s ON c.book=s.book AND c.chapter=s.chapter AND c.id=s.cue AND s.version=r.current
           LEFT JOIN cue_flags f ON c.book=f.book AND c.chapter=f.chapter AND c.id=f.cue
           LEFT JOIN cue_delivery d ON c.book=d.book AND c.chapter=d.chapter AND c.id=d.cue
           WHERE c.book=? AND ($where) ORDER BY c.chapter,c.id $skip"""
        )
        .use { s ->
            s.setLong(1, book)
            s.executeQuery().use { r ->
                while (r.next()) {
                    val next = r.getInt(1)
                    if (next != chapter) {
                        chapter = next
                        body = textFor(next)
                    }
                    // Offsets use UTF-16; SQLite substr() counts Unicode code points instead.
                    val text = body.substring(r.getInt(3), r.getInt(4))
                    val role = r.getString(5)
                    val speech = r.getString(9)
                    val flag = r.getString(12)
                    val heading = r.getString(13)
                    if (
                        needle.isNotEmpty() &&
                            (listOf(text, role, speech, flag.orEmpty(), heading).none {
                                it.contains(needle, true)
                            } || found++ < start)
                    )
                        continue
                    if (result.length() == 60) {
                        page.put("more", true)
                        break
                    }
                    result.put(
                        JSONObject()
                            .put("chapter", chapter)
                            .put("id", r.getInt(2))
                            .put("start", r.getInt(3))
                            .put("end", r.getInt(4))
                            .put(
                                "route",
                                r.getString(16)?.takeIf { it.isNotBlank() }?.let { JSONObject(it) },
                            )
                            .put("text", text)
                            .put("role", role)
                            .put("mood", r.getString(6))
                            .put("pause", r.getDouble(7))
                            .put("checked", r.getBoolean(8))
                            .put("speech", speech)
                            .put("current", r.getString(10) ?: JSONObject.NULL)
                            .put("previous", r.getString(11) ?: JSONObject.NULL)
                            .put("flagged", flag != null)
                            .put("note", flag.orEmpty())
                            .put("heading", heading)
                            .put("delivery", r.getString(14)?.let { JSONObject(it) })
                            .put("pending", r.getBoolean(15) && r.getString(10) != null)
                    )
                }
            }
        }
    decorateTexts(
        JSONObject()
            .put("book", JSONObject().put("id", book))
            .put("chapters", JSONArray())
            .put("cues", result)
    )
    return page
}

internal fun Connection.applyRecordedDraft(book: Long, chapter: Int, cue: Int, draft: CueEdit) {
    require(
        draft.id == cue &&
            draft.role != null &&
            draft.mood != null &&
            draft.pause != null &&
            draft.speech != null
    ) {
        "请填写完整配音稿"
    }
    prepareStatement(
            "UPDATE cues SET role=?,mood=?,pause=?,checked=?,speech=? WHERE book=? AND chapter=? AND id=?"
        )
        .use { s ->
            s.setString(1, draft.role)
            s.setString(2, draft.mood)
            s.setDouble(3, draft.pause)
            s.setBoolean(4, draft.checked)
            s.setString(5, draft.speech)
            s.setLong(6, book)
            s.setInt(7, chapter)
            s.setInt(8, cue)
            require(s.executeUpdate() == 1) { "台词不存在" }
        }
}
