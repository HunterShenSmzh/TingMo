package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase
import java.io.*

// Storage-only index. Portable backups write bounded, self-contained MP3 clips, so restoring
// never depends on the original pack, a device path, or an unused second copy.
internal fun createMp3Parts(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS mp3_parts(
        part TEXT PRIMARY KEY,pack TEXT NOT NULL,ch INTEGER NOT NULL,num INTEGER NOT NULL,
        original TEXT NOT NULL,start INTEGER NOT NULL,size INTEGER NOT NULL,crc INTEGER NOT NULL,
        total INTEGER NOT NULL,head INTEGER,tail INTEGER,
        FOREIGN KEY(ch,num) REFERENCES lines(ch,num) ON DELETE CASCADE)"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS mp3_by_chapter ON mp3_parts(ch,num,original)")
}

internal data class Recording(
    val file: File,
    val start: Long = 0,
    val size: Long = file.length(),
    val packed: Boolean = false,
    val silence: Edges? = null,
) {
    fun edges(deadline: Long) = if (packed) silence else AudioEdges.read(file, deadline)

    fun copyTo(out: OutputStream) {
        file.inputStream().use { input ->
            input.channel.position(start)
            val buffer = ByteArray(65536)
            var left = size
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                check(n > 0) { "录音不完整" }
                out.write(buffer, 0, n)
                left -= n
            }
        }
    }
}

internal fun Library.recording(key: String): Recording {
    val normal = file(key)
    if (normal.isFile) return Recording(normal)
    return query("SELECT pack,start,size,total,head,tail FROM mp3_parts WHERE part=?", key) {
        val pack = file(getString(0))
        val offset = getLong(1)
        val size = getLong(2)
        val total = getLong(3)
        val edges = if (isNull(4)) null else Edges(getInt(4), getInt(5))
        if (offset >= 0 && size > 0 && offset <= total - size && pack.length() == total)
            Recording(pack, offset, size, true, edges)
        else null
    }.firstOrNull() ?: Recording(normal, size = 0)
}

// A compressed take is still a cache hit. Give each consuming line its own foreign key
// so deleting the first book cannot orphan a later chapter using the same bytes.
internal fun Library.cachedPart(id: Int, original: String): Library.Saved? =
    query(
        """SELECT p.part,l.duration,p.size FROM mp3_parts p
           JOIN lines l ON l.ch=p.ch AND l.num=p.num AND l.clip=p.part AND l.size=p.size
           WHERE p.original=? LIMIT 1""", original
    ) { Library.Saved(id, getString(0), getLong(1), getLong(2), packed = true) }
        .firstOrNull()?.takeIf { it.ms > 0 && it.bytes > 0 && recording(it.hash).size == it.bytes }

internal fun SQLiteDatabase.attachPackedClip(ch: Long, take: Library.Saved): Library.Saved {
    if (!take.packed) return take
    val part = rawQuery("SELECT ch,num,pack,start FROM mp3_parts WHERE part=?", arrayOf(take.hash)).use {
        check(it.moveToFirst()) { "缓存已变化，请重试" }
        if (it.getLong(0) == ch && it.getInt(1) == take.id) return take
        "reuse|$ch|${take.id}|${it.getString(2)}|${it.getLong(3)}".digest()
    }
    execSQL(
        """INSERT OR IGNORE INTO mp3_parts
           SELECT ?,pack,?,?,original,start,size,crc,total,head,tail FROM mp3_parts WHERE part=?""",
        arrayOf<Any>(part, ch, take.id, take.hash),
    )
    return take.copy(hash = part)
}

internal fun Library.livePacks(): Set<String> {
    writableDatabase.execSQL(
        """DELETE FROM mp3_parts WHERE
        NOT EXISTS(SELECT 1 FROM lines l WHERE l.ch=mp3_parts.ch AND l.num=mp3_parts.num
            AND (l.clip=mp3_parts.part OR l.clip=mp3_parts.original))
        AND NOT EXISTS(SELECT 1 FROM cue_history h WHERE h.ch=mp3_parts.ch AND h.num=mp3_parts.num
            AND h.clip=mp3_parts.part)"""
    )
    return query("SELECT DISTINCT pack FROM mp3_parts") { getString(0) }.toSet()
}

internal fun Library.exportClips(ch: Chapter): List<Recording> {
    val kept = query(
        """SELECT p.num,p.part FROM mp3_parts p JOIN lines l
        ON p.ch=l.ch AND p.num=l.num AND p.original=l.clip WHERE p.ch=?""", ch.id
    ) { getInt(0) to getString(1) }.toMap()
    val cues = lines(ch.id)
    check(cues.size == ch.total && cues.all { hasClip(it) }) { "本章录音不完整" }
    return cues.map { c ->
        kept[c.id]?.let { recording(it) }?.takeIf { it.packed } ?: recording(c.clip)
    }
}

// Count each physical recording once. A pack may contain superseded sentences after a retake.
internal fun Library.recordingBytes(
    bookIds: List<Long>?, range: IntRange = 1..Int.MAX_VALUE, history: Boolean = false,
): Long {
    val books = if (bookIds == null) "" else " AND book IN (${bookIds.joinToString(",")})"
    val scope = " WHERE chapters.num BETWEEN ${range.first} AND ${range.last}$books"
    fun rows(table: String) =
        """SELECT coalesce(p.pack,l.clip) AS key,coalesce(p.total,l.size) AS bytes
        FROM $table l JOIN chapters ON l.ch=chapters.id
        LEFT JOIN mp3_parts p ON p.part=l.clip $scope AND l.clip!=''"""
    val sources = if (history) rows("cue_history") else
        rows("lines") + " UNION " + rows("cue_history") +
            " UNION SELECT pack,mp3_parts.total FROM mp3_parts JOIN chapters ON ch=chapters.id$scope"
    return query("SELECT sum(bytes) FROM ($sources)") { getLong(0) }.single()
}
