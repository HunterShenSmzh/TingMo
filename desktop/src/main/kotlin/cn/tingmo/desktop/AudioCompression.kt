package cn.tingmo.desktop

import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import org.json.JSONArray
import org.json.JSONObject

// Both tables belong to this machine only. The snapshot allowlist deliberately excludes
// them. The retained WAV is the active recording until a whole chapter has been verified.
private fun Connection.compressionIndex() {
    createStatement().use {
        it.execute("CREATE INDEX IF NOT EXISTS recording_current ON cue_recordings(current)")
        it.execute("CREATE INDEX IF NOT EXISTS recording_previous ON cue_recordings(previous)")
        it.execute("CREATE TABLE IF NOT EXISTS mp3_copies(wav TEXT PRIMARY KEY,mp3 TEXT NOT NULL)")
        it.execute(
            """CREATE TABLE IF NOT EXISTS mp3_pending(
               book INTEGER NOT NULL,chapter INTEGER NOT NULL,revision TEXT NOT NULL,
               automatic INTEGER NOT NULL,PRIMARY KEY(book,chapter),
               FOREIGN KEY(book,chapter) REFERENCES chapters(book,num) ON DELETE CASCADE)"""
        )
    }
}

internal fun Connection.hasCompressionIndex() =
    createStatement().use { s ->
        s.executeQuery("SELECT 1 FROM sqlite_schema WHERE type='table' AND name='mp3_copies'").use {
            it.next()
        }
    }

internal fun Connection.compressionCopies(book: Long? = null): JSONArray {
    val copies = JSONArray()
    val limit = if (book == null) "" else "book=?1 AND "
    prepareStatement(
            """SELECT wav,mp3 FROM mp3_copies m
           WHERE EXISTS(SELECT 1 FROM cue_recordings WHERE $limit current=m.wav)
              OR EXISTS(SELECT 1 FROM cue_recordings WHERE $limit previous=m.wav)"""
        )
        .use {
            if (book != null) it.setLong(1, book)
            it.executeQuery().use { r ->
                while (r.next()) copies.put(JSONArray().put(r.getString(1)).put(r.getString(2)))
            }
        }
    return copies
}

// One ordered read for the entire selection. Rechecking one chapter at commit also
// catches a new, missing or reordered line, a pending revision, or a changed old take.
private fun Connection.compressionPlan(book: Long?, chapter: Int?): JSONArray {
    val result = JSONArray()
    val filter =
        when {
            chapter != null -> "WHERE c.book=?1 AND c.chapter=?2"
            book != null -> "WHERE c.book=?1"
            else -> ""
        }
    prepareStatement(
            """SELECT c.book,c.chapter,c.id,r.current,r.previous,d.pending,l.ms,m.mp3,h.title,b.title
          FROM cues c JOIN chapters h ON h.book=c.book AND h.num=c.chapter
          JOIN books b ON b.id=c.book
          LEFT JOIN cue_recordings r ON r.book=c.book AND r.chapter=c.chapter AND r.cue=c.id
          LEFT JOIN cue_delivery d ON d.book=c.book AND d.chapter=c.chapter AND d.cue=c.id
          LEFT JOIN recording_lengths l ON l.version=r.current
          LEFT JOIN mp3_copies m ON m.wav=r.current
          $filter ORDER BY c.book,c.chapter,c.id"""
        )
        .use { s ->
            if (book != null) s.setLong(1, book)
            if (chapter != null) s.setInt(2, chapter)
            s.executeQuery().use { r ->
                var currentBook = 0L
                var currentChapter = 0
                var row = JSONObject()
                var complete = false
                var items = JSONArray()
                val seen = mutableSetOf<String>()
                val hash = MessageDigest.getInstance("SHA-256")
                fun finish() {
                    if (complete && !items.isEmpty)
                        result.put(
                            row.put("items", items)
                                .put("revision", HexFormat.of().formatHex(hash.digest()))
                        )
                }
                while (r.next()) {
                    if (currentBook != r.getLong(1) || currentChapter != r.getInt(2)) {
                        finish()
                        currentBook = r.getLong(1)
                        currentChapter = r.getInt(2)
                        row =
                            JSONObject()
                                .put("book", currentBook)
                                .put("chapter", currentChapter)
                                .put("title", r.getString(9).take(180))
                                .put("bookTitle", r.getString(10).take(180))
                        complete = true
                        items = JSONArray()
                        hash.reset()
                        seen.clear()
                    }
                    val version = r.getString(4)
                    if (version == null || r.getInt(6) != 0) complete = false
                    if (!complete) continue
                    require(recordingVersion.matches(version)) { "本章录音索引异常" }
                    hash.update(
                        (r.getInt(3).toString() +
                                "/" +
                                version +
                                "/" +
                                r.getString(5).orEmpty() +
                                "\n")
                            .toByteArray()
                    )
                    if (seen.add(version)) {
                        val ms = r.getLong(7)
                        items.put(
                            JSONArray()
                                .put(version)
                                .put(if (r.wasNull()) JSONObject.NULL else ms)
                                .put(r.getString(8) ?: JSONObject.NULL)
                        )
                    }
                }
                finish()
            }
        }
    return result
}

