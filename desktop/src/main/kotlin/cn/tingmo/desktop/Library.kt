package cn.tingmo.desktop

import cn.tingmo.app.BookInput
import cn.tingmo.app.ExtraFormats
import cn.tingmo.app.MAX_BOOK_BYTES
import cn.tingmo.app.textInput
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
    val details: BookDetails,
    val visited: Long,
    val listening: Listening?,
    val studio: Selection?,
)

internal data class Chapter(
    val number: Int,
    val title: String,
    val extraReason: String = "",
    val units: Int? = null,
)

internal data class Reading(val chapter: Int, val offset: Int)

internal data class Passage(val chapter: Chapter, val body: String, val offset: Int)

internal data class Bookmark(val chapter: Int, val offset: Int, val label: String, val note: String)

internal data class CueRecording(
    val current: String?,
    val previous: String?,
    val durationMs: Long? = null,
    val script: CueEdit? = null,
    val route: String? = null,
    val pending: Boolean = false,
)

internal data class CueEdit(
    val id: Int,
    val role: String?,
    val mood: String?,
    val pause: Double?,
    val checked: Boolean,
    val speech: String?,
    val delivery: String? = null,
)

/** Desktop storage, independent of Android's database and backup format. */
internal class Library(directory: File) : AutoCloseable {
    private val db: Connection
    private val lengths = ReadingLengths()
    private val dir = directory.absoluteFile
    val journal: BookJournal
    val chapterArt: ChapterArt
    val updates: BookUpdates

    @Synchronized fun manageAudio(params: org.json.JSONObject) = db.manageAudio(params)

    @Synchronized fun soundPlan(params: org.json.JSONObject) = db.soundPlan(params)

    @Synchronized fun snapshot(target: File, audio: Boolean) = db.snapshot(target, audio)

