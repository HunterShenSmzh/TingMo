package cn.tingmo.app

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal data class CompressionChoice(
    val chapter: Chapter,
    val wav: Long,
    val mp3: Long,
    val retained: Boolean,
    val wavMs: Long,
)

/** Inspect only completed chapters. Already encoded takes are never transcoded again. */
internal fun Library.compressionChoices(book: Long? = null): List<CompressionChoice> {
    val finished = (if (book == null) completedChapters() else chapters(book).filter { it.done && it.queue == 0 })
        .associateBy { it.id }
    if (finished.isEmpty()) return emptyList()
    data class Estimate(var wav: Long = 0, var mp3: Long = 0, var ready: Boolean = true, var ms: Long = 0)
    val estimates = linkedMapOf<Long, Estimate>()
    readableDatabase.rawQuery(
        """SELECT l.ch,l.clip,l.size,l.duration,p.pack,p.size,p.total
        FROM lines l JOIN chapters c ON c.id=l.ch
        LEFT JOIN mp3_parts p ON p.ch=l.ch AND p.num=l.num AND p.original=l.clip
        WHERE c.ready=c.total AND c.total>0 AND c.queue=0 AND l.clip!='' AND l.clip!=?
        ${if (book == null) "" else "AND c.book=?"}
        ORDER BY c.book,c.num,l.num""",
        if (book == null) arrayOf(SILENT_CLIP) else arrayOf(SILENT_CLIP, book.toString())
    ).use { c ->
        while (c.moveToNext()) {
            val ch = c.getLong(0)
            if (ch !in finished || file(c.getString(1)).extension != "wav") continue
            val e = estimates.getOrPut(ch) { Estimate() }
            val cached = !c.isNull(4) && file(c.getString(4)).length() == c.getLong(6)
            e.wav += c.getLong(2)
            e.ms += c.getLong(3)
            e.mp3 += if (cached) c.getLong(5) else (c.getLong(3) + 36) * 12
            e.ready = e.ready && cached
        }
    }
    return estimates.map { (id, e) -> CompressionChoice(finished.getValue(id), e.wav, e.mp3, e.ready, e.ms) }
}

internal data class BookCompression(val book: Book, val choices: List<CompressionChoice>) {
    val wav = choices.sumOf { it.wav }
    val savings = wav - choices.sumOf { if (it.retained) 0L else it.mp3 }
}

internal fun Library.booksToCompress(): List<BookCompression> {
    val choices = compressionChoices()
        .filter { it.retained || it.wav > it.mp3 }
        .groupBy { it.chapter.book }
    return books().mapNotNull { book -> choices[book.id]?.let { BookCompression(book, it) } }
        .sortedByDescending { it.savings }
}

private data class EncodedCue(
    val cue: Cue, val slice: ChapterMp3.Slice, val edges: Edges?,
)

internal data class CompressionResult(val added: Long, val removed: Long, val deferred: Boolean = false) {
    val delta get() = removed - added
}

