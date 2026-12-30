package cn.tingmo.desktop

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import org.json.JSONObject

private fun sha(raw: ByteArray) =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw))

internal fun Connection.mobileArt(archive: MobileArchive, summary: JSONObject) {
    var images = 0
    var skipped = 0
    createStatement().use { s ->
        s.execute("CREATE TEMP TABLE m_images(digest TEXT PRIMARY KEY,id INTEGER)")
        s.executeQuery(
                """SELECT cover FROM m_book_art UNION
            SELECT target FROM m_chapter_art WHERE kind='image' ORDER BY 1"""
            )
            .use { assets ->
                while (assets.next()) {
                    val key = assets.getString(1)
                    require(recordingVersion.matches(key))
                    val raw = archive.asset("art/$key").second
                    require(sha(raw) == key)
                    val raster =
                        try {
                            BookImages.illustration(raw.inputStream(), raw.size) {}
                        } catch (_: Exception) {
                            null
                        }
                    if (raster == null || raster.bytes.size > 4 * MOBILE_MB) {
                        skipped++
                        continue
                    }
                    images++
                    prepareStatement("INSERT INTO m_images VALUES(?,?)").use {
                        it.setString(1, key)
                        it.setInt(2, images)
                        it.executeUpdate()
                    }
                    prepareStatement(
                            """INSERT INTO book_images(book,slot,image)
                    SELECT book,'original',? FROM m_book_art WHERE cover=?"""
                        )
                        .use {
                            it.setBytes(1, raster.bytes)
                            it.setString(2, key)
                            it.executeUpdate()
                        }
                    prepareStatement(
                            """INSERT INTO inline_images(book,id,image,w,h)
                    SELECT book,?,?,?,? FROM (SELECT DISTINCT c.book FROM m_chapter_art a
                    JOIN m_chapters c ON a.ch=c.id WHERE a.kind='image' AND a.target=?)"""
                        )
                        .use {
                            it.setInt(1, images)
                            it.setBytes(2, raster.bytes)
                            it.setInt(3, raster.width)
                            it.setInt(4, raster.height)
                            it.setString(5, key)
                            it.executeUpdate()
                        }
                }
            }
        s.execute(
            """INSERT INTO inline_notes(book,id,note)
            SELECT c.book,a.rowid,substr(a.target,1,3000) FROM m_chapter_art a
            JOIN m_chapters c ON a.ch=c.id WHERE a.kind='note'"""
        )
        s.execute(
            """INSERT INTO chapter_art(book,chapter,seq,anchor,width,kind,target,label,plate)
            SELECT c.book,c.num,a.seq,a.anchor,a.width,a.kind,
            CASE a.kind WHEN 'image' THEN i.id WHEN 'note' THEN a.rowid ELSE 0 END,substr(a.label,1,120),a.plate
            FROM m_chapter_art a JOIN m_chapters c ON a.ch=c.id LEFT JOIN m_images i ON a.target=i.digest
            WHERE (a.kind IN ('note','silent') OR (a.kind='image' AND i.id IS NOT NULL))
            AND a.anchor BETWEEN 0 AND 2000000 AND a.width BETWEEN 0 AND 2000000"""
        )
    }
    summary.put("images", images).put("skippedImages", skipped)
}

internal data class MobileSound(
    val data: ByteArray,
    val extension: String,
    val ms: Long,
    val native: Boolean = false,
)

private fun wave(raw: ByteArray): MobileSound? {
    if (raw.size < 44) return null
    val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
    if (b.getInt(0) != 0x46464952 || b.getInt(4) != raw.size - 8 || b.getInt(8) != 0x45564157)
        return null
    var rate = 0
    var size = 0
    var i = 12
    while (i + 8 <= raw.size) {
        val kind = b.getInt(i)
        val n = b.getInt(i + 4)
        i += 8
        if (n < 0 || n > raw.size - i) return null
        when (kind) {
            0x20746d66 -> {
                if (rate != 0 || n < 16 || b.getInt(i) != 0x00010001) return null
                rate = b.getInt(i + 4)
                if (
                    rate !in 8000..192000 ||
                        b.getInt(i + 8) != rate * 2 ||
                        b.getInt(i + 12) != 0x00100002
                )
                    return null
            }
            0x61746164 -> {
                if (size != 0 || n <= 0 || n % 2 != 0) return null
                size = n
            }
        }
        i += n + n % 2
    }
    if (i != raw.size || rate == 0 || size == 0) return null
    return MobileSound(raw, "wav", (size * 500L + rate / 2) / rate)
}

// Android ChapterMp3 writes untitled 48 kHz, 96 kbps mono frames. Keep the
// frame payload and add the same sample-count tag used in recording-codec.cjs.
private fun legacyMp3(raw: ByteArray): MobileSound? {
    if (raw.size < 576 || raw.size % 288 != 0) return null
    if (
        raw.decodeToString(21, 25) in listOf("Xing", "Info") || raw.decodeToString(36, 40) == "VBRI"
    )
        return null
    val samples = raw.size / 288 * 1152 - 1105
    if (samples !in 1..40_000_000) return null
    for (i in raw.indices step 288) {
        if (
            raw[i].toInt() != -1 ||
                raw[i + 1].toInt() and 255 != 0xfb ||
                raw[i + 2].toInt() and 254 != 0x74 ||
                raw[i + 3].toInt() and 3 == 2 ||
                raw[i + 3].toInt() and 192 != 192
        )
            return null
    }
    // Do not modify a provider's frames until the entire legacy format matches.
    for (i in raw.indices step 288) raw[i + 2] = 0x74
    val value = ("\u0000TingMoFrames\u0000" + samples.toString().padStart(8, '0')).toByteArray()
    val tagged = ByteBuffer.allocate(20 + value.size + raw.size)
    tagged.put("ID3".toByteArray()).put(3)
    tagged.position(9)
    tagged.put((10 + value.size).toByte()).put("TXXX".toByteArray()).putInt(value.size).putShort(0)
    tagged.put(value).put(raw)
    return MobileSound(tagged.array(), "mp3", (samples * 1000L + 24000) / 48000)
}

