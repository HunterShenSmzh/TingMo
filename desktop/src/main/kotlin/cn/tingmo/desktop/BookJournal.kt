package cn.tingmo.desktop

import java.sql.Connection
import java.sql.ResultSet

internal data class BookDetails(
    val author: String = "",
    val group: String = "",
    val series: String = "",
    val volume: Int = 0,
    val pinned: Boolean = false,
    val hidden: Boolean = false,
    val groups: List<String> = listOf(group).filter(String::isNotEmpty),
    val description: String = "",
)

internal data class Selection(val chapter: Int, val id: Int)

internal data class Listening(
    val chapter: Int,
    val id: Int,
    val ms: Long,
    val offset: Int,
    val version: String?,
    val updated: Long,
)

internal data class CueFlag(
    val chapter: Int,
    val id: Int,
    val offset: Int,
    val note: String,
    val updated: Long,
)

internal data class SearchHit(
    val chapter: Int,
    val title: String,
    val offset: Int,
    val label: String,
)

internal data class NotebookEntry(
    val book: Long,
    val title: String,
    val chapter: Int,
    val heading: String,
    val offset: Int,
    val label: String,
    val note: String,
)

internal fun ResultSet.listening() =
    Listening(
        getInt("listen_chapter"),
        getInt("listen_id"),
        getLong("ms"),
        getInt("listen_offset"),
        getString("version"),
        getLong("updated"),
    )

internal inline fun <T> Connection.transaction(block: () -> T): T {
    // Multi-take writes own their outer transaction. Never publish the first cue
    // if another member of the group has changed in the meantime.
    if (!autoCommit) return block()
    autoCommit = false
    try {
        val result = block()
        commit()
        return result
    } catch (e: Throwable) {
        rollback()
        throw e
    } finally {
        autoCommit = true
    }
}

/**
 * Each row references a stable book / chapter / cue. No operation here moves the reading cursor.
 */
internal class BookJournal(private val db: Connection) {
    init {
        // All additions are optional for legacy schema-2 readers. No old rows need to be rewritten.
        db.transaction {
            db.createStatement().use {
                it.execute(
                    """CREATE TABLE IF NOT EXISTS book_details(
                        book INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
                        author TEXT NOT NULL, group_name TEXT NOT NULL, series TEXT NOT NULL,
                        volume INTEGER NOT NULL, pinned INTEGER NOT NULL, hidden INTEGER NOT NULL)"""
                )
                it.execute(
                    """CREATE TABLE IF NOT EXISTS bookmark_notes(
                        book INTEGER NOT NULL, chapter INTEGER NOT NULL, offset INTEGER NOT NULL,
                        note TEXT NOT NULL, PRIMARY KEY(book,chapter,offset),
                        FOREIGN KEY(book,chapter,offset) REFERENCES bookmarks(book,chapter,offset) ON DELETE CASCADE)"""
                )
                it.execute(
                    """CREATE TABLE IF NOT EXISTS recording_lengths(
                        version TEXT PRIMARY KEY, ms INTEGER NOT NULL)"""
                )
                it.execute(
                    """CREATE TABLE IF NOT EXISTS studio_positions(
                        seq INTEGER PRIMARY KEY, book INTEGER NOT NULL, chapter INTEGER NOT NULL, cue INTEGER NOT NULL,
                        UNIQUE(book,chapter),
                        FOREIGN KEY(book,chapter,cue) REFERENCES cues(book,chapter,id) ON DELETE CASCADE)"""
                )
                it.execute("CREATE INDEX IF NOT EXISTS studio_book ON studio_positions(book,seq)")
                it.execute(
                    """CREATE TABLE IF NOT EXISTS listening(
                        book INTEGER PRIMARY KEY, chapter INTEGER NOT NULL, cue INTEGER NOT NULL,
                        ms INTEGER NOT NULL, offset INTEGER NOT NULL, version TEXT, updated INTEGER NOT NULL,
                        FOREIGN KEY(book,chapter,cue) REFERENCES cues(book,chapter,id) ON DELETE CASCADE)"""
                )
                it.execute(
                    """CREATE TABLE IF NOT EXISTS listen_history(
                        seq INTEGER PRIMARY KEY, book INTEGER NOT NULL, chapter INTEGER NOT NULL,
                        cue INTEGER NOT NULL, ms INTEGER NOT NULL, offset INTEGER NOT NULL,
                        version TEXT, updated INTEGER NOT NULL,
                        FOREIGN KEY(book,chapter,cue) REFERENCES cues(book,chapter,id) ON DELETE CASCADE)"""
                )
                it.execute("CREATE INDEX IF NOT EXISTS listen_book ON listen_history(book,seq)")
                it.execute(
                    """CREATE TABLE IF NOT EXISTS cue_flags(
                        book INTEGER NOT NULL, chapter INTEGER NOT NULL, cue INTEGER NOT NULL,
                        note TEXT NOT NULL, updated INTEGER NOT NULL, PRIMARY KEY(book,chapter,cue),
                        FOREIGN KEY(book,chapter,cue) REFERENCES cues(book,chapter,id) ON DELETE CASCADE)"""
                )
            }
            db.createShelfGroups()
        }
    }

