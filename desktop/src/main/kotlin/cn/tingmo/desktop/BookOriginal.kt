package cn.tingmo.desktop

import java.io.File
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import org.json.JSONArray
import org.json.JSONObject

// Rowids would otherwise be reused when the last book is removed. An old queued job or
// device-local preference could then attach to a completely unrelated book.
internal const val INSERT_BOOK_SQL =
    """INSERT INTO books(id,title,format,fingerprint)
       VALUES(1+max(
           coalesce((SELECT max(id) FROM books),0),
           coalesce((SELECT CAST(data AS INTEGER) FROM desktop_state WHERE name='removed-max-book'),0)
       ),?,?,?)"""

internal data class OriginalProof(
    val path: String,
    val stamp: String,
    val hash: String,
    val encoding: String,
)

private val documentTypes =
    setOf("txt", "epub", "docx", "mobi", "azw3", "umd", "fb2", "html", "htm", "xhtml")

private val fileStamp = Regex("[0-9]{1,40}(:-?[0-9]{1,40}){5}")

/** The shell observes file identity. Hash exactly the snapshot parsed by the importer. */
internal fun originalProof(
    source: File,
    snapshot: File,
    stamp: String,
    encoding: String = "自动",
): OriginalProof? {
    if (
        !fileStamp.matches(stamp) ||
            !source.isAbsolute ||
            source.extension.lowercase() !in documentTypes
    )
        return null
    if (stamp.split(':')[2].toLongOrNull() != snapshot.length()) return null
    val digest = MessageDigest.getInstance("SHA-256")
    snapshot.inputStream().buffered().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return OriginalProof(source.path, stamp, HexFormat.of().formatHex(digest.digest()), encoding)
}

/** Device-local only. Backup/restore must never grant authority over a native path. */
internal fun Connection.originalTable() {
    createStatement().use {
        it.execute(
            """CREATE TABLE IF NOT EXISTS shelf_original(
               book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
               path TEXT NOT NULL,stamp TEXT NOT NULL,hash TEXT NOT NULL,
               fingerprint TEXT NOT NULL,ambiguous INTEGER NOT NULL DEFAULT 0,
               PRIMARY KEY(book,path))"""
        )
        it.execute(
            "CREATE INDEX IF NOT EXISTS original_path ON shelf_original(path COLLATE NOCASE)"
        )
        it.execute("CREATE INDEX IF NOT EXISTS original_stamp ON shelf_original(stamp)")
    }
}

internal fun Connection.disqualifyOriginal(book: Long) {
    prepareStatement("UPDATE shelf_original SET ambiguous=1 WHERE book=?").use {
        it.setLong(1, book)
        it.executeUpdate()
    }
}

/**
 * Run inside the import transaction, including duplicates. A legacy, pasted, updated or
 * archive-derived title never gains deletion rights by being imported again. Retain conflicting
 * path records so a later import of a different encoding cannot become the sole apparent owner.
 */
internal fun Connection.recordOriginal(
    book: Long,
    fingerprint: String,
    proof: OriginalProof?,
    fresh: Boolean,
) {
    if (proof == null) {
        if (!fresh) disqualifyOriginal(book)
        return
    }
    if (!fresh) {
        val exact =
            prepareStatement(
                    """SELECT 1 FROM shelf_original
                       WHERE book=? AND path=? AND stamp=? AND hash=? AND fingerprint=?"""
                )
                .use {
                    it.setLong(1, book)
                    it.setString(2, proof.path)
                    it.setString(3, proof.stamp)
                    it.setString(4, proof.hash)
                    it.setString(5, fingerprint)
                    it.executeQuery().use { rows -> rows.next() }
                }
        if (exact) return
        disqualifyOriginal(book)
    }
    val conflict =
        prepareStatement(
                """UPDATE shelf_original SET ambiguous=1
                   WHERE path=? COLLATE NOCASE OR stamp=?"""
            )
            .use {
                it.setString(1, proof.path)
                it.setString(2, proof.stamp)
                it.executeUpdate() > 0
            }
    prepareStatement(
            """INSERT OR IGNORE INTO shelf_original(book,path,stamp,hash,fingerprint,ambiguous)
               VALUES(?,?,?,?,?,?)"""
        )
        .use {
            it.setLong(1, book)
            it.setString(2, proof.path)
            it.setString(3, proof.stamp)
            it.setString(4, proof.hash)
            it.setString(5, fingerprint)
            it.setBoolean(6, !fresh || conflict)
            it.executeUpdate()
        }
    if (fresh && !conflict)
        prepareStatement("INSERT OR REPLACE INTO desktop_state(name,data) VALUES(?,?)").use {
            it.setString(1, "scan-codec-" + book)
            it.setString(2, proof.encoding)
            it.executeUpdate()
        }
}

