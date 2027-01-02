package cn.tingmo.desktop

import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import org.json.JSONArray
import org.json.JSONObject

/** Private shell operations. The renderer never chooses a path, hash or replacement recording. */
internal fun Connection.manageAudio(params: JSONObject): JSONObject = transaction {
    val book = if (params.isNull("book")) null else params.getLong("book")
    require(book == null || book > 0) { "书籍编号无效" }
    val range =
        AudioRange(
            if (params.has("first")) params.getInt("first") else 1,
            if (params.has("last")) params.getInt("last") else Int.MAX_VALUE,
            params.optBoolean("older"),
        )
    require(range.first > 0 && range.last >= range.first) { "章节范围无效" }
    require(range == AudioRange() || book != null) { "请先选择书籍" }
    when (params.getString("action")) {
        "scan" -> audioInventory(book, range)
        "compression" ->
            compression(params, book).also {
                if (book != null && params.optBoolean("storage") && it.has("copies"))
                    it.put("storage", audioStorage(book))
            }
        "swap" -> swapRecording(book, params)
        "points" -> listeningPoints(requireNotNull(book), params.optBoolean("flags"))
        "removePoint" -> removePoint(requireNotNull(book), params)
        "clear" -> {
            require(book != null) { "一次只能清空一本书的录音" }
            require(audioRevision(book, range) == params.getString("revision")) { "本书录音已更新，请重新确认" }
            clearAudio(book, range)
        }
        else -> throw IllegalArgumentException("不支持的录音管理操作")
    }
}

private data class AudioRange(
    val first: Int = 1,
    val last: Int = Int.MAX_VALUE,
    val older: Boolean = false,
)

// Playback time counts every occurrence of a shared clip. Report one row per
// version so the shell can discount missing files without loading chapter text.
private fun Connection.audioStorage(book: Long): JSONObject {
    val durations = JSONArray()
    prepareStatement(
            """SELECT r.current,count(*),sum(l.ms),sum(CASE
                WHEN p.chapter IS NULL OR r.chapter>p.chapter
                    OR (r.chapter=p.chapter AND r.cue>p.cue) THEN l.ms
                WHEN r.chapter=p.chapter AND r.cue=p.cue THEN
                    CASE WHEN p.version IS NULL OR p.version=r.current THEN max(0,l.ms-p.ms)
                        ELSE l.ms END
                ELSE 0 END)
            FROM cue_recordings r LEFT JOIN recording_lengths l ON l.version=r.current
            LEFT JOIN listening p ON p.book=r.book
            LEFT JOIN cue_delivery d ON d.book=r.book AND d.chapter=r.chapter AND d.cue=r.cue
            WHERE r.book=? AND coalesce(d.pending,0)=0 GROUP BY r.current ORDER BY r.current"""
        )
        .use {
            it.setLong(1, book)
            it.executeQuery().use { row ->
                while (row.next()) {
                    val version = row.getString(1)
                    val count = row.getLong(2)
                    val total = row.getLong(3)
                    val unknown = if (row.wasNull()) count else 0L
                    durations.put(
                        JSONArray().put(version).put(total).put(row.getLong(4)).put(unknown)
                    )
                }
            }
        }
    val result = JSONObject().put("durations", durations)
    // Only list other volumes. Include their optional MP3 copies and old takes.
    prepareStatement(
            """SELECT r.current,r.previous,m.mp3 AS current_copy,n.mp3 AS previous_copy
            FROM book_details a JOIN book_details b ON b.series=a.series AND b.book<>a.book
            LEFT JOIN cue_recordings r ON r.book=b.book
            LEFT JOIN mp3_copies m ON m.wav=r.current
            LEFT JOIN mp3_copies n ON n.wav=r.previous
            WHERE a.book=? AND a.series<>''"""
        )
        .use {
            it.setLong(1, book)
            it.executeQuery().use { row ->
                val versions = linkedSetOf<String>()
                var series = false
                while (row.next()) {
                    series = true
                    for (i in 1..4) row.getString(i)?.let { v -> versions += v }
                }
                if (series) result.put("siblings", JSONArray(versions))
            }
        }
    return result
}

// Only the chosen book's rows participate in a clear request. Bind the confirmation
// to these exact cue identities and versions, including a changed previous take.
private fun Connection.audioRevision(book: Long, range: AudioRange): String {
    val hash = MessageDigest.getInstance("SHA-256")
    hash.update("$book/$range\n".toByteArray())
    prepareStatement(
            """SELECT chapter,cue,current,previous FROM cue_recordings
            WHERE book=? AND chapter BETWEEN ? AND ? ORDER BY chapter,cue"""
        )
        .use {
            it.setLong(1, book)
            it.setInt(2, range.first)
            it.setInt(3, range.last)
            it.executeQuery().use { row ->
                while (row.next()) {
                    val key = (1..4).joinToString("/") { i -> row.getString(i).orEmpty() }
                    hash.update((key + "\n").toByteArray())
                }
            }
        }
    return HexFormat.of().formatHex(hash.digest())
}

