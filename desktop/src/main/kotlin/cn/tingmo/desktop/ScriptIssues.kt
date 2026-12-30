package cn.tingmo.desktop

import java.security.MessageDigest
import java.sql.Connection
import java.text.Normalizer
import java.util.HexFormat
import org.json.JSONArray
import org.json.JSONObject

internal fun Connection.reviewTable() {
    createStatement().use {
        it.execute(
            """CREATE TABLE IF NOT EXISTS cue_reviews(
               book INTEGER NOT NULL,chapter INTEGER NOT NULL,cue INTEGER NOT NULL,
               signature TEXT NOT NULL,PRIMARY KEY(book,chapter,cue),
               FOREIGN KEY(book,chapter,cue) REFERENCES cues(book,chapter,id) ON DELETE CASCADE)"""
        )
    }
}

internal fun roleName(value: String): String =
    Normalizer.normalize(value.trim(), Normalizer.Form.NFKC).lowercase()

internal fun JSONObject.rows(name: String): List<JSONObject> {
    val items = optJSONArray(name) ?: return emptyList()
    return (0 until items.length()).mapNotNull { items.optJSONObject(it) }
}

internal fun JSONObject.aliases(): List<String> {
    val values = optJSONArray("aliases") ?: return emptyList()
    return (0 until values.length()).map { values.optString(it).trim() }.filter { it.isNotEmpty() }
}

internal fun Connection.castState(): JSONObject =
    createStatement().use { statement ->
        statement.executeQuery("SELECT data FROM desktop_state WHERE name='casting'").use {
            if (it.next()) JSONObject(it.getString(1)) else JSONObject()
        }
    }

internal fun Connection.bookSeries(book: Long): String =
    prepareStatement(
            "SELECT coalesce(d.series,'') FROM books b LEFT JOIN book_details d ON d.book=b.id WHERE b.id=?"
        )
        .use {
            it.setLong(1, book)
            it.executeQuery().use { r ->
                require(r.next()) { "书籍已移出书架" }
                r.getString(1)
            }
        }

/** Match against the same book-local and series actors shown in the casting editor. */
internal class ReviewCast(state: JSONObject, book: Long, series: String) {
    private val owners = mutableMapOf<String, MutableSet<String>>()
    private val names = mutableMapOf<String, List<String>>()
    private val temporary = mutableSetOf<String>()
    private val spelling = mutableMapOf<String, String>()

    init {
        val profiles = state.rows("profiles")
        val local = profiles.filter { it.optLong("book") == book }
        val localNames = local.mapTo(hashSetOf()) { roleName(it.optString("role")) }
        val visible =
            if (series.isBlank()) local
            else
                local +
                    profiles.filter {
                        it.optString("series") == series &&
                            roleName(it.optString("role")) !in localNames
                    }
        for (actor in visible) {
            val role = actor.optString("role").trim()
            if (role.isBlank() || role == "旁白") continue
            val variants = (actor.aliases() + role).distinct()
            names[roleName(role)] = variants
            if (
                actor.optBoolean("temporary") ||
                    actor.optBoolean("autoCreated") ||
                    actor.optBoolean("checkSpeaker")
            )
                temporary += roleName(role)
            for (value in variants) {
                val key = roleName(value)
                owners.getOrPut(key) { linkedSetOf() }.add(role)
                spelling[key] = value
            }
        }
    }

    fun collisions() =
        owners
            .filterValues { it.size > 1 }
            .map { (name, roles) ->
                "「" + spelling[name] + "」同时指向" + roles.joinToString("、")
            }

    fun reason(role: String, text: String): String? {
        val key = roleName(role)
        val people = owners[key]
        if (people != null && people.size > 1) return "别名对应多名角色，请核对身份"
        if (key in temporary) return "自动补建角色，请核对说话人"
        if (role.startsWith("未具名·") || role in setOf("他", "她", "它", "有人", "某人"))
            return "身份不确定，请核对说话人"
        val words = text.trim('“', '”', '「', '」', '『', '』', '‘', '’', '"', '＂', '…', ' ')
        val variants =
            names[key] ?: people?.singleOrNull()?.let { names[roleName(it)] } ?: listOf(role)
        if (
            variants.any { name ->
                name.length >= 2 &&
                    (words.startsWith(name) &&
                        words.getOrNull(name.length)?.let { it in "，,！!？?、…：:" } == true ||
                        words.trimEnd('。', '！', '？', '!', '?').endsWith("，" + name))
            }
        )
            return "台词里似乎在称呼说话人自己"
        return null
    }
}