    fun putDetails(book: Long, details: BookDetails) = db.transaction {
        db.prepareStatement(
                """INSERT INTO book_details(book,author,group_name,series,volume,pinned,hidden) VALUES(?,?,?,?,?,?,?)
                ON CONFLICT(book) DO UPDATE SET author=excluded.author,group_name=excluded.group_name,
                series=excluded.series,volume=excluded.volume,pinned=excluded.pinned,hidden=excluded.hidden"""
            )
            .use {
                it.setLong(1, book)
                it.setString(2, details.author)
                it.setString(3, details.group)
                it.setString(4, details.series)
                it.setInt(5, details.volume)
                it.setBoolean(6, details.pinned)
                it.setBoolean(7, details.hidden)
                it.executeUpdate()
            }
        db.writeMemberships(book, details.groups)
        db.writeDescription(book, details.description)
    }

    fun saveStudio(book: Long, selection: Selection) {
        // The SELECT prevents inserting a position for a cue from a different book or chapter.
        db.prepareStatement(
                """INSERT OR REPLACE INTO studio_positions(book,chapter,cue)
                SELECT book,chapter,id FROM cues WHERE book=? AND chapter=? AND id=?"""
            )
            .use {
                it.setLong(1, book)
                it.setInt(2, selection.chapter)
                it.setInt(3, selection.id)
                require(it.executeUpdate() == 1) { "台词不存在" }
            }
    }

    fun studio(book: Long, chapter: Int): Selection? =
        db.prepareStatement("SELECT cue FROM studio_positions WHERE book=? AND chapter=?").use {
            it.setLong(1, book)
            it.setInt(2, chapter)
            it.executeQuery().use { row ->
                if (row.next()) Selection(chapter, row.getInt(1)) else null
            }
        }

    fun saveListening(
        book: Long,
        chapter: Int,
        id: Int,
        ms: Long,
        offset: Int?,
        version: String?,
        history: Boolean,
    ): Listening = db.transaction {
        require(ms in 0..86_400_000L) { "无效的收听时间" }
        require(version == null || recordingVersion.matches(version)) { "录音版本无效" }
        val anchor =
            db.prepareStatement(
                    """SELECT c.start,c.end,h.body FROM cues c JOIN chapters h ON c.book=h.book AND c.chapter=h.num
                WHERE c.book=? AND c.chapter=? AND c.id=?"""
                )
                .use {
                    it.setLong(1, book)
                    it.setInt(2, chapter)
                    it.setInt(3, id)
                    it.executeQuery().use { row ->
                        require(row.next()) { "台词不存在" }
                        val start = row.getInt(1)
                        if (offset == null || offset !in start until row.getInt(2)) start
                        else validOffset(row.getString(3), offset)
                    }
                }
        val updated = System.currentTimeMillis()
        db.prepareStatement(
                """INSERT INTO listening(book,chapter,cue,ms,offset,version,updated) VALUES(?,?,?,?,?,?,?)
                ON CONFLICT(book) DO UPDATE SET chapter=excluded.chapter,cue=excluded.cue,ms=excluded.ms,
                offset=excluded.offset,version=excluded.version,updated=excluded.updated"""
            )
            .use {
                it.setLong(1, book)
                it.setInt(2, chapter)
                it.setInt(3, id)
                it.setLong(4, ms)
                it.setInt(5, anchor)
                it.setString(6, version)
                it.setLong(7, updated)
                it.executeUpdate()
            }
        if (history) {
            // Like the Android ListeningLog, keep explicit jumps only, newest 30 per book.
            db.prepareStatement(
                    """INSERT INTO listen_history(book,chapter,cue,ms,offset,version,updated)
                    SELECT book,chapter,cue,ms,offset,version,updated FROM listening WHERE book=?"""
                )
                .use {
                    it.setLong(1, book)
                    it.executeUpdate()
                }
            db.prepareStatement(
                    """DELETE FROM listen_history WHERE seq IN (
                    SELECT seq FROM listen_history WHERE book=? ORDER BY seq DESC LIMIT -1 OFFSET 30)"""
                )
                .use {
                    it.setLong(1, book)
                    it.executeUpdate()
                }
        }
        Listening(chapter, id, ms, anchor, version, updated)
    }