internal fun Library.compressChapter(
    chapter: Chapter,
    removeOriginal: Boolean,
    cache: File,
    cancelled: () -> Boolean = { false },
    autoJob: Long? = null,
    canSwitch: () -> Boolean = { true },
    progress: (Int, Int) -> Unit = { _, _ -> },
): CompressionResult {
    fun running() = check(!cancelled()) { "压缩已取消，已完成的章节保留" }
    running()
    val ch = chapter.id
    val initial = chapter(ch)
    check(initial != null && initial.book == chapter.book && initial.done && initial.queue == 0) {
        "章节尚未完成或正在制作"
    }
    val snapshot = lines(ch)
    check(snapshot.size == initial.total && snapshot.all { hasClip(it) }) { "本章录音不完整" }
    val raw = snapshot.filter { it.clip != SILENT_CLIP && file(it.clip).extension == "wav" }
    if (raw.isEmpty()) {
        if (autoJob != null) writableDatabase.delete("auto_mp3", "id=?", arrayOf(autoJob.toString()))
        return CompressionResult(0, 0)
    }

    // A retained copy can be promoted without another encode, after rechecking all its bytes.
    val prior = query(
        """SELECT p.pack,p.num,p.start,p.size,p.crc,p.head,p.tail FROM mp3_parts p
        JOIN lines l ON p.ch=l.ch AND p.num=l.num AND p.original=l.clip WHERE p.ch=? ORDER BY p.start""", ch
    ) {
        val cue = snapshot.getOrNull(getInt(1) - 1)?.takeIf { it.id == getInt(1) }
        if (cue == null) null else getString(0) to EncodedCue(
            cue, ChapterMp3.Slice(getLong(2), getLong(3), getLong(4)),
            if (isNull(5)) null else Edges(getInt(5), getInt(6))
        )
    }.filterNotNull()
    val reuse = prior.map { it.second.cue } == raw && prior.map { it.first }.distinct().size == 1 &&
        file(prior.first().first).isFile
    val key = if (reuse) prior.first().first else ("pack-" + UUID.randomUUID()).digest()
    val destination = file(key)
    val parts = mutableListOf<EncodedCue>()
    val prefix = if (autoJob == null) "chapter-" else "auto-mp3-"
    val temp = if (reuse) null else File.createTempFile(prefix, ".part", cache)
    try {
        if (temp == null) parts.addAll(prior.map { it.second })
        else {
            val needed = raw.sumOf { (it.duration + 72) * 12 }
            check(cache.usableSpace > needed + 2 * 1024 * 1024) { "空间不足，请先腾出至少一章的压缩空间" }
            temp.outputStream().use { stream ->
                val out = stream.buffered(65536)
                var pos = 0L
                for ((index, cue) in raw.withIndex()) {
                    running()
                    progress(index + 1, raw.size)
                    val wav = file(cue.clip)
                    val slice = ChapterMp3.encode(wav, out, pos) { running() }
                    check(kotlin.math.abs(slice.duration - cue.duration) <= 3 * ChapterMp3.MS) {
                        "第 ${cue.id} 句时长不符，保留原录音"
                    }
                    val edges = AudioEdges.read(wav, System.nanoTime() + 200_000_000L)
                    parts += EncodedCue(cue, slice, edges)
                    pos += slice.size
                }
                out.flush()
                stream.fd.sync()
            }
        }
        val verified = temp ?: destination
        try {
            ChapterMp3.verify(verified, parts.map { it.slice })
        } catch (e: Exception) {
            // A damaged retained copy must not be exported or reused on the next attempt.
            // Only detach unused slices. Shared packs and undo recordings keep their owners.
            if (reuse) write {
                execSQL(
                    """DELETE FROM mp3_parts WHERE ch=? AND pack=?
                       AND part NOT IN (SELECT clip FROM lines)
                       AND part NOT IN (SELECT clip FROM cue_history)""",
                    arrayOf<Any>(ch, key),
                )
            }
            throw e
        }
        val total = verified.length()
        if (reuse && !removeOriginal) {
            writableDatabase.delete("auto_mp3", "ch=?", arrayOf(ch.toString()))
            return CompressionResult(0, 0)
        }
        running()
        return synchronized(recordingLock) {
            val promote = removeOriginal && canSwitch()
            if (reuse && !promote) return@synchronized CompressionResult(0, 0, deferred = true)
            if (temp != null) Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            try {
                write {
                    running()
                    if (autoJob != null) check(
                        query("SELECT 1 FROM auto_mp3 WHERE id=? AND ch=?", autoJob, ch) { true }.isNotEmpty()
                    ) { "自动压缩任务已更新" }
                    check(chapter(ch) == initial && lines(ch) == snapshot &&
                        destination.length() == total && raw.all { file(it.clip).length() == it.size }) {
                        "录音已变化，请重新选择"
                    }
                    for ((cue, slice, edges) in parts) {
                        val id = ("mp3|$key|" + slice.start).digest()
                        execSQL(
                            "DELETE FROM mp3_parts WHERE ch=? AND num=? AND original=? AND pack!=? AND part NOT IN (SELECT clip FROM cue_history)",
                            arrayOf<Any>(ch, cue.id, cue.clip, key)
                        )
                        execSQL(
                            "INSERT OR REPLACE INTO mp3_parts VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                            arrayOf<Any?>(id, key, ch, cue.id, cue.clip, slice.start, slice.size,
                                slice.crc, total, edges?.head, edges?.tail)
                        )
                        if (promote) {
                            execSQL("UPDATE lines SET clip=?,size=?,duration=? WHERE ch=? AND num=?",
                                arrayOf<Any>(id, slice.size, slice.duration, ch, cue.id))
                            execSQL("UPDATE render_keys SET clip=? WHERE ch=? AND num=? AND clip=?",
                                arrayOf<Any>(id, ch, cue.id, cue.clip))
                        }
                    }
                    if (promote) with(this@compressChapter) { recount(ch) }
                    if (autoJob == null || promote) delete("auto_mp3", "ch=?", arrayOf(ch.toString()))
                }
            } catch (e: Throwable) {
                if (!reuse) destination.delete()
                throw e
            }
            // Unlink only after COMMIT and only when the last shared / historical reference is gone.
            var freed = 0L
            if (promote) for (cue in raw.distinctBy { it.clip }) {
                val used = query(
                    "SELECT 1 FROM lines WHERE clip=? UNION ALL SELECT 1 FROM cue_history WHERE clip=? LIMIT 1",
                    cue.clip, cue.clip
                ) { true }
                if (used.isEmpty()) {
                    val original = file(cue.clip)
                    if (original.extension == "wav" && original.delete()) {
                        freed += cue.size
                        File(original.parentFile, cue.clip + ".edge").delete()
                    }
                }
            }
            CompressionResult(if (reuse) 0 else total, freed, deferred = removeOriginal && !promote)
        }
    } finally {
        temp?.delete()
    }
}