/**
 * A user-initiated directory rescan may skip parsing only when the shell also validates the bytes.
 * Never skip archives, updated editions, different codecs or ambiguous matches.
 */
private fun Connection.scanMatch(params: JSONObject): JSONObject {
    val result = JSONObject()
    prepareStatement(
            """SELECT b.id,o.hash FROM shelf_original o
           JOIN books b ON b.id=o.book AND b.fingerprint=o.fingerprint
           JOIN desktop_state d ON d.name='scan-codec-'||b.id
           WHERE o.ambiguous=0 AND o.path=? AND o.stamp=? AND d.data=?"""
        )
        .use {
            it.setString(1, params.getString("path"))
            it.setString(2, params.getString("stamp"))
            it.setString(3, params.getString("encoding"))
            it.executeQuery().use { row ->
                if (row.next()) {
                    result.put("id", row.getLong(1)).put("hash", row.getString(2))
                    if (row.next()) return JSONObject()
                }
            }
        }
    return result
}

private fun Connection.inspectOriginals(ids: List<Long>): JSONObject {
    val items = JSONArray()
    val revision = MessageDigest.getInstance("SHA-256")
    prepareStatement(
            """SELECT b.title,b.fingerprint,o.path,o.stamp,o.hash
               FROM books b LEFT JOIN shelf_original o
               ON o.book=b.id AND o.ambiguous=0 AND o.fingerprint=b.fingerprint
               AND NOT EXISTS(SELECT 1 FROM shelf_original x
                   WHERE x.book=o.book AND x.path<>o.path)
               AND NOT EXISTS(SELECT 1 FROM shelf_original x
                   WHERE x.book<>o.book AND (x.path=o.path COLLATE NOCASE OR x.stamp=o.stamp))
               WHERE b.id=?"""
        )
        .use { statement ->
            for (id in ids) {
                statement.setLong(1, id)
                statement.executeQuery().use { row ->
                    require(row.next()) { "书架已变化，请重新选择" }
                    val item = JSONObject().put("id", id).put("title", row.getString(1))
                    if (row.getString(3) != null)
                        item
                            .put("path", row.getString(3))
                            .put("stamp", row.getString(4))
                            .put("hash", row.getString(5))
                    items.put(item)
                    val values = JSONArray().put(id)
                    for (i in 1..5) values.put(row.getString(i) ?: "")
                    revision.update(values.toString().toByteArray(Charsets.UTF_8))
                }
            }
        }
    return JSONObject()
        .put("items", items)
        .put("revision", HexFormat.of().formatHex(revision.digest()))
}

/** Private shell bridge. Delete only the library copies. The original documents stay untouched. */
internal fun Connection.bookOriginals(params: JSONObject): JSONObject = transaction {
    if (params.getString("action") == "match") return@transaction scanMatch(params)
    val books = params.getJSONArray("books")
    require(books.length() in 1..5000) { "请每次选择 1 至 5000 本书" }
    val ids = List(books.length()) { books.getLong(it) }
    require(ids.all { it > 0 } && ids.distinct().size == ids.size) { "请重新选择书籍" }
    val state = inspectOriginals(ids)
    val audio = if (params.optBoolean("includeAudio")) removalAudio(ids) else null
    when (params.getString("action")) {
        "inspect" -> state.put("audio", audio)
        "remove" -> {
            require(params.getString("revision") == state.getString("revision")) {
                "书籍或原文件记录已变化，请重新确认"
            }
            prepareStatement(
                    """INSERT INTO desktop_state(name,data) VALUES('removed-max-book',?)
                       ON CONFLICT(name) DO UPDATE SET data=max(CAST(data AS INTEGER),CAST(excluded.data AS INTEGER))"""
                )
                .use {
                    it.setLong(1, ids.max())
                    it.executeUpdate()
                }
            prepareStatement("DELETE FROM books WHERE id=?").use { drop ->
                prepareStatement("DELETE FROM desktop_state WHERE name IN (?,?)").use { clean ->
                    for (id in ids) {
                        drop.setLong(1, id)
                        check(drop.executeUpdate() == 1)
                        clean.setString(1, "text-filters-" + id)
                        clean.setString(2, "scan-codec-" + id)
                        clean.executeUpdate()
                    }
                }
            }
            JSONObject().put("removed", ids.size).put("audio", audio)
        }
        else -> throw IllegalArgumentException("无效的书架操作")
    }
}
