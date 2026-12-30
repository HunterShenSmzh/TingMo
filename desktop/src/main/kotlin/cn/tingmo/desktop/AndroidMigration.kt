package cn.tingmo.desktop

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import org.json.JSONObject

internal fun Connection.mobileBooks(count: Int) {
    createStatement().use { s ->
        fun checkRows(sql: String) = s.executeQuery(sql).use { require(!it.next()) }
        checkRows("SELECT 1 FROM m_books WHERE id<=0 OR trim(name)=''")
        checkRows("SELECT 1 FROM m_chapters WHERE id<=0 OR num NOT BETWEEN 1 AND 1000000")
        checkRows(
            "SELECT 1 FROM m_lines WHERE num NOT BETWEEN 1 AND 1000000 OR mood NOT BETWEEN 0 AND 9 OR pause<0"
        )
        checkRows("SELECT 1 FROM m_lines l LEFT JOIN m_chapters c ON l.ch=c.id WHERE c.id IS NULL")
        checkRows(
            "SELECT 1 FROM m_reading r LEFT JOIN m_chapters c ON c.id=r.ch WHERE c.id IS NULL OR c.book<>r.book"
        )
        checkRows(
            "SELECT 1 FROM m_bookmarks b LEFT JOIN m_chapters c ON c.id=b.ch WHERE c.id IS NULL"
        )
        checkRows(
            """SELECT b.id FROM m_books b LEFT JOIN m_chapters c ON b.id=c.book
            GROUP BY b.id HAVING count(c.id)=0 OR max(c.num)<>count(c.id)"""
        )
        val inserted =
            s.executeUpdate(
                """INSERT INTO books(id,title,format,fingerprint)
            SELECT id,substr(name,1,240),substr(format,1,80),'m-'||id FROM m_books"""
            )
        require(inserted == count)
        s.execute(
            """INSERT INTO chapters(book,num,title,body)
            SELECT book,num,title,body FROM m_chapters ORDER BY book,num"""
        )
        // Keep empty groups too. Only the first assignment is mirrored in the legacy field.
        checkRows("SELECT 1 FROM m_shelf_groups WHERE id<=0 OR trim(name)='' OR length(name)>120")
        checkRows("SELECT 1 FROM m_shelf_details WHERE length(description)>4000")
        s.execute("INSERT INTO shelf_groups(id,name) SELECT id,trim(name) FROM m_shelf_groups")
        s.execute("INSERT INTO shelf_members(book,grp) SELECT book,grp FROM m_shelf_members")
        s.execute(
            """INSERT INTO shelf_descriptions(book,description)
            SELECT book,description FROM m_shelf_details WHERE description<>''"""
        )
        s.execute(
            """INSERT INTO book_details(book,author,group_name,series,volume,pinned,hidden)
            SELECT b.id,substr(b.author,1,120),
            coalesce((SELECT g.name FROM shelf_members member
              JOIN shelf_groups g ON member.grp=g.id WHERE member.book=b.id ORDER BY g.id LIMIT 1),''),
            coalesce(substr(series.title,1,80),''),coalesce(v.ord+1,0),coalesce(d.pinned,0),0
            FROM m_books b LEFT JOIN m_shelf_details d ON d.book=b.id
            LEFT JOIN m_series_books v ON v.book=b.id LEFT JOIN m_series series ON series.id=v.sid"""
        )
        s.execute(
            """INSERT INTO reading(book,chapter,visited)
            SELECT b.id,coalesce(c.num,1),max(coalesce(r.opened,0),b.recent)
            FROM m_books b LEFT JOIN m_reading r ON r.book=b.id LEFT JOIN m_chapters c ON c.id=r.ch"""
        )
        s.execute(
            """INSERT INTO workspace(id,book)
            SELECT 1,r.book FROM reading r JOIN book_details d ON r.book=d.book
            WHERE d.hidden=0 ORDER BY r.visited DESC,r.book DESC LIMIT 1"""
        )
    }
    copySourceLinks(mobile = true)
    // Match the desktop importer's identity algorithm, including UTF-8 byte lengths.
    val seen = mutableSetOf<String>()
    val digest = MessageDigest.getInstance("SHA-256")
    prepareStatement("UPDATE books SET fingerprint=? WHERE id=?").use { update ->
        var id = 0L
        fun finish() {
            if (id == 0L) return
            val hash = HexFormat.of().formatHex(digest.digest())
            update.setString(1, if (seen.add(hash)) hash else "$hash-$id")
            update.setLong(2, id)
            update.executeUpdate()
        }
        createStatement().use { s ->
            s.executeQuery("SELECT book,title,body,num FROM m_chapters ORDER BY book,num").use { r
                ->
                prepareStatement(ADD_UNITS).use { units ->
                    while (r.next()) {
                        if (id != r.getLong(1)) {
                            finish()
                            id = r.getLong(1)
                        }
                        for (field in 2..3) {
                            val text = r.getString(field)
                            if (field == 3) units.rememberUnits(id, r.getInt(4), text.length)
                            val raw = text.toByteArray()
                            digest.update(ByteBuffer.allocate(4).putInt(raw.size).array())
                            digest.update(raw)
                        }
                    }
                    finish()
                }
            }
        }
    }
    // Reading/bookmark offsets use Kotlin UTF-16, not SQLite code-point counts.
    for (reading in listOf(true, false)) {
        val rows = if (reading) "m_reading" else "m_bookmarks"
        val columns = if (reading) "" else ",r.quote,r.note"
        val insert =
            if (reading) "positions(book,chapter,offset,units)"
            else "bookmarks(book,chapter,offset,label)"
        val update =
            if (reading) " ON CONFLICT(book,chapter) DO UPDATE SET offset=excluded.offset" else ""
        prepareStatement("INSERT INTO $insert VALUES(?,?,?,?)$update").use { write ->
            prepareStatement("INSERT INTO bookmark_notes(book,chapter,offset,note) VALUES(?,?,?,?)")
                .use { note ->
                    createStatement().use { s ->
                        s.executeQuery(
                                """SELECT c.book,c.num,c.body,r.anchor$columns FROM $rows r
                        JOIN m_chapters c ON r.ch=c.id"""
                            )
                            .use { r ->
                                while (r.next()) {
                                    val body = r.getString(3)
                                    val offset =
                                        validOffset(
                                            body,
                                            r.getLong(4).coerceIn(0, body.length.toLong()).toInt(),
                                        )
                                    fun bind(q: java.sql.PreparedStatement) {
                                        q.setLong(1, r.getLong(1))
                                        q.setInt(2, r.getInt(2))
                                        q.setInt(3, offset)
                                    }
                                    bind(write)
                                    if (reading) write.setInt(4, body.length)
                                    else write.setString(4, r.getString(5))
                                    write.executeUpdate()
                                    if (!reading && r.getString(6).isNotEmpty()) {
                                        bind(note)
                                        note.setString(4, r.getString(6))
                                        note.executeUpdate()
                                    }
                                }
                            }
                    }
                }
        }
    }
}

