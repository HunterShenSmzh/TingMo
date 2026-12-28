package cn.tingmo.desktop

import cn.tingmo.app.MAX_BOOK_BYTES
import cn.tingmo.app.asInput
import cn.tingmo.app.openText
import cn.tingmo.app.readEpub
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager

internal data class Book(
    val id: Long,
    val title: String,
    val format: String,
    val count: Int,
    val chapter: Int,
    val offset: Int,
    val progress: Double,
    val original: Boolean,
    val cover: Boolean,
    val banner: Boolean,
)

internal data class Chapter(val number: Int, val title: String)

internal data class Reading(val chapter: Int, val offset: Int)

internal data class Passage(val chapter: Chapter, val body: String, val offset: Int)

internal data class Bookmark(val chapter: Int, val offset: Int, val label: String)

internal data class CueRecording(val current: String?, val previous: String?)

/** Desktop storage, independent of Android's database and backup format. */
internal class Library(directory: File) : AutoCloseable {
    private val db: Connection
    private val dir = directory.absoluteFile

    init {
        Files.createDirectories(dir.toPath())
        db = DriverManager.getConnection("jdbc:sqlite:" + File(dir, "library.sqlite").path)
        try {
            db.createStatement().use {
                it.execute("PRAGMA foreign_keys=ON")
                it.execute("PRAGMA busy_timeout=5000")
                val version =
                    it.executeQuery("PRAGMA user_version").use { r ->
                        r.next()
                        r.getInt(1)
                    }
                require(version in 0..2) { "书库由更新版本创建，请更新听墨" }
                if (version < 2)
                    transaction {
                        if (version == 0) {
                            it.execute(
                                """CREATE TABLE books(id INTEGER PRIMARY KEY, title TEXT NOT NULL,
                            format TEXT NOT NULL, fingerprint TEXT NOT NULL UNIQUE)"""
                            )
                            it.execute(
                                """CREATE TABLE chapters(book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
                            num INTEGER NOT NULL, title TEXT NOT NULL, body TEXT NOT NULL, PRIMARY KEY(book,num))"""
                            )
                            it.execute(
                                """CREATE TABLE reading(book INTEGER PRIMARY KEY, chapter INTEGER NOT NULL,
                            FOREIGN KEY(book,chapter) REFERENCES chapters(book,num) ON DELETE CASCADE)"""
                            )
                            it.execute(
                                """CREATE TABLE workspace(id INTEGER PRIMARY KEY CHECK(id=1),
                            book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE)"""
                            )
                        }
                        // The active chapter and the per-chapter cursors have independent
                        // lifetimes.
                        it.execute(
                            """CREATE TABLE positions(book INTEGER NOT NULL, chapter INTEGER NOT NULL,
                        offset INTEGER NOT NULL, units INTEGER NOT NULL, PRIMARY KEY(book,chapter),
                        FOREIGN KEY(book,chapter) REFERENCES chapters(book,num) ON DELETE CASCADE)"""
                        )
                        if (version == 1) {
                            migratePositions()
                            it.execute("ALTER TABLE reading DROP COLUMN offset")
                        }
                        it.execute(
                            "ALTER TABLE reading ADD COLUMN visited INTEGER NOT NULL DEFAULT 0"
                        )
                        it.execute(
                            """CREATE TABLE bookmarks(book INTEGER NOT NULL, chapter INTEGER NOT NULL,
                        offset INTEGER NOT NULL, label TEXT NOT NULL, PRIMARY KEY(book,chapter,offset),
                        FOREIGN KEY(book,chapter) REFERENCES chapters(book,num) ON DELETE CASCADE)"""
                        )
                        it.execute(
                            """CREATE TABLE cues(book INTEGER NOT NULL, chapter INTEGER NOT NULL,
                        id INTEGER NOT NULL, start INTEGER NOT NULL, end INTEGER NOT NULL,
                        role TEXT NOT NULL, mood TEXT NOT NULL, pause REAL NOT NULL, checked INTEGER NOT NULL,
                        speech TEXT NOT NULL, PRIMARY KEY(book,chapter,id),
                        FOREIGN KEY(book,chapter) REFERENCES chapters(book,num) ON DELETE CASCADE)"""
                        )
                        it.execute(
                            "CREATE TABLE settings(id INTEGER PRIMARY KEY CHECK(id=1), data TEXT NOT NULL)"
                        )
                        it.execute("PRAGMA user_version=2")
                    }
                // Optional extension table. Older schema-2 clients can still open the library.
                it.execute(
                    """CREATE TABLE IF NOT EXISTS cue_recordings(
                        book INTEGER NOT NULL, chapter INTEGER NOT NULL, cue INTEGER NOT NULL,
                        current TEXT NOT NULL, previous TEXT, PRIMARY KEY(book,chapter,cue),
                        FOREIGN KEY(book,chapter,cue) REFERENCES cues(book,chapter,id) ON DELETE CASCADE)"""
                )
                it.execute(
                    """CREATE TABLE IF NOT EXISTS book_images(
                        book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
                        slot TEXT NOT NULL CHECK(slot IN ('original','cover','banner')),
                        image BLOB NOT NULL, PRIMARY KEY(book,slot))"""
                )
            }
        } catch (e: Throwable) {
            db.close()
            throw e
        }
    }