private fun Connection.dropPending(book: Long, chapter: Int, revision: String? = null) {
    prepareStatement(
            "DELETE FROM mp3_pending WHERE book=?1 AND chapter=?2 AND (?3 IS NULL OR revision=?3)"
        )
        .use {
            it.setLong(1, book)
            it.setInt(2, chapter)
            it.setString(3, revision)
            it.executeUpdate()
        }
}

private fun Connection.queueCompression(
    book: Long,
    chapter: Int,
    revision: String,
    automatic: Boolean,
) {
    prepareStatement(
            "INSERT OR REPLACE INTO mp3_pending(book,chapter,revision,automatic) VALUES(?,?,?,?)"
        )
        .use {
            it.setLong(1, book)
            it.setInt(2, chapter)
            it.setString(3, revision)
            it.setBoolean(4, automatic)
            it.executeUpdate()
        }
}

private fun Connection.pendingCompressions(enabled: Boolean): JSONArray {
    val items = JSONArray()
    createStatement().use { s ->
        if (!enabled) s.executeUpdate("DELETE FROM mp3_pending WHERE automatic=1")
        s.executeQuery("SELECT book,chapter,revision,automatic FROM mp3_pending ORDER BY rowid")
            .use { rows ->
                while (rows.next()) items.put(
                    JSONObject()
                        .put("book", rows.getLong(1))
                        .put("chapter", rows.getInt(2))
                        .put("revision", rows.getString(3))
                        .put("automatic", rows.getBoolean(4))
                )
            }
    }
    return items
}

private fun Connection.activateCompressed(
    book: Long,
    chapter: Int,
    old: String,
    next: String,
    duration: Long,
): Int {
    val match = "book=?1 AND chapter=?2"
    fun edit(sql: String): Int =
        prepareStatement(sql).use {
            it.setLong(1, book)
            it.setInt(2, chapter)
            it.setString(3, old)
            it.setString(4, next)
            it.executeUpdate()
        }
    for (table in listOf("listening", "listen_history", "recording_scripts")) {
        edit(
            """UPDATE $table SET version=?4 WHERE $match AND version=?3 AND cue IN (
             SELECT cue FROM cue_recordings WHERE $match AND current=?3)"""
        )
    }
    val count = edit("UPDATE cue_recordings SET current=?4 WHERE $match AND current=?3")
    require(count > 0) { "录音已变化，已保留本章原音" }
    prepareStatement("INSERT OR REPLACE INTO recording_lengths(version,ms) VALUES(?,?)").use {
        it.setString(1, next)
        it.setLong(2, duration)
        it.executeUpdate()
    }
    return count
}

private fun Connection.releaseOriginal(version: String): Boolean {
    val keep =
        prepareStatement(
            """SELECT 1 FROM cue_recordings WHERE current=?1 OR previous=?1
               UNION ALL SELECT 1 FROM cue_audio_drafts WHERE source=?1 OR rendered=?1 LIMIT 1"""
        )
            .use {
                it.setString(1, version)
                it.executeQuery().use { r -> r.next() }
            }
    if (!keep) {
        for (query in
            listOf(
                "DELETE FROM recording_lengths WHERE version=?",
                "DELETE FROM mp3_copies WHERE wav=?",
            )) {
            prepareStatement(query).use {
                it.setString(1, version)
                it.executeUpdate()
            }
        }
    }
    return !keep
}

