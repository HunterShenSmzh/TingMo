package cn.tingmo.desktop

import java.sql.Connection
import org.json.JSONArray
import org.json.JSONObject

/** No media or provider configuration is kept with a chapter. Summary reads never load prose. */
internal fun Connection.soundPlan(params: JSONObject): JSONObject {
    val action = params.getString("action")
    if (action == "gaps") {
        val assets = params.optJSONArray("assets") ?: JSONArray()
        val installed = (0 until assets.length()).map { assets.optString(it) }.toSet()
        val counts = mutableMapOf<Triple<String, String, Boolean>, Int>()
        createStatement().use { statement ->
            statement
                .executeQuery("SELECT summary FROM sound_plans WHERE length(summary)<=65536")
                .use { rows ->
                    while (rows.next()) {
                        val summary =
                            runCatching { JSONObject(rows.getString(1)) }.getOrNull() ?: continue
                        val needs = summary.optJSONArray("required") ?: JSONArray()
                        if ((0 until needs.length()).any { needs.optString(it) !in installed })
                            continue
                        val gaps = summary.optJSONArray("gaps") ?: continue
                        val unique = mutableSetOf<Triple<String, String, Boolean>>()
                        for (i in 0 until minOf(gaps.length(), 6)) {
                            val gap = gaps.optJSONObject(i) ?: continue
                            val name = (gap.opt("name") as? String)?.trim() ?: continue
                            val kind = gap.optString("kind")
                            if (kind !in setOf("music", "beds", "shots", "stings")) continue
                            if (name.length !in 1..64) continue
                            val key = Triple(kind, name, gap.optBoolean("filtered"))
                            if (unique.add(key)) counts[key] = (counts[key] ?: 0) + 1
                        }
                    }
                }
        }
        val items = JSONArray()
        for ((key, count) in counts.entries.sortedByDescending { it.value }.take(500)) {
            items.put(
                JSONObject()
                    .put("kind", key.first)
                    .put("name", key.second)
                    .put("filtered", key.third)
                    .put("count", count)
            )
        }
        return JSONObject().put("gaps", items)
    }
    val book = params.getLong("book")
    val chapter = params.getInt("chapter")
    when (action) {
        "put" -> {
            val data = params.getJSONObject("data").toString()
            val summary = params.getJSONObject("summary").toString()
            require(data.length <= 4 * 1024 * 1024 && summary.length <= 65536) { "本章音效过多" }
            prepareStatement(
                    """INSERT INTO sound_plans(book,chapter,data,summary) VALUES(?,?,?,?)
                    ON CONFLICT(book,chapter) DO UPDATE SET data=excluded.data,summary=excluded.summary"""
                )
                .use {
                    it.setLong(1, book)
                    it.setInt(2, chapter)
                    it.setString(3, data)
                    it.setString(4, summary)
                    it.executeUpdate()
                }
            return JSONObject().put("ok", true)
        }
        "get" -> {
            val result = JSONObject()
            prepareStatement(
                    "SELECT data FROM sound_plans WHERE book=? AND chapter=? AND length(data)<=4194304"
                )
                .use {
                    it.setLong(1, book)
                    it.setInt(2, chapter)
                    it.executeQuery().use { rows ->
                        if (rows.next()) result.put("data", JSONObject(rows.getString(1)))
                    }
                }
            val history = JSONArray()
            // Re-evaluate volume order at read time. Two unnumbered volumes have no implied order.
            prepareStatement(
                    """SELECT p.summary FROM sound_plans p
                    LEFT JOIN book_details b ON b.book=p.book
                    LEFT JOIN book_details here ON here.book=?
                    WHERE length(p.summary)<=65536 AND ((p.book=? AND p.chapter<?) OR
                    (here.series<>'' AND b.series=here.series AND b.volume>0 AND b.volume<here.volume))
                    ORDER BY b.volume DESC,p.book DESC,p.chapter DESC LIMIT 16"""
                )
                .use {
                    it.setLong(1, book)
                    it.setLong(2, book)
                    it.setInt(3, chapter)
                    it.executeQuery().use { rows ->
                        while (rows.next()) {
                            runCatching { JSONObject(rows.getString(1)) }.getOrNull()?.let {
                                history.put(it)
                            }
                        }
                    }
                }
            return result.put("history", history)
        }
        else -> throw IllegalArgumentException("未知音效操作")
    }
}