    // SQLite length(text) counts code points. Offsets and lengths here must both count UTF-16
    // units.
    private fun migratePositions() {
        val sql =
            """SELECT r.book,r.chapter,r.offset,c.body FROM reading r
                     JOIN chapters c ON c.book=r.book AND c.num=r.chapter"""
        db.prepareStatement("INSERT INTO positions(book,chapter,offset,units) VALUES(?,?,?,?)")
            .use { write ->
                db.createStatement().use { read ->
                    read.executeQuery(sql).use { row ->
                        while (row.next()) {
                            write.setLong(1, row.getLong(1))
                            write.setInt(2, row.getInt(2))
                            write.setInt(3, row.getInt(3))
                            write.setInt(4, row.getString(4).length)
                            write.executeUpdate()
                        }
                    }
                }
            }
    }

    private inline fun <T> transaction(block: () -> T): T {
        db.autoCommit = false
        try {
            val result = block()
            db.commit()
            return result
        } catch (e: Throwable) {
            db.rollback()
            throw e
        } finally {
            db.autoCommit = true
        }
    }

    /**
     * Snapshot the bounded source before the parser's scan and replay; never depend on its path
     * after import.
     */
    fun importTxt(source: File, encoding: String = "自动"): Long {
        require(source.extension.equals("txt", ignoreCase = true)) { "请选择 TXT 文件" }
        return importBook(source, encoding)
    }

