package cn.tingmo.desktop

import cn.tingmo.app.BookArt
import java.sql.Connection
import java.util.zip.ZipFile
import org.json.JSONArray
import org.json.JSONObject

private const val MIB = 1024 * 1024
private const val MAX_RASTER = 4 * MIB

/** Optional schema-2 tables. A chapter never contains active markup or a path to an image. */
internal class ChapterArt(private val db: Connection) {
    init {
        db.transaction {
            db.createStatement().use {
                it.execute(
                    """CREATE TABLE IF NOT EXISTS chapter_art(
                        book INTEGER NOT NULL, chapter INTEGER NOT NULL, seq INTEGER NOT NULL,
                        anchor INTEGER NOT NULL, width INTEGER NOT NULL,
                        kind TEXT NOT NULL CHECK(kind IN ('image','note','silent')),
                        target INTEGER NOT NULL, label TEXT NOT NULL, plate INTEGER NOT NULL,
                        PRIMARY KEY(book,chapter,seq),
                        FOREIGN KEY(book,chapter) REFERENCES chapters(book,num) ON DELETE CASCADE)"""
                )
                it.execute(
                    """CREATE TABLE IF NOT EXISTS inline_images(
                        book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
                        id INTEGER NOT NULL, image BLOB NOT NULL, w INTEGER NOT NULL,
                        h INTEGER NOT NULL, PRIMARY KEY(book,id))"""
                )
                it.execute(
                    """CREATE TABLE IF NOT EXISTS inline_notes(
                        book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
                        id INTEGER NOT NULL, note TEXT NOT NULL, PRIMARY KEY(book,id))"""
                )
            }
        }
    }

    /** Run inside saveInput's transaction, while the importer's private archive is still alive. */
    fun store(book: Long, art: BookArt?) {
        if (art == null || art.chapters.isEmpty()) return
        // The same text can be imported later with illustrations or newly resolved notes.
        // Match the prior marks by source position, preserving repeated plates at one offset.
        data class Key(val chapter: Int, val anchor: Int, val width: Int, val kind: String)
        val prior = mutableMapOf<Key, Int>()
        val next = mutableMapOf<Int, Int>()
        db.prepareStatement("SELECT chapter,seq,anchor,width,kind FROM chapter_art WHERE book=?")
            .use {
                it.setLong(1, book)
                it.executeQuery().use { row ->
                    while (row.next()) {
                        val n = row.getInt(1)
                        val key = Key(n, row.getInt(3), row.getInt(4), row.getString(5))
                        prior[key] = prior.getOrDefault(key, 0) + 1
                        next[n] = maxOf(next.getOrDefault(n, 0), row.getInt(2) + 1)
                    }
                }
            }
        val source = ArtSource(art, db, book)
        source.use {
            db.prepareStatement(
                    """INSERT INTO chapter_art(book,chapter,seq,anchor,width,kind,target,label,plate)
                        VALUES(?,?,?,?,?,?,?,?,?)"""
                )
                .use { insert ->
                    insert.setLong(1, book)
                    for ((chapter, marks) in art.chapters) {
                        insert.setInt(2, chapter)
                        var images = 0
                        var seq = next.getOrDefault(chapter, 0)
                        for (mark in marks) {
                            if (mark.kind == "image" && ++images > 1024) continue
                            val key = Key(chapter, mark.anchor, mark.width, mark.kind)
                            val count = prior.getOrDefault(key, 0)
                            if (count > 0) {
                                prior[key] = count - 1
                                continue
                            }
                            val id =
                                when (mark.kind) {
                                    "image" -> source.image(mark.target) ?: continue
                                    "note" -> source.note(mark.target)
                                    "silent" -> 0
                                    else -> continue
                                }
                            val kind = if (id == 0) "silent" else mark.kind
                            insert.setInt(3, seq++)
                            insert.setInt(4, mark.anchor)
                            insert.setInt(5, mark.width)
                            insert.setString(6, kind)
                            insert.setInt(7, id)
                            insert.setString(8, mark.label.take(validOffset(mark.label, 120)))
                            insert.setBoolean(9, mark.plate)
                            insert.executeUpdate()
                        }
                    }
                }
        }
    }

    /** Only compact placement data crosses the bridge at chapter open. */
    fun marks(book: Long, chapter: Int): JSONArray {
        val result = JSONArray()
        db.prepareStatement(
                """SELECT a.kind,a.anchor,a.width,a.target,substr(a.label,1,120),a.plate,i.w,i.h
                   FROM chapter_art a LEFT JOIN inline_images i
                   ON a.kind='image' AND i.book=a.book AND i.id=a.target
                   WHERE a.book=? AND a.chapter=? AND a.kind IN ('image','note')
                   ORDER BY a.seq LIMIT 10000"""
            )
            .use {
                it.setLong(1, book)
                it.setInt(2, chapter)
                it.executeQuery().use { row ->
                    while (row.next()) {
                        val mark =
                            JSONObject()
                                .put("kind", row.getString(1))
                                .put("anchor", row.getInt(2))
                                .put("width", row.getInt(3))
                                .put("id", row.getInt(4))
                        if (row.getString(1) == "image") {
                            mark
                                .put("label", row.getString(5))
                                .put("plate", row.getBoolean(6))
                                .put("w", row.getInt(7))
                                .put("h", row.getInt(8))
                        }
                        result.put(mark)
                    }
                }
            }
        return result
    }

