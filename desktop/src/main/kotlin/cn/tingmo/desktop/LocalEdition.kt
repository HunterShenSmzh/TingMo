package cn.tingmo.desktop

import cn.tingmo.app.BookInput
import cn.tingmo.app.MAX_BOOK_BYTES
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import org.json.JSONArray
import org.json.JSONObject

private data class ChapterKey(val title: String, val digest: String)

private fun MessageDigest.finish() = HexFormat.of().formatHex(digest())

private fun chapterKey(title: String, body: String): ChapterKey {
    val hash = MessageDigest.getInstance("SHA-256")
    hash.update(body.toByteArray())
    return ChapterKey(title, hash.finish())
}

/**
 * Replacements may supply new chapters and headings. Never map an old paragraph to different text.
 * Chapter titles can legitimately repeat. Only identical text can carry a script or take. For
 * identical bodies, the complete heading must be unique too. Leave untouched repeated pages in
 * place, but never infer the identity of a moved duplicate by its ordinal.
 */
private fun matching(old: List<ChapterKey>, incoming: List<ChapterKey>): IntArray? {
    if (old.size > incoming.size) return null
    val bodies = incoming.indices.groupBy { incoming[it].digest }
    val same = incoming.indices.groupBy { incoming[it] }
    val original = old.indices.groupBy { old[it] }
    val stationary =
        original.filter { (key, positions) -> positions.size > 1 && same[key] == positions }.keys
    val moves = IntArray(old.size)
    val used = BooleanArray(incoming.size)
    for ((i, key) in old.withIndex()) {
        val matches = bodies[key.digest] ?: return null
        val index =
            matches.singleOrNull()
                ?: same[key]?.singleOrNull()
                ?: if (key in stationary) i else return null
        if (used[index]) return null
        used[index] = true
        moves[i] = index + 1
    }
    return moves
}

internal fun localEdition(
    db: Connection,
    dir: File,
    journal: BookJournal,
    art: ChapterArt,
    params: JSONObject,
): JSONObject {
    val book = params.getLong("book")
    val file = File(params.getString("path"))
    val encoding = params.optString("encoding", "自动")
    require(encoding in textEncodings) {
        "不支持的文本编码"
    }
    require(
        Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1..MAX_BOOK_BYTES
    ) {
        "请选择 64 MiB 以内的本地书籍"
    }
    val temp = Files.createTempFile(dir.toPath(), "revision-", ".tmp")
    try {
        val source = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            Files.newOutputStream(temp).use { output ->
                val buffer = ByteArray(16384)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= MAX_BOOK_BYTES) { "文件超过 64 MiB" }
                    source.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
            }
        }
        val parsed = parseBook(temp.toFile(), file.name, encoding)
        return compareEdition(db, journal, art, book, parsed, source.finish(), params)
    } finally {
        Files.deleteIfExists(temp)
    }
}

