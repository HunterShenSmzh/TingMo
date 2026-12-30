package cn.tingmo.desktop

import java.sql.Connection
import org.json.JSONArray
import org.json.JSONObject

/**
 * A shelf summary must not initialize a script, change a cursor, load the chapter text into memory,
 * or count a superseded recording awaiting a retake as playable audio.
 */
internal fun Connection.bookOverview(book: Long): JSONObject {
    require(book > 0) { "请选择书籍" }
    val chapters = JSONArray()
    var characters = 0L
    var duration = 0L
    var unknown = 0
    var ready = 0
    var mobile = 0
    prepareStatement(
            """WITH audio AS (
               SELECT c.chapter,count(*) AS total,count(r.current) AS playable,
                      sum(l.ms) AS lengthMs,count(r.current)-count(l.ms) AS unknown,
                      max(CASE WHEN json_valid(s.routing) THEN
                        json_type(s.routing,'$.mobileSolo')='true' ELSE 0 END) AS mobile
               FROM cues c
               LEFT JOIN cue_delivery d ON d.book=c.book AND d.chapter=c.chapter AND d.cue=c.id
               LEFT JOIN cue_recordings r ON r.book=c.book AND r.chapter=c.chapter
                    AND r.cue=c.id AND coalesce(d.pending,0)=0
               LEFT JOIN recording_lengths l ON l.version=r.current
               LEFT JOIN recording_scripts s ON s.book=r.book AND s.chapter=r.chapter
                    AND s.cue=r.cue AND s.version=r.current
               WHERE c.book=?1 GROUP BY c.chapter)
               SELECT h.num,h.title,length(h.body),a.total,a.playable,a.lengthMs,a.unknown,a.mobile
               FROM chapters h LEFT JOIN audio a ON h.num=a.chapter
               WHERE h.book=?1 ORDER BY h.num"""
        )
        .use {
            it.setLong(1, book)
            it.executeQuery().use { r ->
                while (r.next()) {
                    val chars = r.getInt(3)
                    val total = r.getInt(4)
                    val playable = r.getInt(5)
                    val ms = r.getLong(6)
                    val missing = r.getInt(7)
                    val fromSolo = r.getBoolean(8)
                    if (fromSolo) mobile++
                    characters += chars
                    duration += ms
                    unknown += missing
                    if (total > 0 && total == playable) ready++
                    chapters.put(
                        JSONObject()
                            .put("number", r.getInt(1))
                            .put("title", r.getString(2))
                            .put("chars", chars)
                            .put("total", total)
                            .put("recorded", playable)
                            .put("durationMs", ms)
                            .put("unknown", missing)
                            .put("mobileSolo", fromSolo)
                    )
                }
            }
        }
    require(chapters.length() > 0) { "书籍已移出书架" }
    return JSONObject()
        .put("chapters", chapters)
        .put("chars", characters)
        .put("ready", ready)
        .put("durationMs", duration)
        .put("unknown", unknown)
        .put("mobileSoloChapters", mobile)
}