    fun image(book: Long, id: Int): ByteArray? =
        db.prepareStatement(
                """SELECT image FROM inline_images WHERE book=? AND id=?
                   AND length(image) BETWEEN 4 AND ? AND substr(image,1,2)=x'FFD8'"""
            )
            .use {
                it.setLong(1, book)
                it.setInt(2, id)
                it.setInt(3, MAX_RASTER)
                it.executeQuery().use { row -> if (row.next()) row.getBytes(1) else null }
            }

    fun note(book: Long, id: Int): String? =
        db.prepareStatement("SELECT substr(note,1,3000) FROM inline_notes WHERE book=? AND id=?")
            .use {
                it.setLong(1, book)
                it.setInt(2, id)
                it.executeQuery().use { row -> if (row.next()) row.getString(1) else null }
            }

    /** Mask only the speech draft. Search, reading, bookmarks and all offsets use the source. */
    fun withoutNotes(book: Long, chapter: Int, body: String): String {
        var masked: CharArray? = null
        var cursor = 0
        db.prepareStatement(
                """SELECT anchor,width FROM chapter_art WHERE book=? AND chapter=?
                   AND kind IN ('note','silent') ORDER BY anchor"""
            )
            .use {
                it.setLong(1, book)
                it.setInt(2, chapter)
                it.executeQuery().use { row ->
                    while (row.next()) {
                        val start = row.getInt(1)
                        val width = row.getInt(2)
                        if (start !in body.indices || width !in 1..body.length - start) continue
                        val end = start + width
                        if (validOffset(body, start) != start || validOffset(body, end) != end)
                            continue
                        val chars = masked ?: body.toCharArray().also { masked = it }
                        for (i in maxOf(cursor, start) until end) {
                            if (chars[i] != '\n') chars[i] = ' '
                        }
                        cursor = maxOf(cursor, end)
                    }
                }
            }
        return masked?.concatToString() ?: body
    }
}

/** Deduplicate within the imported book. Archive names are lookup keys, never filesystem paths. */
private class ArtSource(
    private val art: BookArt,
    private val db: Connection,
    private val book: Long,
) : AutoCloseable {
    private val resolved = mutableMapOf<String, Int?>()
    private val notes = mutableMapOf<String, Int>()
    private var inputBudget = 96 * MIB
    private var imageBudget = 96 * MIB
    private var pixelBudget = 420_000_000
    private var textBudget = 12 * MIB
    private var imageId = 0
    private var noteId = 0

    init {
        db.prepareStatement("SELECT max(id),sum(length(image)) FROM inline_images WHERE book=?")
            .use {
                it.setLong(1, book)
                it.executeQuery().use { row ->
                    row.next()
                    imageId = row.getInt(1)
                    imageBudget -= row.getInt(2)
                }
            }
        db.prepareStatement("SELECT max(id),sum(length(note)) FROM inline_notes WHERE book=?").use {
            it.setLong(1, book)
            it.executeQuery().use { row ->
                row.next()
                noteId = row.getInt(1)
                textBudget -= row.getInt(2)
            }
        }
    }

    private val zip = if (art.embedded == null) ZipFile(art.file) else null

    override fun close() {
        zip?.close()
    }

    fun image(name: String): Int? {
        if (name in resolved) return resolved[name]
        if (resolved.size >= 2048 || imageBudget <= 0 || inputBudget <= 0) return null
        resolved[name] = null
        val bytes = art.embedded?.get(name)
        val entry = zip?.getEntry(name)
        val size = bytes?.size?.toLong() ?: entry?.size ?: return null
        if (size !in 1L..minOf(12 * MIB, inputBudget).toLong()) return null
        inputBudget -= size.toInt()
        val raster =
            try {
                val input = bytes?.inputStream() ?: checkNotNull(zip).getInputStream(entry)
                input.use {
                    BookImages.illustration(it, size.toInt()) { pixels ->
                        require(pixels <= pixelBudget)
                        pixelBudget -= pixels
                    }
                }
            } catch (_: Exception) {
                // Broken artwork must not prevent import of a readable chapter.
                return null
            }
        if (raster.bytes.size > minOf(MAX_RASTER, imageBudget)) return null
        imageBudget -= raster.bytes.size
        val id = ++imageId
        db.prepareStatement("INSERT INTO inline_images(book,id,image,w,h) VALUES(?,?,?,?,?)").use {
            it.setLong(1, book)
            it.setInt(2, id)
            it.setBytes(3, raster.bytes)
            it.setInt(4, raster.width)
            it.setInt(5, raster.height)
            it.executeUpdate()
        }
        resolved[name] = id
        return id
    }

    fun note(text: String): Int {
        notes[text]?.let {
            return it
        }
        if (text.isBlank() || text.length > textBudget) return 0
        val id = ++noteId
        val body = text.take(validOffset(text, 3000))
        textBudget -= body.length
        db.prepareStatement("INSERT INTO inline_notes(book,id,note) VALUES(?,?,?)").use {
            it.setLong(1, book)
            it.setInt(2, id)
            it.setString(3, body)
            it.executeUpdate()
        }
        notes[text] = id
        return id
    }
}