internal fun signatureOf(value: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

private val askingCue = Regex("想问|要问|准备问|开口问|忍不住问|问清|问个|问道|问起|追问|反问|问了|询问|问[：:]")
private val openQuotes = setOf('“', '「', '『', '‘', '"', '＂')
private val closeQuotes = setOf('”', '」', '』', '’', '"', '＂')

private data class Concern(val kind: String, val reason: String)

private fun concerns(lines: List<JSONObject>, cast: ReviewCast): List<List<Concern>> {
    val result = List(lines.size) { mutableListOf<Concern>() }
    var from = 0
    while (from < lines.size) {
        val name = lines[from].getString("role")
        var end = from + 1
        while (end < lines.size && lines[end].getString("role") == name) end++
        if (
            name != "旁白" &&
                end - from >= 3 &&
                (from until end).count {
                    lines[it].getString("text").trimStart().firstOrNull() in openQuotes
                } >= 3
        )
            for (i in from until end) result[i].add(Concern("speaker", "连续多句同一人，核对是否有对答"))
        from = end
    }
    for ((i, line) in lines.withIndex()) {
        val role = line.getString("role")
        val text = line.getString("text").trim()
        val mood = line.optString("mood")
        val next = lines.getOrNull(i + 1)
        val previous = lines.getOrNull(i - 1)
        val quote = text.firstOrNull() in openQuotes
        val flags = result[i]
        if (role != "旁白") {
            if (role == "对白") flags += Concern("speaker", "尚未明确说话人")
            else cast.reason(role, text)?.let { flags += Concern("speaker", it) }
            if (
                next?.optString("role") == role &&
                    text.any { it == '？' || it == '?' } &&
                    (previous?.optString("role") == "旁白" &&
                        askingCue.containsMatchIn(previous.optString("text").takeLast(64)) ||
                        quote && next.optString("text").trimStart().firstOrNull() in openQuotes)
            ) {
                val question = Concern("speaker", "提问与回答标为同一人，核对是否为自问自答")
                flags += question
                result[i + 1] += question
            }
        } else if (quote && text.any { it in "？！?!。" })
            flags += Concern("speaker", "引语标为旁白，核对是否为对白")
        if (
            quote &&
                text.lastOrNull() !in closeQuotes &&
                next?.optString("text")?.trimStart()?.firstOrNull() in openQuotes
        )
            flags += Concern("split", "相邻引语可能切分不当")
        if (text.length >= 180 && text.lastOrNull() !in closeQuotes && text.last() !in "。？！?!…")
            flags += Concern("split", "长句在标点外截断，请核对切分")
        if (
            mood in setOf("自然", "平静", "中性", "正常") &&
                listOf("！！", "！？", "?!", "!!", "？！").any { text.contains(it) }
        )
            flags += Concern("mood", "强烈语气标为平静")
        if (
            mood in setOf("激动", "高兴", "愤怒", "大喊", "激昂") &&
                next?.optString("text")?.take(15)?.contains("低声") == true
        )
            flags += Concern("mood", "语气与下文低声提示可能不符")
        if (
            line.optLong("durationMs") >= 3500 &&
                text.count { it.isLetterOrDigit() } <= 3 &&
                line.optDouble("pause") == 0.0
        )
            flags += Concern("speech", "短句时长偏长，建议试听停顿")
        if (
            (line.optJSONObject("delivery")?.optJSONArray("readings")?.length() ?: 0) > 0 &&
                line.optString("speech").isBlank()
        )
            flags += Concern("speech", "核对特殊读音")
    }
    return result
}

// Manual proofreading and the pre-existing "checked" directing workflow have different lifetimes.
// Changing a recording alone does not invalidate a review unless a timing concern changes.
private fun proofSignature(line: JSONObject, why: String) =
    signatureOf(
        JSONArray()
            .put(line.getString("text"))
            .put(line.getString("role"))
            .put(line.optString("mood"))
            .put(line.optDouble("pause", 0.0))
            .put(line.optString("speech"))
            .put(line.optJSONObject("delivery") ?: JSONObject.NULL)
            .put(why)
            .toString()
    )

private fun decorateIssues(lines: List<JSONObject>, cast: ReviewCast, includeStamp: Boolean) {
    val concerns = concerns(lines, cast)
    for ((i, line) in lines.withIndex()) {
        val why = concerns[i].distinct()
        val explanation = why.joinToString("；") { it.reason }
        val flagged = line.optBoolean("flagged")
        val stored = line.optString("accepted")
        line.remove("accepted")
        val message =
            if (flagged) listOf("随听标错", explanation).filter { it.isNotEmpty() }.joinToString("；")
            else explanation
        if (message.isNotEmpty()) line.put("issues", message)
        if (includeStamp) {
            line.put("issue", message).put("reason", explanation)
            line.put("categories", JSONArray(why.map { it.kind }.distinct()))
        }
        // Hash only previously accepted lines and the small page actually sent to the user.
        if (stored.isNotEmpty() && !flagged && stored == proofSignature(line, explanation))
            line.put("reviewed", true)
    }
}

internal fun Connection.reviewOpen(payload: JSONObject): JSONObject {
    val book = payload.getJSONObject("book").getLong("id")
    val chapter = payload.getInt("chapter")
    val lines = payload.rows("cues")
    if (lines.isEmpty()) return payload
    prepareStatement(
            """SELECT cue,signature FROM cue_reviews WHERE book=?1 AND chapter=?2
           UNION ALL SELECT cue,NULL FROM cue_flags WHERE book=?1 AND chapter=?2"""
        )
        .use {
            it.setLong(1, book)
            it.setInt(2, chapter)
            it.executeQuery().use { rows ->
                while (rows.next()) {
                    val row = lines.getOrNull(rows.getInt(1) - 1) ?: continue
                    val signature = rows.getString(2)
                    if (signature == null) row.put("flagged", true)
                    else row.put("accepted", signature)
                }
            }
        }
    decorateIssues(lines, ReviewCast(castState(), book, bookSeries(book)), false)
    return payload
}

internal fun Connection.reviewChapter(
    book: Long,
    number: Int,
    cast: ReviewCast,
    textFor: (Long, Int) -> String,
): List<JSONObject> {
    val body = textFor(book, number)
    val lines = mutableListOf<JSONObject>()
    prepareStatement(
            """SELECT c.id,c.start,c.end,c.role,c.mood,c.pause,c.checked,c.speech,
           r.current,r.previous,f.note,h.title,d.spec,d.pending,l.ms,v.signature,f.updated FROM cues c
           JOIN chapters h ON h.book=c.book AND h.num=c.chapter
           LEFT JOIN cue_recordings r ON r.book=c.book AND r.chapter=c.chapter AND r.cue=c.id
           LEFT JOIN cue_flags f ON f.book=c.book AND f.chapter=c.chapter AND f.cue=c.id
           LEFT JOIN cue_delivery d ON d.book=c.book AND d.chapter=c.chapter AND d.cue=c.id
           LEFT JOIN recording_lengths l ON l.version=r.current
           LEFT JOIN cue_reviews v ON v.book=c.book AND v.chapter=c.chapter AND v.cue=c.id
           WHERE c.book=? AND c.chapter=? ORDER BY c.id"""
        )
        .use {
            it.setLong(1, book)
            it.setInt(2, number)
            it.executeQuery().use { r ->
                while (r.next()) {
                    val pending = r.getBoolean(14) && r.getString(9) != null
                    lines.add(
                        JSONObject()
                            .put("chapter", number)
                            .put("id", r.getInt(1))
                            .put("text", body.substring(r.getInt(2), r.getInt(3)))
                            .put("role", r.getString(4))
                            .put("mood", r.getString(5))
                            .put("pause", r.getDouble(6))
                            .put("checked", r.getBoolean(7))
                            .put("speech", r.getString(8))
                            .put("current", r.getString(9) ?: JSONObject.NULL)
                            .put("previous", r.getString(10) ?: JSONObject.NULL)
                            .put("flagged", r.getString(11) != null)
                            .put("note", r.getString(11).orEmpty())
                            .put("heading", r.getString(12))
                            .put("delivery", r.getString(13)?.let { JSONObject(it) })
                            .put("pending", pending)
                            .put("durationMs", if (pending) 0L else r.getLong(15))
                            .put("accepted", r.getString(16))
                            .put("flagTime", r.getLong(17))
                    )
                }
            }
        }
    decorateIssues(lines, cast, true)
    return lines
}

internal fun Connection.issuePage(
    book: Long,
    params: JSONObject,
    textFor: (Long, Int) -> String,
): JSONObject {
    val start = params.optInt("start", 0)
    val query = params.optString("query").trim()
    val category = params.optString("category", "all")
    require(
        query.length <= 256 &&
            start in 0..8000000 &&
            category in
                setOf("all", "speaker", "split", "speech", "mood", "flagged", "checked", "script")
    ) {
        "请检查校对范围"
    }
    val cast = ReviewCast(castState(), book, bookSeries(book))
    val items = JSONArray()
    val response =
        JSONObject()
            .put("lines", items)
            .put("more", false)
            .put("collisions", JSONArray(cast.collisions()))
    var skip = start
    val table =
        when (category) {
            "checked" -> "cue_reviews"
            "flagged" -> "cue_flags"
            else -> "cues"
        }
    val chapters =
        prepareStatement("SELECT DISTINCT chapter FROM $table WHERE book=? ORDER BY chapter").use {
            it.setLong(1, book)
            it.executeQuery().use { r -> buildList { while (r.next()) add(r.getInt(1)) } }
        }
    for (chapter in chapters) {
        for (line in reviewChapter(book, chapter, cast, textFor)) {
            val include =
                when (category) {
                    "script" -> true
                    "checked" -> line.optBoolean("reviewed")
                    "flagged" -> line.optBoolean("flagged")
                    else ->
                        !line.optBoolean("reviewed") &&
                            line.optString("issue").isNotEmpty() &&
                            (category == "all" ||
                                line.getJSONArray("categories").any { it == category })
                }
            if (
                !include ||
                    query.isNotEmpty() &&
                        listOf("text", "role", "speech", "note", "heading", "issue").none {
                            line.optString(it).contains(query, true)
                        }
            )
                continue
            if (skip > 0) {
                skip--
                continue
            }
            if (items.length() == 60) {
                response.put("more", true)
                break
            }
            line.put("signature", proofSignature(line, line.getString("reason")))
            line.remove("reason")
            items.put(line)
        }
        if (response.getBoolean("more")) break
    }
    decorateTexts(
        JSONObject()
            .put("book", JSONObject().put("id", book))
            .put("chapters", JSONArray())
            .put("cues", items)
    )
    return response
}

internal fun Connection.checkIssue(
    book: Long,
    params: JSONObject,
    textFor: (Long, Int) -> String,
): JSONObject = transaction {
    val chapter = params.getInt("chapter")
    val id = params.getInt("id")
    val cast = ReviewCast(castState(), book, bookSeries(book))
    val current = reviewChapter(book, chapter, cast, textFor).firstOrNull { it.getInt("id") == id }
    require(
        current != null &&
            proofSignature(current, current.getString("reason")) == params.getString("signature") &&
            current.getLong("flagTime") == params.optLong("flagTime", 0L)
    ) {
        "台本或标错已变化，请重新核对"
    }
    val value = params.getBoolean("reviewed")
    require(value != current.optBoolean("reviewed")) {
        "此项已更新，请刷新列表"
    }
    val sql =
        if (value) "INSERT OR REPLACE INTO cue_reviews(book,chapter,cue,signature) VALUES(?,?,?,?)"
        else "DELETE FROM cue_reviews WHERE book=? AND chapter=? AND cue=?"
    prepareStatement(sql).use {
        it.setLong(1, book)
        it.setInt(2, chapter)
        it.setInt(3, id)
        if (value) it.setString(4, params.getString("signature"))
        it.executeUpdate()
    }
    if (value && current.getBoolean("flagged"))
        prepareStatement("DELETE FROM cue_flags WHERE book=? AND chapter=? AND cue=?").use {
            it.setLong(1, book)
            it.setInt(2, chapter)
            it.setInt(3, id)
            it.executeUpdate()
        }
    JSONObject().put("reviewed", value)
}