// Called only over the private shell bridge after decoding the persisted MP3s.
// manageAudio's transaction commits every line, script and position together.
private fun Connection.commitChapter(
    book: Long,
    chapter: Int,
    plan: JSONObject,
    p: JSONObject,
): JSONObject {
    val originals = plan.getJSONArray("items")
    val known =
        (0 until originals.length()).mapTo(mutableSetOf()) {
            originals.getJSONArray(it).getString(0)
        }
    val swaps = p.getJSONArray("changes")
    val mode = p.getString("mode")
    require(mode in setOf("keep", "defer", "switch") && swaps.length() <= known.size)
    val sources =
        (0 until swaps.length()).mapTo(mutableSetOf()) { swaps.getJSONArray(it).getString(0) }
    require(sources.size == swaps.length())
    for (i in 0 until swaps.length()) {
        val change = swaps.getJSONArray(i)
        val old = change.getString(0)
        val next = change.getString(1)
        require(
            old in known &&
                next !in sources &&
                recordingVersion.matches(next) &&
                change.getLong(2) in 0..86_400_000L
        ) {
            "本章压缩索引无效，已保留原音"
        }
        prepareStatement("INSERT OR REPLACE INTO mp3_copies(wav,mp3) VALUES(?,?)").use {
            it.setString(1, old)
            it.setString(2, next)
            it.executeUpdate()
        }
        if (mode == "switch") {
            prepareStatement(
                    "SELECT 1 FROM cue_recordings WHERE book=? AND chapter=? AND current=? AND previous=? LIMIT 1"
                )
                .use {
                    it.setLong(1, book)
                    it.setInt(2, chapter)
                    it.setString(3, old)
                    it.setString(4, next)
                    it.executeQuery().use { r -> require(!r.next()) { "压缩结果与上一版相同，已保留原音" } }
                }
        }
    }
    val remove = JSONArray()
    var changed = 0
    if (mode == "switch") {
        for (i in 0 until swaps.length()) {
            val change = swaps.getJSONArray(i)
            changed +=
                activateCompressed(
                    book,
                    chapter,
                    change.getString(0),
                    change.getString(1),
                    change.getLong(2),
                )
        }
        for (old in sources) if (releaseOriginal(old)) remove.put(old)
    }
    if (mode == "defer" && !swaps.isEmpty)
        queueCompression(book, chapter, plan.getString("revision"), p.optBoolean("automatic"))
    else dropPending(book, chapter)
    return JSONObject().put("changed", changed).put("remove", remove)
}

internal fun Connection.compression(p: JSONObject, book: Long?): JSONObject {
    compressionIndex()
    val chapter = if (p.isNull("chapter")) null else p.getInt("chapter")
    require(chapter == null || (book != null && chapter > 0))
    val operation = p.getString("operation")
    when (operation) {
        "copies" -> return JSONObject().put("copies", compressionCopies(book))
        "plan" -> return JSONObject().put("chapters", compressionPlan(book, chapter))
        "pending" ->
            return JSONObject().put("pending", pendingCompressions(p.getBoolean("enabled")))
    }
    require(book != null && chapter != null)
    if (operation == "enqueue") {
        // Avoid loading and hashing every script line for every individual take.
        val ready =
            prepareStatement(
                    """SELECT
             (SELECT count(*) FROM cue_recordings WHERE book=?1 AND chapter=?2)
             = (SELECT count(*) FROM cues WHERE book=?1 AND chapter=?2)
             AND NOT EXISTS(SELECT 1 FROM cue_delivery WHERE book=?1 AND chapter=?2 AND pending<>0)"""
                )
                .use {
                    it.setLong(1, book)
                    it.setInt(2, chapter)
                    it.executeQuery().use { r -> r.next() && r.getBoolean(1) }
                }
        if (!ready) {
            dropPending(book, chapter)
            return JSONObject().put("plan", JSONObject.NULL)
        }
    }
    val plan = compressionPlan(book, chapter).optJSONObject(0)
    if (operation == "enqueue") {
        if (plan != null) queueCompression(book, chapter, plan.getString("revision"), true)
        else dropPending(book, chapter)
        return JSONObject().put("plan", plan ?: JSONObject.NULL)
    }
    if (plan == null || plan.getString("revision") != p.getString("revision")) {
        if (operation == "resume") {
            dropPending(book, chapter, p.getString("revision"))
            return JSONObject()
        }
        throw IllegalArgumentException("本章录音已变化，已保留原音。请重新选择。")
    }
    return when (operation) {
        "resume" -> JSONObject().put("plan", plan)
        "commit" -> commitChapter(book, chapter, plan, p)
        else -> throw IllegalArgumentException("不支持的压缩操作")
    }
}