internal fun Connection.removalAudio(books: List<Long>): JSONObject =
    audioInventory(null, AudioRange(), books)

private fun Connection.audioInventory(
    book: Long?,
    range: AudioRange,
    books: List<Long>? = null,
): JSONObject {
    val entries = JSONArray()
    val result = JSONObject().put("entries", entries)
    if (book != null) {
        prepareStatement("SELECT title FROM books WHERE id=?").use {
            it.setLong(1, book)
            it.executeQuery().use { row ->
                require(row.next()) { "书籍不存在" }
                result.put("title", row.getString(1))
            }
        }
        result.put("revision", audioRevision(book, range))
    }
    // One entry per content hash, including hidden books and the previous version
    // of every cue. A version still used outside the selection can never be freed.
    // The shelf operation validates positive Long IDs. Treat the entire selection as
    // one scope so a recording shared only within it can be reclaimed exactly once.
    val selected = if (books == null) "book=?1" else "book IN (${books.joinToString()})"
    prepareStatement(
            """WITH scope AS (
                SELECT current,previous,CASE WHEN ?1=0 OR ($selected AND chapter BETWEEN ?2 AND ?3) THEN 1 ELSE 0 END AS chosen
                FROM cue_recordings
            ), refs(version,active,older,other) AS (
                SELECT current,chosen*(1-?4),0,1-chosen*(1-?4) FROM scope
                UNION ALL SELECT previous,0,chosen,1-chosen FROM scope WHERE previous IS NOT NULL
                UNION ALL SELECT source,0,0,1 FROM cue_audio_drafts
                UNION ALL SELECT rendered,0,0,1 FROM cue_audio_drafts
            )
            SELECT r.version,sum(active),sum(older),sum(other),l.ms
            FROM refs r LEFT JOIN recording_lengths l ON r.version=l.version
            GROUP BY r.version ORDER BY r.version"""
        )
        .use {
            it.setLong(1, books?.first() ?: book ?: 0L)
            it.setInt(2, range.first)
            it.setInt(3, range.last)
            it.setInt(4, if (range.older) 1 else 0)
            it.executeQuery().use { row ->
                while (row.next()) {
                    val version = row.getString(1)
                    require(recordingVersion.matches(version)) { "录音索引异常，已停止管理" }
                    val ms = row.getLong(5)
                    val duration = if (row.wasNull()) JSONObject.NULL else ms
                    entries.put(
                        JSONArray()
                            .put(version)
                            .put(row.getLong(2))
                            .put(row.getLong(3))
                            .put(row.getLong(4))
                            .put(duration)
                    )
                }
            }
        }
    if (hasCompressionIndex()) result.put("copies", compressionCopies())
    return result
}

private fun Connection.swapRecording(book: Long?, params: JSONObject): JSONObject {
    val old = params.getString("old")
    val next = params.getString("next")
    val count = params.getInt("count")
    val duration = params.getLong("durationMs")
    require(
        recordingVersion.matches(old) &&
            recordingVersion.matches(next) &&
            old != next &&
            count > 0 &&
            duration in 0..86_400_000L
    ) {
        "压缩录音信息无效"
    }
    createStatement().use {
        it.execute("CREATE INDEX IF NOT EXISTS recording_current ON cue_recordings(current)")
        it.execute("CREATE INDEX IF NOT EXISTS recording_previous ON cue_recordings(previous)")
    }
    // Do not create a duplicate current/previous pair, touch another book, or discard
    // even a single reference to a previous take. Recheck inside the write transaction.
    val hasOtherReferences =
        prepareStatement(
                """SELECT 1 FROM cue_recordings
                WHERE previous=?1 OR (current=?1 AND (previous=?2 OR (?3<>0 AND book<>?3)))
                UNION ALL SELECT 1 FROM cue_audio_drafts WHERE source=?1 OR rendered=?1 LIMIT 1"""
            )
            .use {
                it.setString(1, old)
                it.setString(2, next)
                it.setLong(3, book ?: 0L)
                it.executeQuery().use { row -> row.next() }
            }
    if (hasOtherReferences) return JSONObject().put("changed", 0)
    for (table in listOf("listening", "listen_history")) {
        prepareStatement(
                """UPDATE $table SET version=? WHERE version=? AND EXISTS (
                SELECT 1 FROM cue_recordings c WHERE c.book=$table.book AND c.chapter=$table.chapter
                AND c.cue=$table.cue AND c.current=$table.version)"""
            )
            .use {
                it.setString(1, next)
                it.setString(2, old)
                it.executeUpdate()
            }
    }
    prepareStatement("UPDATE recording_scripts SET version=? WHERE version=?").use {
        it.setString(1, next)
        it.setString(2, old)
        it.executeUpdate()
    }
    prepareStatement("UPDATE cue_recordings SET current=? WHERE current=?").use {
        it.setString(1, next)
        it.setString(2, old)
        require(it.executeUpdate() == count) { "录音版本已变化，原音已保留" }
    }
    prepareStatement("INSERT OR REPLACE INTO recording_lengths(version,ms) VALUES(?,?)").use {
        it.setString(1, next)
        it.setLong(2, duration)
        it.executeUpdate()
    }
    prepareStatement("DELETE FROM recording_lengths WHERE version=?").use {
        it.setString(1, old)
        it.executeUpdate()
    }
    return JSONObject().put("changed", count)
}

