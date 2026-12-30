package cn.tingmo.desktop

import java.sql.Connection
import org.json.JSONArray
import org.json.JSONObject

private val unsafeSummary =
    Regex("""(?i)(?:[a-z0-9_-]{28,}|(?:secret|authorization|access[_-]?key|password)\s*[:=])""")
private val whitespace = Regex("""\s+""")

// Keep the same two-chapter window as script-context.mjs. A partial phone analysis, stale chapter
// or unmatched source must never become the previous scene for a later voice or translation job.
internal fun Connection.mobileScenes(summary: JSONObject) {
    val books = JSONObject()
    var current = 0L
    var remaining = 3 * MOBILE_MB
    var count = 0
    val recent = ArrayDeque<JSONObject>()
    fun finish() {
        if (recent.isEmpty()) return
        val entry = JSONObject().put("scenes", JSONArray(recent.toList()))
        val size = entry.toString().toByteArray().size + 24
        if (size <= remaining) {
            remaining -= size
            count += recent.size
            books.put(current.toString(), entry)
        }
        recent.clear()
    }
    createStatement().use { s ->
        s.executeQuery(
                """SELECT c.book,c.num,n.summary FROM m_chapter_notes n
                JOIN m_chapters c ON c.id=n.ch
                WHERE c.marked=c.total AND c.total>0 AND length(n.summary) BETWEEN 1 AND 480
                AND c.total=(SELECT count(*) FROM m_match m WHERE m.ch=c.id)
                AND c.total=(SELECT count(*) FROM m_lines l WHERE l.ch=c.id)
                ORDER BY c.book,c.num"""
            )
            .use { rows ->
                while (rows.next()) {
                    val book = rows.getLong(1)
                    if (current != book) {
                        finish()
                        current = book
                    }
                    val raw = portableText(rows.getString(3), 480)
                    if (raw.isBlank() || unsafeSummary.containsMatchIn(raw)) continue
                    val short = raw.replace(whitespace, " ").take(120)
                    val event = if (short.last().isHighSurrogate()) short.dropLast(1) else short
                    if (recent.size >= 2) recent.removeFirst()
                    recent.addLast(JSONObject().put("chapter", rows.getInt(2)).put("event", event))
                }
            }
    }
    finish()
    if (!books.isEmpty) {
        prepareStatement("INSERT INTO desktop_state(name,data) VALUES('language',?)").use {
            it.setString(1, JSONObject().put("books", books).toString())
            it.executeUpdate()
        }
    }
    summary.put("scenes", count)
}
