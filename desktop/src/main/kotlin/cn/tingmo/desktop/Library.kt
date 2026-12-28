package cn.tingmo.desktop

import cn.tingmo.app.MAX_BOOK_BYTES
import cn.tingmo.app.openText
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager

internal data class Book(val id: Long, val title: String, val format: String, val count: Int)
internal data class Chapter(val number: Int, val title: String)
internal data class Reading(val chapter: Int, val offset: Int)
internal data class Passage(val chapter: Chapter, val body: String, val offset: Int)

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
                val version = it.executeQuery("PRAGMA user_version").use { r -> r.next(); r.getInt(1) }
                require(version in 0..1) { "书库由更新版本创建，请更新听墨" }
                if (version == 0) transaction {
                    it.execute("""CREATE TABLE books(id INTEGER PRIMARY KEY, title TEXT NOT NULL,
                        format TEXT NOT NULL, fingerprint TEXT NOT NULL UNIQUE)""")
                    it.execute("""CREATE TABLE chapters(book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
                        num INTEGER NOT NULL, title TEXT NOT NULL, body TEXT NOT NULL, PRIMARY KEY(book,num))""")
                    it.execute("""CREATE TABLE reading(book INTEGER PRIMARY KEY, chapter INTEGER NOT NULL,
                        offset INTEGER NOT NULL, FOREIGN KEY(book,chapter) REFERENCES chapters(book,num) ON DELETE CASCADE)""")
                    it.execute("""CREATE TABLE workspace(id INTEGER PRIMARY KEY CHECK(id=1),
                        book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE)""")
                    it.execute("PRAGMA user_version=1")
                }
            }
        } catch (e: Throwable) {
            db.close()
            throw e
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

    /** Snapshot the bounded source before the parser's scan and replay; never depend on its path after import. */
    @Synchronized
    fun importTxt(source: File, encoding: String = "自动"): Long {
        require(source.isFile && source.extension.equals("txt", ignoreCase = true)) { "请选择 TXT 文件" }
        require(source.length() in 1..MAX_BOOK_BYTES) { "请选择 64 MB 以内的非空文件" }
        val snapshot = Files.createTempFile(dir.toPath(), "txt-", ".tmp").toFile()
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
            val parsed = openText(snapshot, source.nameWithoutExtension.ifBlank { "无题" }, encoding, null)
            // Content identity matches the normalized chapter sequence, not filename or a displayed heading.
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
                val existing = db.prepareStatement("SELECT id FROM books WHERE fingerprint=?").use { s ->
                    s.setString(1, hash)
                    s.executeQuery().use { if (it.next()) it.getLong(1) else null }
                }
                if (existing != null) return@transaction existing
                db.prepareStatement("INSERT INTO books(title,format,fingerprint) VALUES(?,?,?)").use {
                    it.setString(1, parsed.title)
                    it.setString(2, parsed.format)
                    it.setString(3, hash)
                    it.executeUpdate()
                }
                val id = db.createStatement().use { s ->
                    s.executeQuery("SELECT last_insert_rowid()").use { r -> r.next(); r.getLong(1) }
                }
                db.prepareStatement("INSERT INTO chapters(book,num,title,body) VALUES(?,?,?,?)").use { s ->
                    var number = 0
                    parsed.forEachPart { part ->
                        s.setLong(1, id)
                        s.setInt(2, ++number)
                        s.setString(3, part.name)
                        s.setString(4, part.body)
                        s.executeUpdate()
                    }
                }
                id
            }
        } finally {
            Files.deleteIfExists(snapshot.toPath())
        }
    }

    @Synchronized
    fun books(): List<Book> = db.createStatement().use { s ->
        s.executeQuery("""SELECT b.id,b.title,b.format,count(c.num)
            FROM books b JOIN chapters c ON c.book=b.id GROUP BY b.id ORDER BY b.id DESC""").use { r ->
            buildList { while (r.next()) add(Book(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4))) }
        }
    }

    @Synchronized
    fun activeBook(): Long? = db.createStatement().use { s ->
        s.executeQuery("SELECT book FROM workspace WHERE id=1").use { if (it.next()) it.getLong(1) else null }
    }

    @Synchronized
    fun markOpened(book: Long) {
        db.prepareStatement("""INSERT INTO workspace(id,book) VALUES(1,?)
            ON CONFLICT(id) DO UPDATE SET book=excluded.book""").use {
            it.setLong(1, book)
            it.executeUpdate()
        }
    }

    @Synchronized
    fun chapters(book: Long): List<Chapter> = db.prepareStatement("SELECT num,title FROM chapters WHERE book=? ORDER BY num").use { s ->
        s.setLong(1, book)
        s.executeQuery().use { r -> buildList { while (r.next()) add(Chapter(r.getInt(1), r.getString(2))) } }
    }

    @Synchronized
    fun reading(book: Long): Reading = db.prepareStatement("SELECT chapter,offset FROM reading WHERE book=?").use { s ->
        s.setLong(1, book)
        s.executeQuery().use { if (it.next()) Reading(it.getInt(1), it.getInt(2)) else Reading(1, 0) }
    }

    @Synchronized
    fun passage(book: Long, number: Int): Passage = db.prepareStatement("SELECT title,body FROM chapters WHERE book=? AND num=?").use { s ->
        s.setLong(1, book); s.setInt(2, number)
        s.executeQuery().use { r ->
            require(r.next()) { "章节不存在" }
            val body = r.getString(2)
            val saved = reading(book)
            Passage(Chapter(number, r.getString(1)), body, if (saved.chapter == number) validOffset(body, saved.offset) else 0)
        }
    }

    @Synchronized
    fun saveReading(book: Long, number: Int, offset: Int): Reading {
        val body = passage(book, number).body
        val anchor = validOffset(body, offset)
        db.prepareStatement("""INSERT INTO reading(book,chapter,offset) VALUES(?,?,?)
            ON CONFLICT(book) DO UPDATE SET chapter=excluded.chapter,offset=excluded.offset""").use {
            it.setLong(1, book); it.setInt(2, number); it.setInt(3, anchor)
            it.executeUpdate()
        }
        return Reading(number, anchor)
    }

    @Synchronized
    override fun close() = db.close()
}

internal fun validOffset(body: String, offset: Int): Int {
    val at = offset.coerceIn(0, body.length)
    return if (at > 0 && at < body.length && body[at].isLowSurrogate() && body[at - 1].isHighSurrogate()) at - 1 else at
}