    @Synchronized
    fun importBook(source: File, encoding: String = "自动"): Long {
        val epub = source.extension.equals("epub", true)
        require(source.isFile && (epub || source.extension.equals("txt", true))) {
            "请选择 TXT 或 EPUB 文件"
        }
        require(source.length() in 1..MAX_BOOK_BYTES) { "请选择 64 MB 以内的非空文件" }
        val snapshot =
            Files.createTempFile(dir.toPath(), if (epub) "epub-" else "txt-", ".tmp").toFile()
        try {
            source.inputStream().use { input ->
                snapshot.outputStream().use { out ->
                    val buf = ByteArray(16384)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_BOOK_BYTES) { "文件大于 64 MB" }
                        out.write(buf, 0, n)
                    }
                }
            }
            val title = source.nameWithoutExtension.ifBlank { "无题" }
            val parsed =
                if (epub) {
                    try {
                        readEpub(snapshot, title).asInput()
                    } catch (e: IllegalArgumentException) {
                        throw e
                    } catch (_: Exception) {
                        throw IllegalArgumentException("无法打开 EPUB，请选择完整的无 DRM 文字版")
                    }
                } else openText(snapshot, title, encoding, null)
            val original = BookImages.original(source, parsed.art)
            // Content identity matches the normalized chapter sequence, not filename or a displayed
            // heading.
            val digest = MessageDigest.getInstance("SHA-256")
            parsed.forEachPart { part ->
                for (value in listOf(part.name, part.body)) {
                    val bytes = value.toByteArray(Charsets.UTF_8)
                    digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
                    digest.update(bytes)
                }
            }
            val hash = java.util.HexFormat.of().formatHex(digest.digest())
            return transaction {
                val existing =
                    db.prepareStatement("SELECT id FROM books WHERE fingerprint=?").use { s ->
                        s.setString(1, hash)
                        s.executeQuery().use { if (it.next()) it.getLong(1) else null }
                    }
                if (existing != null) {
                    if (original != null) putImage(existing, "original", original)
                    return@transaction existing
                }
                db.prepareStatement("INSERT INTO books(title,format,fingerprint) VALUES(?,?,?)")
                    .use {
                        it.setString(1, parsed.title)
                        it.setString(2, parsed.format)
                        it.setString(3, hash)
                        it.executeUpdate()
                    }
                val id =
                    db.createStatement().use { s ->
                        s.executeQuery("SELECT last_insert_rowid()").use { r ->
                            r.next()
                            r.getLong(1)
                        }
                    }
                db.prepareStatement("INSERT INTO chapters(book,num,title,body) VALUES(?,?,?,?)")
                    .use { s ->
                        var number = 0
                        parsed.forEachPart { part ->
                            s.setLong(1, id)
                            s.setInt(2, ++number)
                            s.setString(3, part.name)
                            s.setString(4, part.body)
                            s.executeUpdate()
                        }
                    }
                if (original != null) putImage(id, "original", original)
                id
            }
        } finally {
            Files.deleteIfExists(snapshot.toPath())
        }
    }

    @Synchronized
    fun books(id: Long? = null): List<Book> {
        val filter = if (id == null) "" else " WHERE b.id=?"
        val sql =
            """
            SELECT b.id,b.title,b.format,(SELECT count(*) FROM chapters WHERE book=b.id),
                   coalesce(r.chapter,1),coalesce(p.offset,0),coalesce(p.units,0),
                   EXISTS(SELECT 1 FROM book_images WHERE book=b.id AND slot='original'),
                   EXISTS(SELECT 1 FROM book_images WHERE book=b.id AND slot='cover'),
                   EXISTS(SELECT 1 FROM book_images WHERE book=b.id AND slot='banner')
            FROM books b LEFT JOIN reading r ON r.book=b.id
            LEFT JOIN positions p ON p.book=b.id AND p.chapter=r.chapter
            $filter ORDER BY r.visited DESC,b.id DESC
        """
        return db.prepareStatement(sql).use { s ->
            if (id != null) s.setLong(1, id)
            s.executeQuery().use { r ->
                buildList {
                    while (r.next()) {
                        val count = r.getInt(4)
                        val chapter = r.getInt(5)
                        val offset = r.getInt(6)
                        val fraction =
                            (offset.toDouble() / r.getInt(7).coerceAtLeast(1)).coerceIn(0.0, 1.0)
                        val progress = (chapter - 1 + fraction) / count.coerceAtLeast(1)
                        add(
                            Book(
                                r.getLong(1),
                                r.getString(2),
                                r.getString(3),
                                count,
                                chapter,
                                offset,
                                progress,
                                r.getBoolean(8),
                                r.getBoolean(9),
                                r.getBoolean(10),
                            )
                        )
                    }
                }
            }
        }
    }

    @Synchronized
    fun image(book: Long, slot: String): ByteArray? =
        db.prepareStatement("SELECT image FROM book_images WHERE book=? AND slot=?").use { s ->
            s.setLong(1, book)
            s.setString(2, slot)
            s.executeQuery().use { if (it.next()) it.getBytes(1) else null }
        }

    private fun putImage(book: Long, slot: String, image: ByteArray?) {
        val sql =
            if (image == null) "DELETE FROM book_images WHERE book=? AND slot=?"
            else
                """INSERT INTO book_images(book,slot,image) VALUES(?,?,?)
                ON CONFLICT(book,slot) DO UPDATE SET image=excluded.image"""
        db.prepareStatement(sql).use { s ->
            s.setLong(1, book)
            s.setString(2, slot)
            if (image != null) s.setBytes(3, image)
            s.executeUpdate()
        }
    }

    @Synchronized
    fun updateImages(book: Long, changes: Map<String, ByteArray?>) = transaction {
        for ((slot, bytes) in changes) {
            require(slot == "cover" || slot == "banner")
            putImage(book, slot, bytes)
        }
    }

    @Synchronized
    fun activeBook(): Long? =
        db.createStatement().use { s ->
            s.executeQuery("SELECT book FROM workspace WHERE id=1").use {
                if (it.next()) it.getLong(1) else null
            }
        }

    @Synchronized
    fun markOpened(book: Long) {
        db.prepareStatement(
                """INSERT INTO workspace(id,book) VALUES(1,?)
            ON CONFLICT(id) DO UPDATE SET book=excluded.book"""
            )
            .use {
                it.setLong(1, book)
                it.executeUpdate()
            }
    }

    @Synchronized
    fun chapters(book: Long): List<Chapter> =
        db.prepareStatement("SELECT num,title FROM chapters WHERE book=? ORDER BY num").use { s ->
            s.setLong(1, book)
            s.executeQuery().use { r ->
                buildList { while (r.next()) add(Chapter(r.getInt(1), r.getString(2))) }
            }
        }

    @Synchronized
    fun reading(book: Long): Reading =
        db.prepareStatement(
                """SELECT r.chapter,coalesce(p.offset,0) FROM reading r
           LEFT JOIN positions p ON r.book=p.book AND r.chapter=p.chapter WHERE r.book=?"""
            )
            .use { s ->
                s.setLong(1, book)
                s.executeQuery().use {
                    if (it.next()) Reading(it.getInt(1), it.getInt(2)) else Reading(1, 0)
                }
            }

    @Synchronized
    fun passage(book: Long, number: Int): Passage =
        db.prepareStatement(
                """SELECT c.title,c.body,coalesce(p.offset,0) FROM chapters c
           LEFT JOIN positions p ON c.book=p.book AND c.num=p.chapter WHERE c.book=? AND c.num=?"""
            )
            .use { s ->
                s.setLong(1, book)
                s.setInt(2, number)
                s.executeQuery().use { r ->
                    require(r.next()) { "章节不存在" }
                    val body = r.getString(2)
                    Passage(Chapter(number, r.getString(1)), body, validOffset(body, r.getInt(3)))
                }
            }

    @Synchronized
    fun openPassage(book: Long, number: Int): Passage {
        val passage = passage(book, number)
        transaction {
            activate(book, number)
            markOpened(book)
        }
        return passage
    }

    private fun activate(book: Long, number: Int) {
        db.prepareStatement(
                """INSERT INTO reading(book,chapter,visited) VALUES(?,?,?)
               ON CONFLICT(book) DO UPDATE SET chapter=excluded.chapter,visited=excluded.visited"""
            )
            .use {
                it.setLong(1, book)
                it.setInt(2, number)
                it.setLong(3, System.currentTimeMillis())
                it.executeUpdate()
            }
    }

    @Synchronized
    fun saveReading(book: Long, number: Int, offset: Int): Reading {
        val body = passage(book, number).body
        val anchor = validOffset(body, offset)
        transaction {
            db.prepareStatement(
                    """INSERT INTO positions(book,chapter,offset,units) VALUES(?,?,?,?)
                   ON CONFLICT(book,chapter) DO UPDATE SET offset=excluded.offset,units=excluded.units"""
                )
                .use {
                    it.setLong(1, book)
                    it.setInt(2, number)
                    it.setInt(3, anchor)
                    it.setInt(4, body.length)
                    it.executeUpdate()
                }
            activate(book, number)
        }
        return Reading(number, anchor)
    }

    @Synchronized
    fun bookmarks(book: Long): List<Bookmark> =
        db.prepareStatement(
                "SELECT chapter,offset,label FROM bookmarks WHERE book=? ORDER BY chapter,offset"
            )
            .use { s ->
                s.setLong(1, book)
                s.executeQuery().use { r ->
                    buildList {
                        while (r.next()) add(Bookmark(r.getInt(1), r.getInt(2), r.getString(3)))
                    }
                }
            }

    @Synchronized
    fun bookmark(book: Long, number: Int, offset: Int, label: String?) {
        val anchor = validOffset(passage(book, number).body, offset)
        val sql =
            if (label == null) "DELETE FROM bookmarks WHERE book=? AND chapter=? AND offset=?"
            else
                """INSERT INTO bookmarks(book,chapter,offset,label) VALUES(?,?,?,?)
                ON CONFLICT(book,chapter,offset) DO UPDATE SET label=excluded.label"""
        db.prepareStatement(sql).use {
            it.setLong(1, book)
            it.setInt(2, number)
            it.setInt(3, anchor)
            if (label != null) it.setString(4, label)
            it.executeUpdate()
        }
    }

    @Synchronized
    fun settings(): String =
        db.createStatement().use { s ->
            s.executeQuery("SELECT data FROM settings WHERE id=1").use {
                if (it.next()) it.getString(1) else "{}"
            }
        }

    @Synchronized
    fun saveSettings(data: String) {
        db.prepareStatement(
                "INSERT INTO settings(id,data) VALUES(1,?) ON CONFLICT(id) DO UPDATE SET data=excluded.data"
            )
            .use {
                it.setString(1, data)
                it.executeUpdate()
            }
    }

    /** Freeze boundaries once. Later edits and audio are tied to these chapter-local cue IDs. */
    @Synchronized
    fun cues(book: Long, passage: Passage): List<DesktopCue> {
        val number = passage.chapter.number
        val body = passage.body
        val rows =
            db.prepareStatement(
                    """SELECT id,start,end,role,mood,pause,checked,speech FROM cues
               WHERE book=? AND chapter=? ORDER BY id"""
                )
                .use { s ->
                    s.setLong(1, book)
                    s.setInt(2, number)
                    s.executeQuery().use { r ->
                        buildList {
                            while (r.next()) {
                                val start = r.getInt(2)
                                val end = r.getInt(3)
                                add(
                                    DesktopCue(
                                        r.getInt(1),
                                        start,
                                        end,
                                        body.substring(start, end),
                                        r.getString(4),
                                        r.getString(5),
                                        r.getDouble(6),
                                        r.getBoolean(7),
                                        r.getString(8),
                                    )
                                )
                            }
                        }
                    }
                }
        if (rows.isNotEmpty()) return rows
        val generated = splitCues(body)
        transaction {
            db.prepareStatement(
                    """INSERT INTO cues(book,chapter,id,start,end,role,mood,pause,checked,speech)
                   VALUES(?,?,?,?,?,?,?,?,?,?)"""
                )
                .use { s ->
                    for (cue in generated) {
                        s.setLong(1, book)
                        s.setInt(2, number)
                        s.setInt(3, cue.id)
                        s.setInt(4, cue.start)
                        s.setInt(5, cue.end)
                        s.setString(6, cue.role)
                        s.setString(7, cue.mood)
                        s.setDouble(8, cue.pause)
                        s.setBoolean(9, cue.checked)
                        s.setString(10, cue.speech)
                        s.addBatch()
                    }
                    s.executeBatch()
                }
        }
        return generated
    }

    @Synchronized
    fun updateCue(
        book: Long,
        number: Int,
        id: Int,
        role: String,
        mood: String,
        pause: Double,
        checked: Boolean,
        speech: String,
    ): DesktopCue {
        val body = passage(book, number).body
        return db.prepareStatement(
                """UPDATE cues SET role=?,mood=?,pause=?,checked=?,speech=?
               WHERE book=? AND chapter=? AND id=? RETURNING start,end"""
            )
            .use { s ->
                s.setString(1, role)
                s.setString(2, mood)
                s.setDouble(3, pause)
                s.setBoolean(4, checked)
                s.setString(5, speech)
                s.setLong(6, book)
                s.setInt(7, number)
                s.setInt(8, id)
                s.executeQuery().use { row ->
                    require(row.next()) { "台词不存在" }
                    val start = row.getInt(1)
                    val end = row.getInt(2)
                    DesktopCue(
                        id,
                        start,
                        end,
                        body.substring(start, end),
                        role,
                        mood,
                        pause,
                        checked,
                        speech,
                    )
                }
            }
    }

    /** Only the chapter-local saved cue can own a recording. Content hashes identify immutable files. */
    @Synchronized
    fun recording(book: Long, chapter: Int, cue: Int): CueRecording =
        db.prepareStatement(
            """SELECT r.current,r.previous FROM cues c LEFT JOIN cue_recordings r
               ON r.book=c.book AND r.chapter=c.chapter AND r.cue=c.id
               WHERE c.book=? AND c.chapter=? AND c.id=?"""
        ).use { s ->
            s.setLong(1, book)
            s.setInt(2, chapter)
            s.setInt(3, cue)
            s.executeQuery().use { r ->
                require(r.next()) { "台词不存在" }
                CueRecording(r.getString(1), r.getString(2))
            }
        }

    @Synchronized
    fun setRecording(book: Long, chapter: Int, cue: Int, expected: String?, next: String): CueRecording =
        transaction {
            require(next.matches(Regex("[0-9a-f]{64}"))) { "录音版本无效" }
            val before = recording(book, chapter, cue)
            require(before.current == expected) { "录音已更新，请重试" }
            if (next == before.current) return@transaction before
            db.prepareStatement(
                """INSERT INTO cue_recordings(book,chapter,cue,current,previous) VALUES(?,?,?,?,?)
                   ON CONFLICT(book,chapter,cue) DO UPDATE SET current=excluded.current,previous=excluded.previous"""
            ).use { s ->
                s.setLong(1, book)
                s.setInt(2, chapter)
                s.setInt(3, cue)
                s.setString(4, next)
                s.setString(5, before.current)
                s.executeUpdate()
            }
            CueRecording(next, before.current)
        }

    @Synchronized override fun close() = db.close()
}

internal fun validOffset(body: String, offset: Int): Int {
    val at = offset.coerceIn(0, body.length)
    return if (
        at > 0 && at < body.length && body[at].isLowSurrogate() && body[at - 1].isHighSurrogate()
    )
        at - 1
    else at
}