internal fun Connection.mobileAudio(
    archive: MobileArchive,
    audio: Boolean,
    target: File,
    summary: JSONObject,
) {
    var bytes = 0L
    var skipped = 0
    var packed = 0
    var native = 0
    val stored = mutableSetOf<String>()
    val directory = File(target, "recordings").toPath()
    if (audio) Files.createDirectory(directory)
    createStatement().use { s ->
        s.execute("CREATE TEMP TABLE m_audio(clip TEXT PRIMARY KEY,version TEXT,ms INTEGER)")
        if (archive.audio) {
            s.executeQuery(
                    """SELECT DISTINCT clip,size,EXISTS(SELECT 1 FROM m_match WHERE clip=l.clip)
                FROM m_lines l WHERE clip<>'' ORDER BY clip"""
                )
                .use { assets ->
                    while (assets.next()) {
                        val key = assets.getString(1)
                        val size = assets.getLong(2)
                        require(recordingVersion.matches(key) && size in 1..64L * MOBILE_MB)
                        val keep = audio && assets.getBoolean(3)
                        val (path, raw) = archive.asset("audio/$key.wav", size, keep)
                        if (!audio) continue
                        val sound =
                            when {
                                !keep -> null
                                path.endsWith(".wav") -> wave(raw)
                                else -> legacyMp3(raw) ?: mobileMp3(raw)
                            }
                        if (sound == null) {
                            skipped++
                            continue
                        }
                        val version = sha(sound.data)
                        if (stored.add(version)) {
                            Files.write(
                                directory.resolve("$version." + sound.extension),
                                sound.data,
                                CREATE_NEW,
                            )
                            bytes += sound.data.size
                            if (sound.extension == "mp3") packed++
                            if (sound.native) native++
                        }
                        prepareStatement("INSERT INTO m_audio VALUES(?,?,?)").use {
                            it.setString(1, key)
                            it.setString(2, version)
                            it.setLong(3, sound.ms)
                            it.executeUpdate()
                        }
                    }
                }
        }
        s.execute(
            """INSERT INTO cue_recordings(book,chapter,cue,current)
            SELECT m.book,m.chapter,m.cue,a.version FROM m_match m JOIN m_audio a ON m.clip=a.clip"""
        )
        s.execute(
            """INSERT INTO recording_lengths(version,ms) SELECT DISTINCT version,ms FROM m_audio"""
        )
        s.execute(
            """INSERT INTO recording_scripts(book,chapter,cue,version,role,mood,pause,checked,speech,routing)
            SELECT r.book,r.chapter,r.cue,r.current,c.role,c.mood,c.pause,c.checked,c.speech,
            CASE WHEN solo.plain IS NOT NULL
                 THEN '{"mobileSolo":true,"mobilePlain":'||
                      CASE WHEN solo.plain=1 THEN 'true' ELSE 'false' END||
                      coalesce(',"delivery":'||d.spec,'')||'}'
                 ELSE coalesce('{"delivery":'||d.spec||'}','') END
            FROM cue_recordings r JOIN cues c ON r.book=c.book AND r.chapter=c.chapter AND r.cue=c.id
            JOIN m_chapters h ON h.book=c.book AND h.num=c.chapter
            LEFT JOIN (SELECT ch,max(plain) AS plain FROM m_production_solo
                       GROUP BY ch HAVING count(*)=1 AND max(plain) IN (0,1)) solo ON solo.ch=h.id
            LEFT JOIN cue_delivery d ON d.book=r.book AND d.chapter=r.chapter AND d.cue=r.cue"""
        )
        s.execute(
            """INSERT INTO listening(book,chapter,cue,ms,offset,version,updated)
            SELECT b.id,m.chapter,m.cue,max(0,min(b.offset,coalesce(a.ms,0)-1)),m.start,a.version,b.recent
            FROM m_books b JOIN m_match m ON b.chapter=m.ch AND b.line=m.num AND m.book=b.id
            LEFT JOIN m_audio a ON m.clip=a.clip"""
        )
        val queues = JSONObject()
        s.executeQuery(
                """SELECT c.book,c.num FROM m_playlist p JOIN m_chapters c ON p.ch=c.id
            WHERE EXISTS(SELECT 1 FROM cues WHERE book=c.book AND chapter=c.num)
            AND NOT EXISTS(SELECT 1 FROM cues q WHERE q.book=c.book AND q.chapter=c.num AND NOT EXISTS
            (SELECT 1 FROM cue_recordings r WHERE r.book=q.book AND r.chapter=q.chapter AND r.cue=q.id))
            ORDER BY p.ord"""
            )
            .use { r ->
                while (r.next()) queues.append(r.getString(1), r.getInt(2))
            }
        if (queues.length() > 0) {
            val value = JSONObject().put("version", 1).put("books", queues).toString()
            if (value.length <= 4 * MOBILE_MB)
                prepareStatement("INSERT INTO desktop_state(name,data) VALUES('listenQueue',?)")
                    .use {
                        it.setString(1, value)
                        it.executeUpdate()
                    }
        }
    }
    summary
        .put("recordings", stored.size)
        .put("audioBytes", bytes)
        .put("skippedAudio", skipped)
        .put("mp3", packed)
        .put("nativeMp3", native)
}
