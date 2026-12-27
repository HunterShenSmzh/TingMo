package cn.tingmo.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

fun createArtTables(db: SQLiteDatabase) {
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS book_art(book INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,cover TEXT NOT NULL)"
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS chapter_art(ch INTEGER REFERENCES chapters(id) ON DELETE CASCADE,
        seq INTEGER,anchor INTEGER,width INTEGER,kind TEXT NOT NULL,target TEXT NOT NULL,label TEXT NOT NULL,
        plate INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(ch,seq))"""
    )
}

private val digestPattern = Regex("[a-f0-9]{64}")

internal fun artFile(context: Context, digest: String): File? =
    if (digestPattern.matches(digest)) File(context.filesDir, "art/$digest") else null

internal fun imageSize(file: File): Pair<Int, Int>? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    try {
        file.inputStream().buffered().use { BitmapFactory.decodeStream(it, null, bounds) }
    } catch (_: IOException) {
        return null
    }
    if (bounds.outWidth !in 1..32768 || bounds.outHeight !in 1..32768) return null
    return bounds.outWidth to bounds.outHeight
}

/** An archive entry name is never used as a filesystem path. Hash and write one entry at a time. */
internal fun storeBookImage(
    context: Context,
    source: InputStream,
    max: Int = 12 * 1024 * 1024,
): String? {
    val dir = File(context.filesDir, "art")
    check(dir.isDirectory || dir.mkdirs()) { "无法创建插图目录" }
    val temp = File.createTempFile("image-", ".part", dir)
    try {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16384)
        var left = max
        temp.outputStream().use { out ->
            while (true) {
                val n = source.read(buffer)
                if (n < 0) break
                left -= n
                if (left < 0) return null
                hash.update(buffer, 0, n)
                out.write(buffer, 0, n)
            }
        }
        if (imageSize(temp) == null) return null
        val id =
            hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        val dest = artFile(context, id)!!
        if (!dest.exists() || dest.length() != temp.length()) {
            java.nio.file.Files.move(
                temp.toPath(),
                dest.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        }
        return id
    } finally {
        temp.delete()
    }
}

internal fun saveBookArt(context: Context, db: SQLiteDatabase, id: Long, art: BookArt?) {
    if (art == null) return
    if (art.cover == null && art.chapters.isEmpty()) return
    val chapters = mutableMapOf<Int, Long>()
    db.rawQuery("SELECT num,id FROM chapters WHERE book=?", arrayOf(id.toString())).use {
        while (it.moveToNext()) chapters[it.getInt(0)] = it.getLong(1)
    }
    // EPUB keeps only references until insertion. Other local formats provide bounded in-memory
    // bytes.
    (if (art.embedded == null) ZipFile(art.file) else null).use { zip ->
        val resolved = mutableMapOf<String, String?>()
        var remaining = 96 * 1024 * 1024
        fun image(name: String): String? {
            if (name in resolved) return resolved[name]
            val bytes = art.embedded?.get(name)
            val entry = zip?.getEntry(name)
            val size = bytes?.size?.toLong() ?: entry?.size ?: return null
            if (size !in 1L..minOf(remaining, 12 * 1024 * 1024).toLong()) return null
            remaining -= size.toInt()
            val key =
                try {
                    val source =
                        bytes?.inputStream()
                            ?: checkNotNull(zip).getInputStream(checkNotNull(entry))
                    source.use { storeBookImage(context, it, size.toInt()) }
                } catch (_: IOException) {
                    null
                }
            resolved[name] = key
            return key
        }
        art.cover
            ?.let { image(it) }
            ?.let { key ->
                db.execSQL(
                    "INSERT OR IGNORE INTO book_art(book,cover) VALUES(?,?)",
                    arrayOf<Any>(id, key),
                )
            }
        db.compileStatement(
                "INSERT OR REPLACE INTO chapter_art(ch,seq,anchor,width,kind,target,label,plate) VALUES(?,?,?,?,?,?,?,?)"
            )
            .use { st ->
                for ((num, rows) in art.chapters) {
                    val ch = chapters[num] ?: continue
                    for ((i, r) in rows.withIndex()) {
                        val target =
                            if (r.kind == "image") image(r.target) ?: continue else r.target
                        st.bindLong(1, ch)
                        st.bindLong(2, i.toLong())
                        st.bindLong(3, r.anchor.toLong())
                        st.bindLong(4, r.width.toLong())
                        st.bindString(5, r.kind)
                        st.bindString(6, target)
                        st.bindString(7, r.label)
                        st.bindLong(8, if (r.plate) 1L else 0L)
                        st.executeInsert()
                    }
                }
            }
    }
}

internal fun Library.chapterArt(ch: Long): List<ArtMark> =
    readableDatabase
        .rawQuery(
            "SELECT anchor,width,kind,target,label,plate FROM chapter_art WHERE ch=? ORDER BY seq",
            arrayOf(ch.toString()),
        )
        .use { c ->
            buildList {
                while (c.moveToNext()) add(
                    ArtMark(
                        c.getInt(0),
                        c.getInt(1),
                        c.getString(2),
                        c.getString(3),
                        c.getString(4),
                        c.getInt(5) > 0,
                    )
                )
            }
        }

internal fun pruneBookArt(context: Context, db: SQLiteDatabase) {
    val limit = System.currentTimeMillis() - 3600_000L
    val files =
        File(context.filesDir, "art").listFiles()?.filter { it.lastModified() < limit } ?: return
    if (files.isEmpty()) return
    val keep =
        db.rawQuery(
                "SELECT cover FROM book_art UNION SELECT target FROM chapter_art WHERE kind='image'",
                null,
            )
            .use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
    for (file in files) if (
        file.isFile &&
            file.name !in keep &&
            (digestPattern.matches(file.name) ||
                file.name.startsWith("image-") && file.extension == "part")
    )
        file.delete()
}

// Hide only duplicated inline notes that can still be opened from a reference. Preserve
// the original character offsets used by bookmarks, selection and the speech timeline.
internal fun List<ArtMark>.readingBody(body: String): String {
    val notes = filter { it.kind == "note" }.map { it.target.trim() }.toSet()
    if (notes.isEmpty()) return body
    val chars = body.toCharArray()
    for (m in this) {
        if (
            m.kind != "silent" || m.anchor !in chars.indices || m.width !in 1..chars.size - m.anchor
        )
            continue
        if (body.substring(m.anchor, m.anchor + m.width).trim() in notes)
            chars.fill('\n', m.anchor, m.anchor + m.width)
    }
    return String(chars)
}

fun Library.withoutNotes(ch: Long, body: String): String {
    val refs = chapterArt(ch).filter { it.kind == "note" || it.kind == "silent" }
    if (refs.isEmpty()) return body
    val text = body.toCharArray()
    for (r in refs) {
        if (r.anchor !in text.indices || r.width <= 0 || r.width > text.size - r.anchor) continue
        for (i in r.anchor until r.anchor + r.width) if (text[i] != '\n') text[i] = ' '
    }
    return String(text)
}

internal fun Library.coverImage(book: Long): String? =
    readableDatabase
        .rawQuery("SELECT cover FROM book_art WHERE book=?", arrayOf(book.toString()))
        .use {
            if (it.moveToFirst()) it.getString(0) else null
        }

internal object ArtBitmaps {
    private val cache =
        object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
        }

    fun find(id: String, side: Int) = cache.get("$id/$side")

    fun decode(context: Context, id: String, side: Int): Bitmap? {
        find(id, side)?.let {
            return it
        }
        val file = artFile(context, id) ?: return null
        val (w, h) = imageSize(file) ?: return null
        var scale = 1
        while (maxOf(w, h) / scale > side) scale *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = scale }
        val bmp = BitmapFactory.decodeFile(file.path, opts) ?: return null
        if (side <= 1350) cache.put("$id/$side", bmp)
        return bmp
    }
}