private val mobileMoods = listOf("平静", "喜悦", "愤怒", "悲伤", "恐惧", "惊讶", "低语", "紧张", "温柔", "疑问")

/**
 * A phone may contain a partially analysed chapter. Keep verified source spans and fill only the
 * missing text with desktop drafts; never bind an old clip by row number.
 */
internal fun Connection.mobileCues(art: ChapterArt, summary: JSONObject) {
    createStatement().use {
        it.execute(
            """CREATE TEMP TABLE m_match(ch INTEGER,num INTEGER,book INTEGER,chapter INTEGER,
            cue INTEGER,start INTEGER,clip TEXT,PRIMARY KEY(ch,num))"""
        )
    }
    var imported = 0
    var skipped = 0
    var translations = 0
    val drafts =
        prepareStatement(
            """INSERT INTO cues(book,chapter,id,start,end,role,mood,pause,checked,speech)
        VALUES(?,?,?,?,?,?,?,?,0,?)"""
        )
    val mapping = prepareStatement("INSERT INTO m_match VALUES(?,?,?,?,?,?,?)")
    val lines =
        prepareStatement(
            """SELECT l.num,l.source,l.role,l.mood,l.pause,l.speech,l.clip,coalesce(m.start_at,-1),
            l.lang,coalesce(m.hints,''),d.target,d.words
        FROM m_lines l LEFT JOIN m_cue_meta m ON m.ch=l.ch AND m.num=l.num
        LEFT JOIN m_dub_lines d ON d.ch=l.ch AND d.num=l.num WHERE l.ch=? ORDER BY l.num"""
        )
    try {
        createStatement().use { s ->
            s.executeQuery(
                    """SELECT c.id,c.book,c.num,c.body,d.mode FROM m_chapters c
                LEFT JOIN m_dub_chapters d ON d.ch=c.id
                WHERE EXISTS(SELECT 1 FROM m_lines WHERE ch=c.id) ORDER BY book,num"""
                )
                .use { chapter ->
                    while (chapter.next()) {
                        val ch = chapter.getLong(1)
                        val book = chapter.getLong(2)
                        val number = chapter.getInt(3)
                        val body = art.withoutNotes(book, number, chapter.getString(4))
                        val language = mobileTargets(chapter.getString(5))
                        var id = 0
                        var offset = 0
                        fun append(cue: DesktopCue, at: Int = 0) {
                            drafts.setLong(1, book)
                            drafts.setInt(2, number)
                            drafts.setInt(3, ++id)
                            drafts.setInt(4, at + cue.start)
                            drafts.setInt(5, at + cue.end)
                            drafts.setString(6, cue.role)
                            drafts.setString(7, cue.mood)
                            drafts.setDouble(8, cue.pause)
                            drafts.setString(9, cue.speech)
                            drafts.executeUpdate()
                        }
                        fun fill(end: Int) {
                            if (end > offset)
                                for (cue in splitCues(body.substring(offset, end))) append(
                                    cue,
                                    offset,
                                )
                        }
                        lines.setLong(1, ch)
                        lines.executeQuery().use { r ->
                            var work = 0L
                            while (r.next()) {
                                val source = r.getString(2)
                                val hint = r.getInt(8)
                                val start =
                                    when {
                                        source.isBlank() -> -1
                                        hint >= offset && body.startsWith(source, hint) -> hint
                                        work > 16L * MOBILE_MB -> -1
                                        else ->
                                            body.indexOf(source, offset).also {
                                                work +=
                                                    if (it < 0) body.length - offset
                                                    else it - offset
                                            }
                                    }
                                if (start < 0) {
                                    skipped++
                                    continue
                                }
                                fill(start)
                                offset = start + source.length
                                val role = r.getString(3).ifBlank { "旁白" }
                                val manual = r.getString(6)
                                val target = r.getString(11)
                                val machine = language?.draft(role, "", target, r.getString(12))
                                val draft = machine?.takeIf { manual.isBlank() }
                                if (draft != null) translations++
                                val cue =
                                    DesktopCue(
                                        id + 1,
                                        start,
                                        offset,
                                        source,
                                        role,
                                        mobileMoods[r.getInt(4)],
                                        minOf(r.getLong(5), 100L) / 10.0,
                                        speech = draft ?: manual,
                                    )
                                append(cue)
                                val spec =
                                    mobileDelivery(
                                        r.getString(9),
                                        r.getString(10),
                                        source,
                                        cue.speech,
                                    )
                                if (machine != null) {
                                    val settings =
                                        spec?.let { JSONObject(it) }
                                            ?: JSONObject().put("language", "")
                                    val translation =
                                        JSONObject()
                                            .put("words", machine)
                                            .put("target", target)
                                            .put("sourceLanguage", settings.getString("language"))
                                            .put("use", if (draft != null) "auto" else "manual")
                                    if (draft != null) settings.put("language", target)
                                    settings.put("translation", translation)
                                    setDelivery(
                                        book,
                                        number,
                                        id,
                                        JSONObject().put("delivery", settings).delivery(),
                                    )
                                } else if (spec != null) setDelivery(book, number, id, spec)
                                mapping.setLong(1, ch)
                                mapping.setInt(2, r.getInt(1))
                                mapping.setLong(3, book)
                                mapping.setInt(4, number)
                                mapping.setInt(5, id)
                                mapping.setInt(6, start)
                                mapping.setString(7, r.getString(7))
                                mapping.executeUpdate()
                                imported++
                            }
                            fill(body.length)
                        }
                    }
                }
        }
    } finally {
        lines.close()
        mapping.close()
        drafts.close()
    }
    createStatement().use {
        it.execute("CREATE INDEX m_match_clip ON m_match(clip)")
        it.execute(
            """INSERT INTO cue_flags(book,chapter,cue,note,updated)
            SELECT m.book,m.chapter,m.cue,substr(l.source,1,55),f.created FROM m_cue_flags f
            JOIN m_match m ON m.ch=f.ch AND m.num=f.num JOIN m_lines l ON l.ch=f.ch AND l.num=f.num"""
        )
    }
    summary.put("scripts", imported).put("unmatched", skipped).put("translations", translations)
}