    init {
        Files.createDirectories(dir.toPath())
        db = DriverManager.getConnection("jdbc:sqlite:" + File(dir, "library.sqlite").path)
        try {
            db.createStatement().use {
                it.execute("PRAGMA foreign_keys=ON")
                it.execute("PRAGMA trusted_schema=OFF")
                it.execute("PRAGMA busy_timeout=5000")
                val version =
                    it.executeQuery("PRAGMA user_version").use { r ->
                        r.next()
                        r.getInt(1)
                    }
                require(version in 0..2) { "书库由更新版本创建，请更新听墨" }
                if (version < 2)
                    db.transaction {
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
                    """CREATE TABLE IF NOT EXISTS recording_scripts(
                        book INTEGER NOT NULL,chapter INTEGER NOT NULL,cue INTEGER NOT NULL,version TEXT NOT NULL,
                        role TEXT NOT NULL,mood TEXT NOT NULL,pause REAL NOT NULL,checked INTEGER NOT NULL,speech TEXT NOT NULL,
                        PRIMARY KEY(book,chapter,cue,version),
                        FOREIGN KEY(book,chapter,cue) REFERENCES cue_recordings(book,chapter,cue) ON DELETE CASCADE)"""
                )
                if (
                    !it.executeQuery(
                            "SELECT 1 FROM pragma_table_info('recording_scripts') WHERE name='routing'"
                        )
                        .use { rows -> rows.next() }
                ) {
                    it.execute(
                        "ALTER TABLE recording_scripts ADD COLUMN routing TEXT NOT NULL DEFAULT ''"
                    )
                }
                it.execute(
                    """CREATE TABLE IF NOT EXISTS book_images(
                        book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
                        slot TEXT NOT NULL CHECK(slot IN ('original','cover','banner')),
                        image BLOB NOT NULL, PRIMARY KEY(book,slot))"""
                )
            }
            db.audioDraftTable()
            journal = BookJournal(db)
            chapterArt = ChapterArt(db)
            updates = BookUpdates(db, dir, journal, chapterArt)
            db.sourceTable()
            db.originalTable()
            db.deliveryTable()
            db.reviewTable()
            db.createStatement().use {
                it.execute(
                    """CREATE TABLE IF NOT EXISTS chapter_types(
                    book INTEGER NOT NULL,chapter INTEGER NOT NULL,kind TEXT NOT NULL, PRIMARY KEY(book,chapter),
                    FOREIGN KEY(book,chapter) REFERENCES chapters(book,num) ON DELETE CASCADE)"""
                )
                it.execute(
                    "CREATE TABLE IF NOT EXISTS desktop_state(name TEXT PRIMARY KEY,data TEXT NOT NULL)"
                )
                it.execute(
                    """CREATE TABLE IF NOT EXISTS sound_plans(
                    book INTEGER NOT NULL,chapter INTEGER NOT NULL,data TEXT NOT NULL,summary TEXT NOT NULL,
                    PRIMARY KEY(book,chapter),
                    FOREIGN KEY(book,chapter) REFERENCES chapters(book,num) ON DELETE CASCADE)"""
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

    @Synchronized
    fun textTools(params: org.json.JSONObject) =
        db.textTools(params, dir) { a, b -> saveInput(a, b) }

    @Synchronized
    fun bookOriginals(params: org.json.JSONObject) =
        db.bookOriginals(params).also {
            if (params.optString("action") == "remove") {
                contents.clear()
                lengths.invalidate()
            }
        }

    @Synchronized
    fun decorateTexts(payload: org.json.JSONObject) =
        db.reviewOpen(db.decorateTexts(db.includeDelivery(payload)))

    @Synchronized
    fun importText(title: String, text: String): Long =
        saveInput(textInput(title, "TXT · 粘贴", null, text.removePrefix("\uFEFF")), null).also {
            db.storePaste(it, text)
        }

    /**
     * Snapshot the bounded source before the parser's scan and replay; never depend on its path
     * after import.
     */
    fun importTxt(source: File, encoding: String = "自动"): Long {
        require(source.extension.equals("txt", ignoreCase = true)) { "请选择 TXT 文件" }
        return importBook(source, encoding)
    }

    fun importBook(source: File, encoding: String = "自动"): Long =
        importBooks(source, encoding).entries.first().id

    @Synchronized
    fun importBooks(
        source: File,
        encoding: String = "自动",
        selected: Set<Int>? = null,
        originStamp: String = "",
    ): ImportBatch {
        val extension = source.extension.lowercase()
        require(
            source.isFile &&
                (extension == "txt" || extension == "epub" || extension in ExtraFormats.extensions)
        ) {
            "请选择支持的本地书籍文件"
        }
        require(selected == null || (extension == "zip" && selected.isNotEmpty())) { "请先选择压缩包内的书籍" }
        require(source.length() in 1..MAX_BOOK_BYTES) { "请选择 64 MB 以内的非空文件" }
        val snapshot = Files.createTempFile(dir.toPath(), "book-", ".tmp").toFile()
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
            val entries = mutableListOf<ImportEntry>()
            val failures = mutableListOf<ImportFailure>()
            if (selected != null) {
                val names = archiveEntries(snapshot, source.name)
                require(selected.all { it in names.indices }) { "压缩包内容已变化，请重新选择" }
            }
            // Expansion only writes private, randomly named files beside our snapshot. Entry paths
            // are labels for grouping; they are never used as destinations or for finding sidecars.
            val expanded =
                try {
                    ExtraFormats.expand(
                        snapshot,
                        source.name,
                        selected,
                        fail = { name, error ->
                            failures += ImportFailure(name, importError(error))
                        },
                        includeParent = true,
                    ) { temporary, name ->
                        val parsed = parseBook(temporary, name.substringAfterLast('/'), encoding)
                        val original = parsed.art?.let { BookImages.original(temporary, it) }
                        entries += ImportEntry(saveInput(parsed, original), name)
                    }
                } catch (e: Exception) {
                    throw IllegalArgumentException(importError(e))
                }
            if (!expanded) {
                val parsed = parseBook(snapshot, source.name, encoding)
                entries +=
                    ImportEntry(
                        saveInput(
                            parsed,
                            BookImages.original(source, parsed.art),
                            originalProof(source, snapshot, originStamp, encoding),
                        ),
                        source.name,
                    )
            }
            require(entries.isNotEmpty()) { failures.firstOrNull()?.error ?: "压缩包内没有可导入的书籍" }
            return ImportBatch(entries, failures)
        } finally {
            Files.deleteIfExists(snapshot.toPath())
        }
    }

    private fun saveInput(
        parsed: BookInput,
        original: ByteArray?,
        proof: OriginalProof? = null,
    ): Long {
        // Content identity matches the normalized chapter sequence, not filename or a displayed
        // heading.
        val digest = MessageDigest.getInstance("SHA-256")
        val semantics = mutableMapOf<Int, String>()
        var partNumber = 0
        parsed.forEachPart { part ->
            partNumber++
            if (part.epubType.isNotBlank()) semantics[partNumber] = part.epubType.take(80)
            for (value in listOf(part.name, part.body)) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
                digest.update(bytes)
            }
        }
        val hash = java.util.HexFormat.of().formatHex(digest.digest())
        fun enrich(book: Long, fresh: Boolean = false) {
            db.recordOriginal(book, hash, proof, fresh)
            db.storeSource(book, parsed)
            chapterArt.store(book, parsed.art)
            if (semantics.isEmpty()) return
            db.prepareStatement(
                    "INSERT OR REPLACE INTO chapter_types(book,chapter,kind) VALUES(?,?,?)"
                )
                .use { s ->
                    for ((num, kind) in semantics) {
                        s.setLong(1, book)
                        s.setInt(2, num)
                        s.setString(3, kind)
                        s.addBatch()
                    }
                    s.executeBatch()
                }
            contents.remove(book)
            lengths.invalidate(book)
        }
        return db.transaction {
            val existing =
                db.prepareStatement("SELECT id FROM books WHERE fingerprint=?").use { s ->
                    s.setString(1, hash)
                    s.executeQuery().use { if (it.next()) it.getLong(1) else null }
                }
            if (existing != null) {
                if (original != null) putImage(existing, "original", original)
                enrich(existing)
                return@transaction existing
            }
            db.prepareStatement(INSERT_BOOK_SQL).use {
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
            db.prepareStatement("INSERT INTO chapters(book,num,title,body) VALUES(?,?,?,?)").use { s
                ->
                db.prepareStatement(ADD_UNITS).use { units ->
                    var number = 0
                    parsed.forEachPart { part ->
                        s.setLong(1, id)
                        s.setInt(2, ++number)
                        s.setString(3, part.name)
                        s.setString(4, part.body)
                        s.executeUpdate()
                        units.rememberUnits(id, number, part.body.length)
                    }
                }
            }
            if (original != null) putImage(id, "original", original)
            enrich(id, true)
            if (parsed.author.isNotBlank())
                journal.putDetails(
                    id,
                    BookDetails(author = parsed.author.take(validOffset(parsed.author, 120))),
                )
            id
        }
    }

    @Synchronized
    fun books(id: Long? = null): List<Book> {
        val filter = if (id == null) "" else " WHERE b.id=?"
        val memberships = db.shelfMemberships(id)
        val sql =
            """
            SELECT b.id,b.title,b.format,(SELECT max(num) FROM chapters WHERE book=b.id),
                   coalesce(r.chapter,1),coalesce(p.offset,0),coalesce(p.units,0),
                   EXISTS(SELECT 1 FROM book_images WHERE book=b.id AND slot='original'),
                   EXISTS(SELECT 1 FROM book_images WHERE book=b.id AND slot='cover'),
                   EXISTS(SELECT 1 FROM book_images WHERE book=b.id AND slot='banner'),
                   d.author,d.group_name,d.series,d.volume,d.pinned,d.hidden,r.visited,
                   l.chapter AS listen_chapter,l.cue AS listen_id,l.ms,l.offset AS listen_offset,l.version,l.updated,
                   u.chapter AS studio_chapter,u.cue AS studio_id,s.description
            FROM books b LEFT JOIN reading r ON r.book=b.id
            LEFT JOIN positions p ON p.book=b.id AND p.chapter=r.chapter
            LEFT JOIN book_details d ON d.book=b.id
            LEFT JOIN shelf_descriptions s ON s.book=b.id
            LEFT JOIN listening l ON l.book=b.id
            LEFT JOIN studio_positions u ON u.seq=(SELECT max(seq) FROM studio_positions WHERE book=b.id)
            $filter ORDER BY coalesce(d.pinned,0) DESC,r.visited DESC,b.id DESC
        """
        return db.prepareStatement(sql).use { s ->
            if (id != null) s.setLong(1, id)
            s.executeQuery().use { r ->
                buildList {
                    while (r.next()) {
                        val count = r.getInt(4)
                        val chapter = r.getInt(5)
                        val offset = r.getInt(6)
                        val progress =
                            lengths.progress(db, r.getLong(1), count, chapter, offset, r.getInt(7))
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
                                BookDetails(
                                    r.getString("author").orEmpty(),
                                    r.getString("group_name").orEmpty(),
                                    r.getString("series").orEmpty(),
                                    r.getInt("volume"),
                                    r.getBoolean("pinned"),
                                    r.getBoolean("hidden"),
                                    memberships[r.getLong(1)].orEmpty(),
                                    r.getString("description").orEmpty(),
                                ),
                                r.getLong("visited"),
                                if (r.getInt("listen_id") > 0) r.listening() else null,
                                if (r.getInt("studio_id") > 0)
                                    Selection(r.getInt("studio_chapter"), r.getInt("studio_id"))
                                else null,
                            )
                        )
                    }
                }
            }
        }
    }

    @Synchronized
    fun updateBook(book: Long, title: String, details: BookDetails) = db.transaction {
        db.prepareStatement("UPDATE books SET title=? WHERE id=?").use {
            it.setString(1, title)
            it.setLong(2, book)
            require(it.executeUpdate() == 1) { "书籍不存在" }
        }
        journal.putDetails(book, details)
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
    fun updateImages(book: Long, changes: Map<String, ByteArray?>) = db.transaction {
        for ((slot, bytes) in changes) {
            require(slot == "cover" || slot == "banner")
            putImage(book, slot, bytes)
        }
    }

    @Synchronized
    fun activeBook(): Long? =
        db.createStatement().use { s ->
            s.executeQuery(
                    """SELECT w.book FROM workspace w LEFT JOIN book_details d ON w.book=d.book
                WHERE w.id=1 AND coalesce(d.hidden,0)=0"""
                )
                .use {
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

    // Imported chapters are immutable. Do not rescan every page on each chapter change.
    private val contents = LinkedHashMap<Long, List<Chapter>>(8, 0.75f, true)

    @Synchronized fun shelfEdit(params: org.json.JSONObject) = db.shelfEdit(params)

    @Synchronized fun shelfGroups() = db.shelfGroups()

    @Synchronized fun shelfMetric(key: String) = db.shelfMetric(key)

    @Synchronized
    fun sourceUpdate(params: org.json.JSONObject) =
        updates.execute(params).also {
            if (it.optBoolean("changed")) {
                contents.clear()
                lengths.invalidate()
            }
        }

    @Synchronized
    fun chapters(book: Long, fillLengths: Boolean = false): List<Chapter> {
        contents[book]?.let {
            if (!fillLengths || it.none { row -> row.units == null }) return it
        }
        val missing = mutableListOf<Pair<Int, Int>>()
        val list =
            db.prepareStatement(
                    """SELECT c.num,c.title,
                    CASE WHEN ?=1 AND p.units IS NULL THEN c.body ELSE substr(c.body,1,3001) END,
                    t.kind,p.units FROM chapters c
                    LEFT JOIN positions p ON p.book=c.book AND p.chapter=c.num
                    LEFT JOIN chapter_types t ON t.book=c.book AND t.chapter=c.num
                    WHERE c.book=? ORDER BY c.num"""
                )
                .use { s ->
                    s.setInt(1, if (fillLengths) 1 else 0)
                    s.setLong(2, book)
                    s.executeQuery().use { r ->
                        buildList {
                            while (r.next()) {
                                val title = r.getString(2)
                                val body = r.getString(3)
                                val number = r.getInt(1)
                                val known = r.getInt(5)
                                val units =
                                    when {
                                        !r.wasNull() -> known
                                        !fillLengths -> null
                                        else -> body.length.also { missing += number to it }
                                    }
                                add(
                                    Chapter(
                                        number,
                                        title,
                                        extraReason(
                                            title,
                                            body,
                                            r.getString(4).orEmpty(),
                                        ),
                                        units,
                                    )
                                )
                            }
                        }
                    }
                }
        if (missing.isNotEmpty()) {
            db.transaction {
                db.prepareStatement(ADD_UNITS).use { write ->
                    for ((number, units) in missing) write.rememberUnits(book, number, units)
                }
            }
            lengths.invalidate(book)
        }
        if (list.isNotEmpty()) {
            if (contents.size >= 6) contents.remove(contents.keys.first())
            contents[book] = list
        }
        return list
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
        db.transaction {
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
        db.transaction {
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
                """SELECT chapter,offset,label,note FROM bookmarks
                   LEFT JOIN bookmark_notes USING(book,chapter,offset) WHERE book=? ORDER BY chapter,offset"""
            )
            .use { s ->
                s.setLong(1, book)
                s.executeQuery().use { r ->
                    buildList {
                        while (r.next()) add(
                            Bookmark(
                                r.getInt(1),
                                r.getInt(2),
                                r.getString(3),
                                r.getString(4).orEmpty(),
                            )
                        )
                    }
                }
            }

    @Synchronized
    fun bookmark(book: Long, number: Int, offset: Int, label: String?, note: String? = null) =
        db.transaction {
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
            if (label != null && note != null) {
                db.prepareStatement(
                        """INSERT INTO bookmark_notes(book,chapter,offset,note) VALUES(?,?,?,?)
                ON CONFLICT(book,chapter,offset) DO UPDATE SET note=excluded.note"""
                    )
                    .use {
                        it.setLong(1, book)
                        it.setInt(2, number)
                        it.setInt(3, anchor)
                        it.setString(4, note)
                        it.executeUpdate()
                    }
            }
        }

    @Synchronized
    fun state(name: String, data: String? = null): String {
        if (data != null) {
            db.prepareStatement(
                    "INSERT INTO desktop_state(name,data) VALUES(?,?) ON CONFLICT(name) DO UPDATE SET data=excluded.data"
                )
                .use {
                    it.setString(1, name)
                    it.setString(2, data)
                    it.executeUpdate()
                }
            return data
        }
        return db.prepareStatement("SELECT data FROM desktop_state WHERE name=?").use { s ->
            s.setString(1, name)
            s.executeQuery().use { if (it.next()) it.getString(1) else "{}" }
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
    fun cues(book: Long, passage: Passage, persist: Boolean = true): List<DesktopCue> {
        val number = passage.chapter.number
        val body = chapterArt.withoutNotes(book, number, passage.body)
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
        val generated = splitCues(body).ifEmpty { listOf(DesktopCue(1, 0, body.length, "", "旁白")) }
        if (!persist) return generated
        db.transaction {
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

    @Synchronized fun bookOverview(book: Long) = db.bookOverview(book)

    @Synchronized
    fun scriptReview(params: org.json.JSONObject) =
        db.scriptReview(params) { book, chapter ->
            chapterArt.withoutNotes(book, chapter, passage(book, chapter).body)
        }

    @Synchronized
    fun scriptPage(book: Long, query: String, filter: String, start: Int) =
        db.scriptPage(book, query, filter, start) {
            chapterArt.withoutNotes(book, it, passage(book, it).body)
        }

    @Synchronized
    fun updateCues(
        book: Long,
        number: Int,
        edits: List<CueEdit>,
        expected: CueEdit? = null,
        clearTake: Boolean = false,
        markPending: Boolean = false,
        expectedCurrent: String? = null,
        expectedDrafts: Map<Int, CueEdit> = emptyMap(),
    ): List<DesktopCue> = db.transaction {
        if (expected != null)
            require(
                edits.single().id == expected.id &&
                    recording(book, number, expected.id).script == expected
            ) {
                "台本已变更，请核对后重试"
            }
        require(!(clearTake || markPending) || expected != null) { "请重新打开修订窗口" }
        if (clearTake || markPending)
            require(
                expectedCurrent != null &&
                    recording(book, number, edits.single().id).current == expectedCurrent
            ) {
                "录音已更新，请重新核对。"
            }
        val body = chapterArt.withoutNotes(book, number, passage(book, number).body)
        val checkInput = if (expectedDrafts.isEmpty()) null else db.translationGuard(book)
        // Never accept source text or boundaries from a user edit or model response.
        db.prepareStatement(
                """UPDATE cues SET role=coalesce(?,role),mood=coalesce(?,mood),pause=coalesce(?,pause),
                    checked=?,speech=coalesce(?,speech) WHERE book=? AND chapter=? AND id=?
                    RETURNING start,end,role,mood,pause,checked,speech"""
            )
            .use { s ->
                edits.map { requested ->
                    val edit =
                        if (requested.speech == null || expectedDrafts.containsKey(requested.id))
                            requested
                        else
                            requested.withPriorDraft(
                                expected ?: recording(book, number, requested.id).script
                            )
                    edit.checkTranslation()
                    expectedDrafts[edit.id]?.let { original ->
                        require(recording(book, number, edit.id).canTranslate(original)) {
                            "台本或录音已变更，请重新核对译稿。"
                        }
                    }
                    s.setString(1, edit.role)
                    s.setString(2, edit.mood)
                    s.setObject(3, edit.pause)
                    s.setBoolean(4, edit.checked)
                    s.setString(5, edit.speech)
                    s.setLong(6, book)
                    s.setInt(7, number)
                    s.setInt(8, edit.id)
                    val result =
                        s.executeQuery().use { row ->
                            require(row.next()) { "台词不存在" }
                            val start = row.getInt(1)
                            val end = row.getInt(2)
                            DesktopCue(
                                edit.id,
                                start,
                                end,
                                body.substring(start, end),
                                row.getString(3),
                                row.getString(4),
                                row.getDouble(5),
                                row.getBoolean(6),
                                row.getString(7),
                                edit.delivery,
                            )
                        }
                    if (edit.id in expectedDrafts) checkInput?.invoke(result)
                    db.setDelivery(
                        book,
                        number,
                        edit.id,
                        edit.delivery,
                        if (markPending) true else null,
                    )
                    if (clearTake) db.removeTake(book, number, edit.id)
                    result
                }
            }
    }

    @Synchronized
    fun roleRecordings(book: Long, role: String): List<Int> =
        db.prepareStatement(
                """SELECT DISTINCT c.chapter FROM cues c INNER JOIN cue_recordings r
          ON c.book=r.book AND c.chapter=r.chapter AND c.id=r.cue
          WHERE c.book=? AND c.role=? ORDER BY c.chapter"""
            )
            .use { s ->
                s.setLong(1, book)
                s.setString(2, role)
                s.executeQuery().use { rows ->
                    buildList { while (rows.next()) add(rows.getInt(1)) }
                }
            }

    @Synchronized
    fun readyChapters(book: Long): List<Int> =
        db.prepareStatement(
                """SELECT c.chapter FROM cues c LEFT JOIN cue_recordings r
            ON c.book=r.book AND c.chapter=r.chapter AND c.id=r.cue
            LEFT JOIN cue_delivery d ON c.book=d.book AND c.chapter=d.chapter AND c.id=d.cue
            WHERE c.book=? GROUP BY c.chapter HAVING COUNT(*)=COUNT(r.current) AND max(coalesce(d.pending,0))=0 ORDER BY c.chapter"""
            )
            .use { s ->
                s.setLong(1, book)
                s.executeQuery().use { rows ->
                    buildList { while (rows.next()) add(rows.getInt(1)) }
                }
            }

    @Synchronized
    fun recordingStats(book: Long?): Pair<Long, Set<String>> {
        val where = if (book == null) "" else " WHERE book=?"
        var cues = 0L
        val versions = linkedSetOf<String>()
        db.prepareStatement("SELECT current,previous FROM cue_recordings$where").use {
            if (book != null) it.setLong(1, book)
            it.executeQuery().use { row ->
                while (row.next()) {
                    cues++
                    versions += row.getString(1)
                    row.getString(2)?.let { versions += it }
                }
            }
        }
        // Draft files occupy storage but do not count as recorded cues.
        versions += db.draftVersions(book)
        return cues to versions
    }

    @Synchronized
    fun recordings(book: Long, chapter: Int): Map<Int, CueRecording> =
        db.prepareStatement(
                """SELECT r.cue,r.current,r.previous,l.ms,s.routing FROM cue_recordings r
                LEFT JOIN recording_scripts s ON r.book=s.book AND r.chapter=s.chapter AND r.cue=s.cue AND r.current=s.version
                LEFT JOIN recording_lengths l ON l.version=r.current WHERE r.book=? AND r.chapter=?"""
            )
            .use { s ->
                s.setLong(1, book)
                s.setInt(2, chapter)
                s.executeQuery().use { r ->
                    buildMap {
                        while (r.next()) put(
                            r.getInt(1),
                            CueRecording(
                                r.getString(2),
                                r.getString(3),
                                r.getLong(4).takeUnless { r.wasNull() },
                                route = r.getString(5)?.ifBlank { null },
                            ),
                        )
                    }
                }
            }

    /**
     * Only the chapter-local saved cue can own a recording. Content hashes identify immutable
     * files.
     */
    @Synchronized
    fun recording(book: Long, chapter: Int, cue: Int): CueRecording =
        db.prepareStatement(
                """SELECT r.current,r.previous,c.role,c.mood,c.pause,c.checked,c.speech,d.spec,d.pending,s.routing FROM cues c LEFT JOIN cue_recordings r
               ON r.book=c.book AND r.chapter=c.chapter AND r.cue=c.id
               LEFT JOIN recording_scripts s ON s.book=r.book AND s.chapter=r.chapter AND s.cue=r.cue AND s.version=r.current
               LEFT JOIN cue_delivery d ON c.book=d.book AND c.chapter=d.chapter AND c.id=d.cue
               WHERE c.book=? AND c.chapter=? AND c.id=?"""
            )
            .use { s ->
                s.setLong(1, book)
                s.setInt(2, chapter)
                s.setInt(3, cue)
                s.executeQuery().use { r ->
                    require(r.next()) { "台词不存在" }
                    CueRecording(
                        r.getString(1),
                        r.getString(2),
                        script =
                            CueEdit(
                                cue,
                                r.getString(3),
                                r.getString(4),
                                r.getDouble(5),
                                r.getBoolean(6),
                                r.getString(7),
                                r.getString(8),
                            ),
                        pending = r.getBoolean(9) && r.getString(1) != null,
                        route = r.getString(10)?.ifBlank { null },
                    )
                }
            }

    /** Private bridge only; rendered drafts are not yet exposed in the editor UI. */
    @Synchronized
    fun editAudioDraft(params: org.json.JSONObject): org.json.JSONObject = db.transaction {
        val book = params.getLong("book")
        val chapter = params.getInt("chapter")
        val cue = params.getInt("id")
        val current = recording(book, chapter, cue)
        val saved = db.audioDraft(book, chapter, cue)
        val action = params.getString("action")
        fun result(draft: AudioDraft?) =
            org.json.JSONObject()
                .put("draft", draft?.json(current.current, current.pending) ?: org.json.JSONObject.NULL)
        if (action == "read") return@transaction result(saved)

        // Every mutating operation compares both draft hashes, so a delayed save, apply
        // or discard cannot overwrite a different draft. A missing expected value is not consent.
        require(params.has("expectedSource") && params.has("expectedRendered")) { "缺少草稿版本" }
        val expectedSource =
            if (params.isNull("expectedSource")) null else params.getString("expectedSource")
        val expectedRendered =
            if (params.isNull("expectedRendered")) null else params.getString("expectedRendered")
        require(saved?.source == expectedSource && saved?.rendered == expectedRendered) {
            "剪辑草稿已变化，请重新打开"
        }
        when (action) {
            "save" -> {
                val next = AudioDraft(params.getString("source"), params.getString("rendered"))
                require(
                    current.current == next.source &&
                        !current.pending &&
                        (saved == null || saved.source == next.source)
                ) {
                    "这句录音已更改，请重新打开后再编辑"
                }
                db.saveAudioDraft(book, chapter, cue, next)
                result(next)
            }
            "discard" -> {
                db.discardAudioDraft(book, chapter, cue)
                result(null)
            }
            "apply" -> {
                require(saved != null && current.current == saved.source && !current.pending) {
                    "这句录音已更改，请重新打开后再编辑"
                }
                val state =
                    setRecording(
                        book,
                        chapter,
                        cue,
                        saved.source,
                        saved.rendered,
                        params.getLong("durationMs"),
                        editAudio = true,
                    )
                db.discardAudioDraft(book, chapter, cue)
                state.json()
            }
            else -> throw IllegalArgumentException("无效的剪辑草稿操作")
        }
    }

    @Synchronized fun <T> recordingBatch(block: () -> T): T = db.transaction(block)

    @Synchronized
    fun setRecording(
        book: Long,
        chapter: Int,
        cue: Int,
        expected: String?,
        next: String,
        durationMs: Long?,
        restore: Boolean = false,
        editAudio: Boolean = false,
        expectedScript: CueEdit? = null,
        route: String = "",
        draft: CueEdit? = null,
    ): CueRecording = db.transaction {
        require(recordingVersion.matches(next)) { "录音版本无效" }
        val before = recording(book, chapter, cue)
        require(before.current == expected) { "录音已更新，请重试" }
        require(expectedScript == null || before.script == expectedScript) { "台本已变更，请核对后重试" }
        require(!restore || next == before.previous) { "上一版录音已变更" }
        if (restore) db.checkRestoreMode(book, chapter, cue, before.current, next)
        val applied = draft?.withPriorDraft(before.script)
        if (applied != null) {
            require(!restore && !editAudio && expectedScript != null) { "无效的重配修订" }
            applied.checkTranslation()
            db.applyRecordedDraft(book, chapter, cue, applied)
            db.setDelivery(book, chapter, cue, applied.delivery)
        }
        db.resetPending(book, chapter, cue)
        val delivery = applied?.delivery ?: before.script?.delivery
        val routing =
            if (delivery == null) route
            else
                (if (route.isEmpty()) org.json.JSONObject() else org.json.JSONObject(route))
                    .put("delivery", org.json.JSONObject(delivery))
                    .toString()
        if (durationMs != null) {
            require(durationMs in 0..86_400_000L) { "录音时长无效" }
            db.prepareStatement("INSERT OR IGNORE INTO recording_lengths(version,ms) VALUES(?,?)")
                .use {
                    it.setString(1, next)
                    it.setLong(2, durationMs)
                    it.executeUpdate()
                }
        }
        if (next == before.current) {
            if (!editAudio && !restore && (routing.isNotEmpty() || draft != null))
                db.saveRecordingScript(
                    book,
                    chapter,
                    cue,
                    next,
                    before.previous,
                    false,
                    false,
                    routing,
                )
            return@transaction before.copy(
                script = applied,
                pending = false,
                route =
                    if (!restore && !editAudio && routing.isNotEmpty()) routing else before.route,
            )
        }
        db.prepareStatement(
                """INSERT INTO cue_recordings(book,chapter,cue,current,previous) VALUES(?,?,?,?,?)
                   ON CONFLICT(book,chapter,cue) DO UPDATE SET current=excluded.current,previous=excluded.previous"""
            )
            .use { s ->
                s.setLong(1, book)
                s.setInt(2, chapter)
                s.setInt(3, cue)
                s.setString(4, next)
                s.setString(5, before.current)
                s.executeUpdate()
            }
        val restored =
            db.saveRecordingScript(
                book,
                chapter,
                cue,
                next,
                before.current,
                restore,
                editAudio,
                routing,
            )
        if (restored) db.restoreDelivery(book, chapter, cue, next)
        val saved = if (restore || editAudio) recording(book, chapter, cue) else null
        CueRecording(
            next,
            before.current,
            script = if (restored) saved?.script else applied,
            route = if (saved == null) routing.ifBlank { null } else saved.route,
        )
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