private fun compareEdition(
    db: Connection,
    journal: BookJournal,
    art: ChapterArt,
    book: Long,
    parsed: BookInput,
    source: String,
    params: JSONObject,
): JSONObject {
    val prior =
        db.prepareStatement("SELECT fingerprint FROM books WHERE id=?").use {
            it.setLong(1, book)
            it.executeQuery().use { row ->
                require(row.next()) { "书籍不存在" }
                row.getString(1)
            }
        }
    val old =
        db.prepareStatement("SELECT title,body FROM chapters WHERE book=? ORDER BY num").use {
            it.setLong(1, book)
            it.executeQuery().use { row ->
                buildList {
                    while (row.next()) add(chapterKey(row.getString(1), row.getString(2)))
                }
            }
        }
    val incoming = mutableListOf<ChapterKey>()
    // Match Library.saveInput's identity, keeping only chapter digests, not an entire large TXT.
    val digest = MessageDigest.getInstance("SHA-256")
    parsed.forEachPart { part ->
        incoming += chapterKey(part.name, part.body)
        for (value in listOf(part.name, part.body)) {
            val bytes = value.toByteArray()
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
    }
    val identity = digest.finish()
    val revision = "$source:$identity:$prior"
    val equivalent =
        db.prepareStatement("SELECT id FROM books WHERE fingerprint=?").use {
            it.setString(1, identity)
            it.executeQuery().use { row -> if (row.next()) row.getLong(1) else null }
        }
    val moves = matching(old, incoming)
    val reason =
        when {
            prior.startsWith("source-") -> "网络追更书籍需保留书源关联，可将本地版另存。"
            equivalent != null && equivalent != book -> "此版本已在书架中，已保留两本书的独立记录。"
            incoming.size < old.size -> "新文件缺少旧章节，不能覆盖原书。"
            moves == null -> "原有正文发生变化，或存在无法唯一识别的重复章节。已保留原书及记录。"
            else -> ""
        }
    val changedTitles =
        if (moves == null) 0
        else old.indices.count { old[it].title != incoming[moves[it] - 1].title }
    val linked = moves?.toSet().orEmpty()
    val displaced = moves != null && moves.indices.drop(1).any { moves[it] < moves[it - 1] }
    val items = JSONArray()
    for ((index, key) in incoming.withIndex()) {
        if (items.length() >= 8) break
        if (index + 1 !in linked) items.put("${index+1} · ${key.title}")
    }
    if (displaced) {
        for (i in moves.indices) {
            if (items.length() >= 8) break
            if (moves[i] != i + 1) items.put("${i + 1} → ${moves[i]} · ${old[i].title}")
        }
    }
    if (params.getString("action") == "inspect") {
        return JSONObject()
            .put("title", parsed.title)
            .put("format", parsed.format)
            .put("revision", revision)
            .put("before", old.size)
            .put("after", incoming.size)
            .put("reason", reason)
            .put("retitled", changedTitles)
            .put("displaced", displaced)
            .put("preview", items)
            .put("reorders", moves != null && moves.indices.any { moves[it] != it + 1 })
            .put("equivalent", equivalent ?: JSONObject.NULL)
    }
    require(params.optString("revision") == revision) { "文件或书架已变化，请重新比较。" }
    val copy = params.getString("action") == "copy"
    if (copy && equivalent != null) return JSONObject().put("id", equivalent).put("changed", false)
    require(copy || reason.isEmpty()) { reason }
    return db.transaction {
        val id =
            if (copy) db.newEdition(journal, parsed.title, parsed.author, parsed.format, identity)
            else book
        if (!copy) {
            db.disqualifyOriginal(id)
            db.moveChapters(id, checkNotNull(moves))
            db.prepareStatement("UPDATE books SET fingerprint=?,format=? WHERE id=?").use {
                it.setString(1, identity)
                it.setString(2, parsed.format)
                it.setLong(3, id)
                it.executeUpdate()
            }
        }
        var number = 0
        db.prepareStatement("UPDATE chapters SET title=? WHERE book=? AND num=?").use { update ->
            parsed.forEachPart { part ->
                number++
                if (copy || number !in linked) db.addChapter(id, number, part)
                else if (changedTitles > 0) {
                    update.setString(1, part.name)
                    update.setLong(2, id)
                    update.setInt(3, number)
                    update.executeUpdate()
                }
            }
        }
        if (!copy) {
            db.prepareStatement("DELETE FROM text_sources WHERE book=?").use {
                it.setLong(1, id)
                it.executeUpdate()
            }
        }
        db.storeSource(id, parsed)
        art.store(id, parsed.art)
        parsed.art?.let { sourceArt ->
            val cover = BookImages.original(sourceArt.file, sourceArt)
            if (cover != null)
                db.prepareStatement(
                        "INSERT OR IGNORE INTO book_images(book,slot,image) VALUES(?,'original',?)"
                    )
                    .use {
                        it.setLong(1, id)
                        it.setBytes(2, cover)
                        it.executeUpdate()
                    }
        }
        JSONObject()
            .put("id", id)
            .put("changed", true)
            .put("added", if (copy) number else number - old.size)
    }
}