private fun Connection.clearAudio(book: Long, range: AudioRange): JSONObject {
    val selected = "book=?1 AND chapter BETWEEN ?2 AND ?3"
    fun change(sql: String): Int =
        prepareStatement(sql).use {
            it.setLong(1, book)
            it.setInt(2, range.first)
            it.setInt(3, range.last)
            it.executeUpdate()
        }
    // Only remove durations that lose their last reference across the whole library.
    val current = if (range.older) "0" else selected
    change(
        """DELETE FROM recording_lengths WHERE version IN (
            SELECT current FROM cue_recordings WHERE $current UNION
            SELECT previous FROM cue_recordings WHERE $selected AND previous IS NOT NULL
        ) AND version NOT IN (
            SELECT current FROM cue_recordings WHERE NOT ($current) UNION
            SELECT previous FROM cue_recordings WHERE NOT ($selected) AND previous IS NOT NULL
            UNION SELECT source FROM cue_audio_drafts UNION SELECT rendered FROM cue_audio_drafts
        )"""
    )
    val changed =
        if (range.older) {
            change(
                """DELETE FROM recording_scripts WHERE $selected AND EXISTS(
            SELECT 1 FROM cue_recordings r WHERE r.book=recording_scripts.book
            AND r.chapter=recording_scripts.chapter AND r.cue=recording_scripts.cue
            AND r.previous=recording_scripts.version AND r.previous<>r.current)"""
            )
            change(
                "UPDATE cue_recordings SET previous=NULL WHERE $selected AND previous IS NOT NULL"
            )
        } else {
            for (table in listOf("listening", "listen_history")) change(
                "UPDATE $table SET version=NULL,ms=0 WHERE $selected"
            )
            change("DELETE FROM recording_scripts WHERE $selected")
            change("DELETE FROM cue_recordings WHERE $selected")
        }
    return JSONObject().put("changed", changed)
}

private fun Connection.listeningPoints(book: Long, flags: Boolean): JSONObject {
    val table = if (flags) "cue_flags" else "listen_history"
    val fields = if (flags) "0,0,0,NULL,p.note" else "p.seq,p.ms,p.offset,p.version,''"
    val order = if (flags) "p.updated DESC,p.chapter,p.cue" else "p.seq DESC LIMIT 30"
    val points = JSONArray()
    prepareStatement(
            """SELECT p.chapter,p.cue,p.updated,$fields,c.start,c.end,h.body
        FROM $table p JOIN cues c ON p.book=c.book AND p.chapter=c.chapter AND p.cue=c.id
        JOIN chapters h ON c.book=h.book AND c.chapter=h.num WHERE p.book=? ORDER BY $order"""
        )
        .use {
            it.setLong(1, book)
            it.executeQuery().use { row ->
                while (row.next()) {
                    val body = row.getString(11)
                    val start = validOffset(body, row.getInt(9))
                    val end =
                        validOffset(body, minOf(row.getInt(10), start + 120)).coerceAtLeast(start)
                    points.put(
                        JSONObject()
                            .put("book", book)
                            .put("chapter", row.getInt(1))
                            .put("id", row.getInt(2))
                            .put("updated", row.getLong(3))
                            .put("seq", row.getLong(4))
                            .put("ms", row.getLong(5))
                            .put("offset", if (flags) start else row.getInt(6))
                            .put("version", row.getString(7) ?: JSONObject.NULL)
                            .put("note", row.getString(8))
                            .put("text", body.substring(start, end))
                    )
                }
            }
        }
    return JSONObject().put("points", points)
}

private fun Connection.removePoint(book: Long, params: JSONObject): JSONObject {
    val seq = params.getLong("seq")
    require(seq > 0) { "收听记录无效" }
    val comparison = if (params.optBoolean("all")) "<=" else "="
    return prepareStatement("DELETE FROM listen_history WHERE book=? AND seq $comparison ?").use {
        it.setLong(1, book)
        it.setLong(2, seq)
        JSONObject().put("changed", it.executeUpdate())
    }
}