    fun history(book: Long): List<Listening> =
        db.prepareStatement(
                """SELECT chapter AS listen_chapter,cue AS listen_id,ms,offset AS listen_offset,version,updated
                FROM listen_history WHERE book=? ORDER BY seq DESC"""
            )
            .use {
                it.setLong(1, book)
                it.executeQuery().use { r -> buildList { while (r.next()) add(r.listening()) } }
            }

    fun flagCue(book: Long, chapter: Int, cue: Int, note: String?) {
        if (note == null) {
            db.prepareStatement("DELETE FROM cue_flags WHERE book=? AND chapter=? AND cue=?").use {
                it.setLong(1, book)
                it.setInt(2, chapter)
                it.setInt(3, cue)
                it.executeUpdate()
            }
        } else {
            db.prepareStatement(
                    """INSERT INTO cue_flags(book,chapter,cue,note,updated)
                    SELECT book,chapter,id,?,? FROM cues WHERE book=? AND chapter=? AND id=?
                    ON CONFLICT(book,chapter,cue) DO UPDATE SET note=excluded.note,updated=excluded.updated"""
                )
                .use {
                    it.setString(1, note)
                    it.setLong(2, System.currentTimeMillis())
                    it.setLong(3, book)
                    it.setInt(4, chapter)
                    it.setInt(5, cue)
                    require(it.executeUpdate() == 1) { "台词不存在" }
                }
        }
    }

    fun flags(book: Long): List<CueFlag> =
        db.prepareStatement(
                """SELECT f.chapter,f.cue,c.start,f.note,f.updated FROM cue_flags f
                JOIN cues c ON c.book=f.book AND c.chapter=f.chapter AND c.id=f.cue
                WHERE f.book=? ORDER BY f.updated DESC,f.chapter,f.cue"""
            )
            .use {
                it.setLong(1, book)
                it.executeQuery().use { r ->
                    buildList {
                        while (r.next()) add(
                            CueFlag(
                                r.getInt(1),
                                r.getInt(2),
                                r.getInt(3),
                                r.getString(4),
                                r.getLong(5),
                            )
                        )
                    }
                }
            }

    fun roles(book: Long): List<Pair<String, Int>> =
        db.prepareStatement(
                """SELECT role,count(*) AS n FROM cues WHERE book=? GROUP BY role ORDER BY n DESC,role"""
            )
            .use {
                it.setLong(1, book)
                it.executeQuery().use { r ->
                    buildList { while (r.next()) add(r.getString(1) to r.getInt(2)) }
                }
            }

    // Scan one chapter at a time. SQLite's instr/substr count code points rather than UTF-16 units.
    fun search(book: Long, query: String, limit: Int): List<SearchHit> {
        val word = query.trim()
        if (word.isEmpty()) return emptyList()
        val hits = mutableListOf<SearchHit>()
        db.prepareStatement("SELECT num,title,body FROM chapters WHERE book=? ORDER BY num").use { s
            ->
            s.setLong(1, book)
            s.executeQuery().use { r ->
                while (r.next()) {
                    val body = r.getString(3)
                    var at = body.indexOf(word, ignoreCase = true)
                    while (at >= 0) {
                        val start = validOffset(body, at - 20)
                        val end = validOffset(body, at + word.length + 32)
                        val label = body.substring(start, end).replace('\n', ' ')
                        hits += SearchHit(r.getInt(1), r.getString(2), at, label)
                        if (hits.size >= limit) return hits
                        at = body.indexOf(word, at + word.length, ignoreCase = true)
                    }
                }
            }
        }
        return hits
    }

    fun notebook(query: String, start: Int): List<NotebookEntry> =
        db.prepareStatement(
                """SELECT b.id,b.title,m.chapter,c.title,m.offset,m.label,coalesce(n.note,'')
               FROM bookmarks m JOIN books b ON b.id=m.book
               JOIN chapters c ON c.book=m.book AND c.num=m.chapter
               LEFT JOIN bookmark_notes n ON n.book=m.book AND n.chapter=m.chapter AND n.offset=m.offset
               WHERE instr(lower(b.title||char(10)||c.title||char(10)||m.label||char(10)||coalesce(n.note,'')), lower(?))>0
               ORDER BY b.id DESC,m.chapter,m.offset LIMIT 101 OFFSET ?"""
            )
            .use { s ->
                s.setString(1, query.trim())
                s.setInt(2, start.coerceAtLeast(0))
                s.executeQuery().use { r ->
                    buildList {
                        while (r.next()) add(
                            NotebookEntry(
                                r.getLong(1),
                                r.getString(2),
                                r.getInt(3),
                                r.getString(4),
                                r.getInt(5),
                                r.getString(6),
                                r.getString(7),
                            )
                        )
                    }
                }
            }
}

internal val recordingVersion = Regex("[0-9a-f]{64}")
