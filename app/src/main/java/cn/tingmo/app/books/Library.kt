package cn.tingmo.app

import android.content.*
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.content.contentValuesOf
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray

class Library(private val context: Context) :
    SQLiteOpenHelper(context, "tingmo.db", null, VERSION) {
    companion object {
        const val VERSION = 22
    }

    internal fun hubSession(settings: HubSettings) = HubSession(context, settings)
    internal val sampleContext: Context get() = context.applicationContext
    internal val fishDrafts get() = File(context.noBackupFilesDir, "fish-design")

    val changes = MutableStateFlow(0)

    fun changed() = changes.update { it + 1 }

    private val directory = File(context.filesDir, "audio")

    // Protect a recording from the cache lookup through publication or removal.
    // Never lock SQLiteOpenHelper itself here. A writer can re-enter it during a transaction.
    internal val recordingLock = Any()

    fun file(hash: String): File {
        require(hash.matches(Regex("[0-9a-f]{64}")))
        val wav = File(directory, "$hash.wav")
        return if (wav.exists()) wav else File(directory, "$hash.mp3")
    }

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (db.isReadOnly) return
        db.execSQL("CREATE INDEX IF NOT EXISTS history_files ON cue_history(clip)")
        db.execSQL("CREATE INDEX IF NOT EXISTS mp3_sources ON mp3_parts(original)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS auto_mp3(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ch INTEGER NOT NULL UNIQUE REFERENCES chapters(id) ON DELETE CASCADE)"""
        )
    }

    internal val autoMp3 by lazy { AutoMp3(this) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE books(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT,author TEXT,format TEXT,identity TEXT UNIQUE,
            recent INTEGER,chapter INTEGER DEFAULT 0,line INTEGER DEFAULT 1,offset INTEGER DEFAULT 0)"""
        )
        db.execSQL(
            """CREATE TABLE chapters(id INTEGER PRIMARY KEY AUTOINCREMENT,book INTEGER REFERENCES books(id) ON DELETE CASCADE,
            num INTEGER,title TEXT,body TEXT,chars INTEGER,total INTEGER DEFAULT 0,marked INTEGER DEFAULT 0,
            ready INTEGER DEFAULT 0,duration INTEGER DEFAULT 0,queue INTEGER DEFAULT 0,error TEXT DEFAULT '', UNIQUE(book,num))"""
        )
        db.execSQL(
            """CREATE TABLE roles(book INTEGER REFERENCES books(id) ON DELETE CASCADE,name TEXT,gender TEXT,age TEXT,
            style TEXT,aliases TEXT,voice TEXT,locked INTEGER,PRIMARY KEY(book,name))"""
        )
        db.execSQL(
            """CREATE TABLE lines(ch INTEGER REFERENCES chapters(id) ON DELETE CASCADE,num INTEGER,source TEXT,
            role TEXT,mood INTEGER,pause INTEGER,lang TEXT,clip TEXT DEFAULT '',duration INTEGER DEFAULT 0,size INTEGER DEFAULT 0,
            speech TEXT DEFAULT '',PRIMARY KEY(ch,num))"""
        )
        db.execSQL("CREATE INDEX files ON lines(clip)")
        db.execSQL(
            "CREATE TABLE voices(id TEXT PRIMARY KEY,name TEXT,gender TEXT,age TEXT,tags TEXT,accent TEXT,sample TEXT)"
        )
        createLedger(db)
        addReaderTables(db)
        addDirectionTables(db)
        addAudioTables(db)
        addVoiceDesign(db)
        readerTables(db)
        makeQueueTables(db)
        createJournalTables(db)
        createSourceTables(db)
        addBreeze(db)
        addRevoice(db)
        createOriginalTable(db)
        addHubModel(db)
        createLanguageTables(db)
        createCueHistory(db)
        createListeningTables(db)
        createSeriesTables(db)
        createProofTables(db)
        createVoiceLabels(db)
        createShelfAutomation(db)
        createMp3Parts(db)
    }

    private fun addHubModel(db: SQLiteDatabase) {
        val present =
            db.rawQuery("PRAGMA table_info(chapters)", null).use { c ->
                var found = false
                while (c.moveToNext()) if (c.getString(1) == "hub_model") found = true
                found
            }
        if (!present)
            db.execSQL("ALTER TABLE chapters ADD COLUMN hub_model TEXT NOT NULL DEFAULT ''")
        db.execSQL("UPDATE chapters SET hub_model='breeze-tts' WHERE breeze=1 AND hub_model=''")
    }

    private fun addRevoice(db: SQLiteDatabase) {
        // Empty means the clip uses the current binding. Preserve the old fingerprint
        // lazily on a voice change so upgrades and ordinary playback need no backfill.
        db.execSQL("ALTER TABLE lines ADD COLUMN prior_voice TEXT NOT NULL DEFAULT ''")
    }

    private fun addBreeze(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE roles ADD COLUMN breeze TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE chapters ADD COLUMN breeze INTEGER NOT NULL DEFAULT 0")
    }

    private fun readerTables(db: SQLiteDatabase) {
        createShelfTables(db)
        createArtTables(db)
        createTextTables(db)
    }

    private fun addVoiceDesign(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE roles ADD COLUMN leadRole INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE roles ADD COLUMN brief TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE roles ADD COLUMN designPending INTEGER NOT NULL DEFAULT 0")
    }

    private fun addAudioTables(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE roles ADD COLUMN priority INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX cast_count ON lines(ch,role)")
        db.execSQL(
            """CREATE TABLE personal_voices(owner TEXT,id TEXT,name TEXT,status TEXT,sample TEXT,
            PRIMARY KEY(owner,id))"""
        )
    }

    private fun addDirectionTables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE cue_meta(ch INTEGER,num INTEGER,start_at INTEGER,hints TEXT,
            PRIMARY KEY(ch,num),FOREIGN KEY(ch,num) REFERENCES lines(ch,num) ON DELETE CASCADE)"""
        )
        db.execSQL(
            """CREATE TABLE chapter_notes(ch INTEGER PRIMARY KEY REFERENCES chapters(id) ON DELETE CASCADE,
            plan TEXT NOT NULL DEFAULT '',summary TEXT NOT NULL DEFAULT '')"""
        )
    }

    private fun addReaderTables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE reading(book INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
            ch INTEGER REFERENCES chapters(id) ON DELETE CASCADE,anchor INTEGER NOT NULL,opened INTEGER NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE bookmarks(id INTEGER PRIMARY KEY AUTOINCREMENT,
            ch INTEGER REFERENCES chapters(id) ON DELETE CASCADE,anchor INTEGER NOT NULL,
            quote TEXT NOT NULL,note TEXT NOT NULL,UNIQUE(ch,anchor))"""
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) addReaderTables(db)
        if (oldVersion < 3) addDirectionTables(db)
        if (oldVersion < 4) addAudioTables(db)
        if (oldVersion < 5) addVoiceDesign(db)
        if (oldVersion < 6) readerTables(db)
        if (oldVersion < 7) makeQueueTables(db)
        if (oldVersion < 8) {
            createJournalTables(db)
            createSourceTables(db)
        }
        if (oldVersion < 9) {
            // Pre-release ledger rows have no date, provider, or model.
            db.execSQL("DROP TABLE IF EXISTS ledger")
            createLedger(db)
        } else if (oldVersion < 10) addReceiptColumns(db)
        if (oldVersion < 11) addBreeze(db)
        if (oldVersion < 12) addRevoice(db)
        if (oldVersion < 13) createOriginalTable(db)
        if (oldVersion < 14) addHubModel(db)
        if (oldVersion < 15) createLanguageTables(db)
        if (oldVersion < 16) {
            upgradeJobs(db)
            createCueHistory(db)
        }
        if (oldVersion < 17) createListeningTables(db)
        if (oldVersion < 18) createSeriesTables(db)
        if (oldVersion < 19) createProofTables(db)
        if (oldVersion < 20) {
            createVoiceLabels(db)
            backfillVoiceLabels(db)
        }
        if (oldVersion < 21) {
            createShelfAutomation(db)
            classifyExistingChapters(db)
        }
        if (oldVersion < 22) createMp3Parts(db)
    }

    internal fun <T> write(block: SQLiteDatabase.() -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        return try {
            db.block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
            changed()
        }
    }

    internal fun <T> query(sql: String, vararg args: Any, read: Cursor.() -> T): List<T> =
        readableDatabase.rawQuery(sql, args.map { it.toString() }.toTypedArray()).use { c ->
            buildList { while (c.moveToNext()) add(c.read()) }
        }

    fun add(m: Manuscript, source: ByteArray? = null): Long =
        insertBook(m.asInput(), source?.let { bytes -> { bytes.inputStream() } })

    internal fun add(m: BookInput, cancel: () -> Boolean = { false }): Long =
        insertBook(m, m.source?.let { file -> { file.inputStream() } }, cancel)

    private fun insertBook(
        m: BookInput,
        source: (() -> InputStream)?,
        cancel: () -> Boolean = { false },
    ): Long {
        // Compute the existing content identity before locking SQLite. Replay the same private
        // file only for a new book, so a duplicate never rewrites chapters or their progress.
        val checksum = java.security.MessageDigest.getInstance("SHA-256")
        m.forEachPart {
            checksum.update(it.name.toByteArray())
            checksum.update(0.toByte())
            checksum.update(it.body.toByteArray())
        }
        val fingerprint =
            checksum.digest().joinToString("") {
                (it.toInt() and 255).toString(16).padStart(2, '0')
            }
        return write {
            query("SELECT id FROM books WHERE identity=?", fingerprint) { getLong(0) }
                .firstOrNull()
                ?.let {
                    saveBookArt(context, this, it, m.art)
                    if (source != null) storeSource(this, it, source, cancel)
                    return@write it
                }
            val id =
                insertOrThrow(
                    "books",
                    null,
                    contentValuesOf(
                        "name" to m.title,
                        "author" to m.author,
                        "format" to m.format,
                        "identity" to fingerprint,
                        "recent" to System.currentTimeMillis(),
                    ),
                )
            compileStatement("INSERT INTO chapters(book,num,title,body,chars) VALUES(?,?,?,?,?)")
                .use { st ->
                    var position = 0L
                    m.forEachPart { part ->
                        st.bindLong(1, id)
                        st.bindLong(2, ++position)
                        st.bindString(3, part.name)
                        st.bindString(4, part.body)
                        st.bindLong(5, part.body.length.toLong())
                        val chapter = st.executeInsert()
                        classifyChapter(this, chapter, part)
                    }
                }
            putActor(id, Actor(NARRATOR, style = "沉稳"))
            saveBookArt(context, this, id, m.art)
            if (source != null) storeSource(this, id, source, cancel)
            id
        }
    }

    fun books() =
        query(
            """SELECT b.id,b.name,b.author,b.format,count(*),sum(c.chars),sum(c.ready=c.total AND c.total>0),
        b.chapter,b.line,b.offset,coalesce((SELECT title FROM chapters WHERE id=b.chapter),''),b.recent
        ,coalesce(r.ch,0),coalesce(r.anchor,0),coalesce((SELECT title FROM chapters WHERE id=r.ch),''),coalesce(r.opened,0)
        FROM books b JOIN chapters c ON c.book=b.id LEFT JOIN reading r ON r.book=b.id
        GROUP BY b.id ORDER BY max(b.recent,coalesce(r.opened,0)) DESC,b.id DESC"""
        ) {
            Book(
                getLong(0),
                getString(1),
                getString(2),
                getString(3),
                getInt(4),
                getInt(5),
                getInt(6),
                getLong(7),
                getInt(8),
                getLong(9),
                getString(10),
                getLong(11),
                getLong(12),
                getInt(13),
                getString(14),
                getLong(15),
            )
        }

    fun readPosition(book: Long, ch: Long, offset: Int) {
        writableDatabase.execSQL(
            """INSERT OR REPLACE INTO reading(book,ch,anchor,opened)
            SELECT book,id,min(chars,max(0,?)),? FROM chapters WHERE id=? AND book=?""",
            arrayOf<Any>(offset, System.currentTimeMillis(), ch, book),
        )
    }

    fun bookmarks(book: Long) =
        query(
            """SELECT m.ch,c.title,m.anchor,m.quote,m.note,m.id
        FROM bookmarks m JOIN chapters c ON c.id=m.ch WHERE c.book=? ORDER BY c.num,m.anchor""",
            book,
        ) {
            Passage(getLong(0), getString(1), getInt(2), getString(3), getString(4), getLong(5))
        }

    fun bookmark(p: Passage) = write {
        execSQL(
            "INSERT OR REPLACE INTO bookmarks(ch,anchor,quote,note) VALUES(?,?,?,?)",
            arrayOf<Any>(p.chapter, p.offset, p.quote.take(140), p.note.take(1000)),
        )
    }

    fun removeBookmark(id: Long) = write {
        execSQL("DELETE FROM bookmarks WHERE id=?", arrayOf<Any>(id))
    }

    fun search(
        book: Long,
        term: String,
        maxHits: Int = 300,
        keepGoing: () -> Boolean = { true },
    ): List<Passage> {
        val word = term.trim()
        if (word.isEmpty()) return emptyList()
        val hits = mutableListOf<Passage>()
        readableDatabase
            .rawQuery(
                "SELECT id,title,body FROM chapters WHERE book=? ORDER BY num",
                arrayOf(book.toString()),
            )
            .use { c ->
                while (keepGoing() && hits.size < maxHits && c.moveToNext()) {
                    val body = c.getString(2)
                    var at = body.indexOf(word, ignoreCase = true)
                    while (at >= 0 && hits.size < maxHits) {
                        val start = (at - 20).coerceAtLeast(0)
                        val end = (at + word.length + 32).coerceAtMost(body.length)
                        hits +=
                            Passage(
                                c.getLong(0),
                                c.getString(1),
                                at,
                                body.substring(start, end).replace('\n', ' '),
                            )
                        at = body.indexOf(word, at + word.length, ignoreCase = true)
                    }
                }
            }
        return hits
    }

    fun position(book: Long, ch: Long, line: Int, ms: Long) {
        writableDatabase.execSQL(
            "UPDATE books SET recent=?,chapter=?,line=?,offset=? WHERE id=?",
            arrayOf<Any>(System.currentTimeMillis(), ch, line, ms.coerceAtLeast(0), book),
        )
    }

    private val chapterSql =
        """SELECT id,book,num,title,chars,total,marked,ready,duration,queue,error,breeze,hub_model,
        coalesce((SELECT mode FROM dub_books WHERE dub_books.book=chapters.book),''),
        coalesce((SELECT mode FROM dub_chapters WHERE ch=chapters.id),''),
        coalesce((SELECT reason FROM chapter_extras WHERE ch=chapters.id),'') FROM chapters """

    private fun Cursor.toChapter() =
        Chapter(
            getLong(0),
            getLong(1),
            getInt(2),
            getString(3),
            getInt(4),
            getInt(5),
            getInt(6),
            getInt(7),
            getLong(8),
            getInt(9),
            getString(10),
            getInt(11) == 1,
            getString(12),
            ListeningLanguage.read(getString(13)),
            ListeningLanguage.read(getString(14)),
            getString(15),
        )

    fun chapters(book: Long) = query(chapterSql + "WHERE book=? ORDER BY num", book) { toChapter() }

    internal fun completedChapters() =
        query(chapterSql + "WHERE total>0 AND ready=total AND queue=0 ORDER BY book,num") { toChapter() }

    fun chapter(id: Long) = query(chapterSql + "WHERE id=?", id) { toChapter() }.firstOrNull()

    fun pending() =
        query(
                chapterSql +
                    "WHERE queue>0 ORDER BY (SELECT run_order FROM production_jobs WHERE ch=chapters.id AND run_order>=0),book,num LIMIT 1"
            ) {
                toChapter()
            }
            .firstOrNull()

    fun body(ch: Long) = query("SELECT body FROM chapters WHERE id=?", ch) { getString(0) }.single()

    private val cueSql =
        "SELECT l.num,source,role,mood,pause,lang,clip,duration,size,speech,coalesce(m.hints,''),coalesce(m.start_at,-1),d.target,d.words,d.fingerprint FROM lines l LEFT JOIN cue_meta m ON m.ch=l.ch AND m.num=l.num LEFT JOIN dub_lines d ON d.ch=l.ch AND d.num=l.num WHERE l.ch=?"

    private fun Cursor.cue() =
        Cue(
            getInt(0),
            getString(1),
            getString(2),
            getInt(3),
            getInt(4),
            getString(5),
            getString(6),
            getLong(7),
            getLong(8),
            getString(9),
            LineHints.read(getString(10)),
            getInt(11),
            if (isNull(12)) null else Dub(getString(12), getString(13), getString(14)),
        )

    fun lines(ch: Long) = query("$cueSql ORDER BY l.num", ch) { cue() }

    internal fun previousRecording(ch: Long, id: Int) =
        query(
                """SELECT h.num,l.source,h.role,h.mood,h.pause,h.lang,h.clip,h.duration,h.size,h.speech,h.hints,
            coalesce(m.start_at,-1),h.target,h.words,h.fingerprint FROM cue_history h
            JOIN lines l ON l.ch=h.ch AND l.num=h.num
            LEFT JOIN cue_meta m ON m.ch=h.ch AND m.num=h.num WHERE h.ch=? AND h.num=?""",
                ch,
                id,
            ) {
                cue()
            }
            .singleOrNull()
            ?.takeIf(::hasClip)

    private fun SQLiteDatabase.replaceScript(ch: Long, c: Cue) {
        execSQL(
            "UPDATE lines SET role=?,mood=?,pause=?,lang=?,speech=? WHERE ch=? AND num=?",
            arrayOf<Any>(c.role, c.mood, c.pause, c.lang, c.speech, ch, c.id),
        )
        metadata(ch, c)
        delete("dub_lines", "ch=? AND num=?", arrayOf(ch.toString(), c.id.toString()))
        c.dub?.let {
            execSQL(
                "INSERT INTO dub_lines(ch,num,target,words,fingerprint) VALUES(?,?,?,?,?)",
                arrayOf<Any>(ch, c.id, it.target, it.words, it.fingerprint),
            )
        }
    }

    internal fun restoreRecording(ch: Long, old: Cue) = write {
        check(previousRecording(ch, old.id) == old) { "旧录音已变化，请重新打开" }
        delete("auto_mp3", "ch=?", arrayOf(ch.toString()))
        restoreRecordingMode(ch, old.id)
        replaceScript(ch, old)
        execSQL(
            """UPDATE lines SET clip=?,duration=?,size=?,prior_voice=(SELECT prior_voice FROM cue_history
            WHERE ch=? AND num=?) WHERE ch=? AND num=?""",
            arrayOf<Any>(old.clip, old.duration, old.size, ch, old.id, ch, old.id),
        )
        delete("cue_history", "ch=? AND num=?", arrayOf(ch.toString(), old.id.toString()))
        recount(ch)
    }

    internal fun playableCue(ch: Long, id: Int) =
        query("$cueSql AND l.num=?", ch, id) { hasClip(cue()) }.firstOrNull() == true

    internal fun oldClips(ch: Long, role: String, voiceTag: String) =
        query(
            "$cueSql AND role=? AND clip!='' AND prior_voice!='' AND prior_voice!=? ORDER BY l.num",
            ch,
            role,
            voiceTag,
        ) {
            cue()
        }

    fun continuity(ch: Chapter): Continuity {
        val saved =
            query("SELECT plan,summary FROM chapter_notes WHERE ch=?", ch.id) {
                    getString(0) to getString(1)
                }
                .firstOrNull()
        val summary =
            saved?.second?.takeIf { it.isNotBlank() }
                ?: query(
                        """SELECT n.summary FROM chapter_notes n
            JOIN chapters c ON c.id=n.ch WHERE c.book=? AND c.num=? AND c.marked=c.total AND c.total>0""",
                        ch.book,
                        ch.no - 1,
                    ) {
                        getString(0)
                    }
                    .firstOrNull()
                    .orEmpty()
        // Resolve predecessors at request time. Reordering a side story or resetting an
        // old chapter immediately changes the window without an extra inference request.
        val earlier =
            query(
                    """SELECT v.book,v.ord FROM series_books here JOIN series_books v ON here.sid=v.sid
            WHERE here.book=? AND v.ord<here.ord ORDER BY v.ord DESC LIMIT 2""",
                    ch.book,
                ) {
                    getLong(0) to getInt(1) + 1
                }
                .flatMap { (volume, order) ->
                    query(
                        """SELECT c.num,substr(n.summary,1,120) FROM chapters c
                JOIN chapter_notes n ON n.ch=c.id WHERE c.book=? AND c.total>0
                AND c.marked=c.total AND trim(n.summary)!='' ORDER BY c.num DESC LIMIT 2""",
                        volume,
                    ) {
                        "系列第${order}本 · 第${getInt(0)}章 · ${getString(1)}"
                    }
                }
                .asReversed()
        return Continuity(ch.title, saved?.first.orEmpty(), summary, earlier = earlier)
    }

    fun survey(ch: Chapter, review: Survey) = write {
        volumeCast(ch.book, review.actors, emptySet()).forEach { putActor(ch.book, it) }
        publishCast(ch.book)
        execSQL("INSERT OR IGNORE INTO chapter_notes(ch) VALUES(?)", arrayOf<Any>(ch.id))
        execSQL("UPDATE chapter_notes SET plan=? WHERE ch=?", arrayOf<Any>(review.synopsis, ch.id))
    }

    fun previous(ch: Chapter): List<Cue> {
        val previous =
            query(
                    "SELECT id FROM chapters WHERE book=? AND num=? AND marked=total AND total>0",
                    ch.book,
                    ch.no - 1,
                ) {
                    getLong(0)
                }
                .firstOrNull()
        return if (previous == null) emptyList() else lines(previous).takeLast(8)
    }

    fun cast(book: Long) =
        query(
            """SELECT name,gender,age,style,aliases,voice,locked,priority,coalesce(n,0),leadRole,brief,designPending,breeze FROM roles
        LEFT JOIN (SELECT role,count(*) n FROM lines l JOIN chapters c ON l.ch=c.id WHERE c.book=? GROUP BY role) counts
        ON counts.role=roles.name WHERE roles.book=? ORDER BY roles.rowid""",
            book,
            book,
        ) {
            val a = JSONArray(getString(4))
            Actor(
                getString(0),
                getString(1),
                getString(2),
                getString(3),
                (0 until a.length()).map { a.getString(it) },
                getString(5),
                getInt(6) == 1,
                getInt(7),
                getInt(8),
                getInt(9) == 1,
                getString(10),
                getInt(11) == 1,
                getString(12),
            )
        }

    private fun SQLiteDatabase.putActor(book: Long, a: Actor) {
        execSQL(
            "INSERT OR REPLACE INTO roles VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(
                book,
                a.name,
                a.gender,
                a.age,
                a.style,
                JSONArray(a.aliases).toString(),
                a.voice,
                if (a.locked) 1 else 0,
                a.priority,
                if (a.lead) 1 else 0,
                a.brief,
                if (a.designPending && a.voice.isBlank()) 1 else 0,
                a.hubVoices,
            ),
        )
    }

    fun actors(book: Long, cast: List<Actor>) = write {
        cast.forEach { putActor(book, it) }
        publishCast(book)
    }

    fun inherit(book: Long, source: Long): Int = write {
        require(book != source)
        val reserved = cast(book).flatMap { it.aliases + it.name }.toMutableSet()
        val fresh =
            cast(source).filter {
                it.name !in reserved && it.name != NARRATOR && it.aliases.none(reserved::contains)
            }
        fresh.forEach { putActor(book, it.copy(designPending = false)) }
        publishCast(book)
        fresh.size
    }

    fun voiceContext(book: Long, actor: Actor): VoiceContext {
        val ch =
            query(
                    """SELECT c.id FROM chapters c JOIN lines l ON c.id=l.ch
            WHERE c.book=? AND l.role=? GROUP BY c.id ORDER BY count(*) DESC,c.num LIMIT 1""",
                    book,
                    actor.name,
                ) {
                    getLong(0)
                }
                .firstOrNull() ?: error("请先拆分包含该角色台词的章节")
        return VoiceDirector.context(actor, lines(ch))
    }

    fun examples(book: Long, role: String) =
        query(
            """SELECT l.source FROM chapters c JOIN lines l ON c.id=l.ch
        WHERE c.book=? AND l.role=? AND length(l.source) BETWEEN 8 AND 100
        ORDER BY c.num,l.num LIMIT 8""",
            book,
            role,
        ) {
            getString(0)
        }

    fun storeBriefs(book: Long, briefs: Map<String, String>) = write {
        for ((role, brief) in briefs) {
            val n =
                update(
                    "roles",
                    contentValuesOf("brief" to brief),
                    "book=? AND name=? AND voice='' AND brief='' AND designPending=0",
                    arrayOf(book.toString(), role),
                )
            check(n == 1) { "角色已更改，请重新开始制作" }
        }
    }

    // Reserve before a non-idempotent request. A lost response must never trigger silent
    // re-creation.
    fun reserveVoice(book: Long, name: String, brief: String) = write {
        val n =
            update(
                "roles",
                contentValuesOf("designPending" to 1),
                "book=? AND name=? AND voice='' AND designPending=0 AND brief=?",
                arrayOf(book.toString(), name, brief),
            )
        check(n == 1) { "「$name」已绑定或正在创建音色，请检查角色页" }
    }

    fun releaseVoice(book: Long, name: String) = write {
        execSQL(
            "UPDATE roles SET designPending=0 WHERE book=? AND name=? AND voice=''",
            arrayOf<Any>(book, name),
        )
    }

    fun bindDesigned(book: Long, name: String, key: String, v: Voice, charge: Charge) = write {
        require(v.personal && v.id.isNotBlank() && key.isNotBlank())
        cachePrivateVoice(key.digest(), v, name)
        val n =
            update(
                "roles",
                contentValuesOf("voice" to v.id, "locked" to 1, "designPending" to 0),
                "book=? AND name=? AND voice='' AND designPending=1",
                arrayOf(book.toString(), name),
            )
        check(n == 1) { "「$name」绑定已变更，请同步私有音色核对" }
        publishCast(book)
        spend(book, charge)
    }

    fun personal(key: String): List<Voice> =
        if (key.isBlank()) emptyList() else readableDatabase.privateVoices(key.digest())

    internal fun organizePrivateVoices(
        key: String,
        expected: Set<String>,
        keep: Set<String>,
        names: Map<String, String>,
    ) = write {
        require(key.isNotBlank() && keep.isNotEmpty() && expected.containsAll(keep)) { "请勾选要保留的音色" }
        val owner = key.digest()
        val all = privateVoices(owner)
        check(all.map { it.id }.toSet() == expected) { "私有音色已变动，请重新核对" }
        for (v in all) {
            val hide = v.id !in keep
            val label = if (hide) null else names[v.id]
            require(label == null || label.trim().length in 1..50) { "请核对音色名称" }
            if (v.hidden != hide || label != null) updateVoiceLabel(owner, v.id, label, hide)
        }
    }

    internal fun refreshPrivateSample(key: String, entry: Voice) = write {
        require(key.isNotBlank() && entry.personal)
        update(
            "personal_voices",
            contentValuesOf("sample" to entry.sample, "status" to entry.status),
            "owner=? AND id=?",
            arrayOf(key.digest(), entry.id),
        )
    }

    fun rememberVoices(
        key: String,
        voices: List<Voice>,
        sync: Boolean = false,
        label: String = "",
    ) = write {
        require(key.isNotBlank())
        require(label.isBlank() || (!sync && voices.size == 1))
        val owner = key.digest()
        if (sync) delete("personal_voices", "owner=?", arrayOf(owner))
        voices.forEach { v -> cachePrivateVoice(owner, v, label) }
    }

    fun editPrivateVoice(key: String, id: String, name: String? = null, hidden: Boolean? = null) =
        write {
            require(key.isNotBlank() && id.isNotBlank())
            require(name == null || name.trim().length in 1..50) { "请填写 1 到 50 字的名称" }
            val owner = key.digest()
            check(
                rawQuery("SELECT 1 FROM personal_voices WHERE owner=? AND id=?", arrayOf(owner, id))
                    .use { it.moveToFirst() }
            ) {
                "请先刷新私有音色"
            }
            updateVoiceLabel(owner, id, name, hidden)
        }

    fun voices() =
        query("SELECT * FROM voices ORDER BY rowid") {
            Voice(
                getString(0),
                getString(1),
                getString(2),
                getString(3),
                getString(4),
                getString(5),
                getString(6),
            )
        }

    fun saveVoices(voices: List<Voice>) = write {
        delete("voices", null, null)
        voices.forEach { v ->
            execSQL(
                "INSERT INTO voices VALUES(?,?,?,?,?,?,?)",
                arrayOf<Any>(v.id, v.name, v.gender, v.age, v.tags, v.accent, v.sample),
            )
        }
    }

    // Page playback is independent of the paused bulk queue, even if it contains this chapter.
    internal fun beginPage(ch: Long) = write {
        check(pending() == null) { "请先暂停当前制作任务" }
        check(
            update(
                "chapters",
                contentValuesOf("queue" to 2, "error" to ""),
                "id=?",
                arrayOf(ch.toString()),
            ) == 1
        ) {
            "章节不存在"
        }
    }

    internal fun endPage(ch: Long, error: String = "") = write {
        execSQL("UPDATE chapters SET queue=0,error=? WHERE id=?", arrayOf<Any>(error, ch))
    }.also { autoMp3.wake() }

    fun enqueue(ids: List<Long>, mode: Int, only: Int = 0, start: Boolean = true) = write {
        check(pending() == null) { "请先暂停当前制作任务" }
        require(
            ids.isNotEmpty() &&
                mode in 1..DIRECT_TEXT &&
                (only == 0 || only > 0 && ids.size == 1 && mode == 2 && start)
        )
        val first =
            rawQuery("SELECT coalesce(max(ord),-1)+1 FROM production_jobs", null).use {
                it.moveToFirst()
                it.getLong(0)
            }
        ids.distinct().forEachIndexed { i, ch ->
            if (mode == REVIEWED_AUDIO)
                check(chapter(ch)?.scripted == true) {
                    "存在未完成的台本，请先分析"
                }
            // A single retake is transient. Only v15 may already have it on the wait list.
            if (only == 0)
                execSQL(
                    "INSERT OR IGNORE INTO production_jobs(ch,ord,mode,only_cue) VALUES(?,?,?,0)",
                    arrayOf<Any>(ch, first + i, mode),
                )
            if (start) {
                execSQL(
                    "UPDATE production_jobs SET run_order=? WHERE ch=? AND mode=? AND only_cue=?",
                    arrayOf<Any>(i, ch, mode, only),
                )
                check(
                    update(
                        "chapters",
                        contentValuesOf("queue" to mode, "error" to ""),
                        "id=?",
                        arrayOf(ch.toString()),
                    ) == 1
                ) {
                    "章节不存在"
                }
            }
        }
    }

    internal fun reorderJobs(ids: List<Long>, old: Waiting = jobs()) = write {
        check(pending() == null) { "请先暂停任务" }
        check(old in jobGroups()) { "队列已变化，请重新打开" }
        require(old.ids.toSet().containsAll(ids))
        old.ids.forEach { ch ->
            delete(
                "production_jobs",
                "ch=? AND mode=? AND only_cue=?",
                arrayOf(ch.toString(), old.mode.toString(), old.cue.toString()),
            )
        }
        ids.distinct().forEachIndexed { i, ch ->
            execSQL(
                "INSERT INTO production_jobs(ch,ord,mode,only_cue) VALUES(?,?,?,?)",
                arrayOf<Any>(ch, i, old.mode, old.cue),
            )
        }
    }

    fun pauseAll(reason: String = "用户暂停") = write {
        execSQL("UPDATE production_jobs SET run_order=-1 WHERE run_order>=0")
        execSQL("UPDATE chapters SET queue=0,error=? WHERE queue>0", arrayOf<Any>(reason))
    }.also { autoMp3.wake() }

    fun finish(id: Long, error: String = "") = write {
        if (error.isBlank())
            delete("production_jobs", "ch=? AND run_order>=0", arrayOf(id.toString()))
        else execSQL("UPDATE production_jobs SET run_order=-1 WHERE ch=?", arrayOf<Any>(id))
        execSQL("UPDATE chapters SET queue=0,error=? WHERE id=?", arrayOf<Any>(error, id))
    }.also { autoMp3.wake() }

    private fun SQLiteDatabase.metadata(ch: Long, c: Cue) {
        execSQL(
            "INSERT OR REPLACE INTO cue_meta(ch,num,start_at,hints) VALUES(?,?,?,?)",
            arrayOf<Any>(ch, c.id, c.start, c.hints.encode()),
        )
    }

    fun append(ch: Chapter, page: Page, total: Int) = write {
        execSQL("INSERT OR IGNORE INTO chapter_notes(ch) VALUES(?)", arrayOf<Any>(ch.id))
        execSQL("UPDATE chapter_notes SET summary=? WHERE ch=?", arrayOf<Any>(page.summary, ch.id))
        volumeCast(ch.book, page.cast, page.lines.mapTo(mutableSetOf()) { it.role }).forEach {
            putActor(ch.book, it)
        }
        if (page.cast.isNotEmpty()) publishCast(ch.book)
        page.lines.forEach { c ->
            execSQL(
                "INSERT INTO lines(ch,num,source,role,mood,pause,lang) VALUES(?,?,?,?,?,?,?)",
                arrayOf<Any>(ch.id, c.id, c.text, c.role, c.mood, c.pause, c.lang),
            )
            metadata(ch.id, c)
        }
        execSQL(
            "UPDATE chapters SET total=?,marked=? WHERE id=?",
            arrayOf<Any>(total, page.lines.last().id, ch.id),
        )
    }

    internal fun SQLiteDatabase.recount(ch: Long) {
        execSQL(
            """UPDATE chapters SET ready=(SELECT count(*) FROM lines WHERE ch=? AND clip!=''),
            duration=coalesce((SELECT sum(duration) FROM lines WHERE ch=?),0) WHERE id=?""",
            arrayOf<Any>(ch, ch, ch),
        )
    }

    fun clip(ch: Long, id: Int, hash: String, duration: Long, size: Long, usage: Charge? = null) =
        write {
            execSQL(
                "UPDATE lines SET clip=?,duration=?,size=?,prior_voice='' WHERE ch=? AND num=?",
                arrayOf<Any>(hash, duration, size, ch, id),
            )
            if (usage != null) spend(chapter(ch)!!.book, usage)
            recount(ch)
        }

    data class Saved(
        val id: Int,
        val hash: String,
        val ms: Long,
        val bytes: Long,
        val renderKey: String = "",
        val packed: Boolean = false,
    )

    fun commitClips(
        ch: Long,
        takes: List<Saved>,
        charge: Charge? = null,
        revision: CueRevision? = null,
        replacing: Map<Int, String> = emptyMap(),
    ) = write {
        val clips = if (takes.any { it.packed }) takes.map { attachPackedClip(ch, it) } else takes
        if (replacing.isNotEmpty()) {
            for (c in clips) {
                val old =
                    rawQuery(
                            "SELECT clip FROM lines WHERE ch=? AND num=?",
                            arrayOf(ch.toString(), c.id.toString()),
                        )
                        .use { if (it.moveToFirst()) it.getString(0) else null }
                check(old != null && old == replacing[c.id]) { "原录音已变化，请重新选择" }
                if (old != c.hash) rememberRecording(ch, c.id)
            }
        }
        if (revision != null) {
            val id = clips.single().id
            check(
                id == revision.before.id &&
                    lines(ch).singleOrNull { it.id == id } == revision.before
            ) {
                "台本已变化，未替换原录音"
            }
            if (hasClip(revision.before)) rememberRecording(ch, id)
            replaceScript(ch, revision.after)
        }
        for (c in clips) execSQL(
            "UPDATE lines SET clip=?,duration=?,size=?,prior_voice='' WHERE ch=? AND num=?",
            arrayOf<Any>(c.hash, c.ms, c.bytes, ch, c.id),
        )
        for (c in clips) if (c.renderKey.isNotEmpty())
            execSQL(
                "INSERT OR REPLACE INTO render_keys VALUES(?,?,?,?)",
                arrayOf<Any>(ch, c.id, c.hash, c.renderKey),
            )
        if (charge != null) spend(chapter(ch)!!.book, charge)
        recount(ch)
        // Record the intent in the same transaction as the last successful take.
        if (clips.isNotEmpty() && autoMp3.enabled) execSQL(
            """INSERT OR REPLACE INTO auto_mp3(ch)
                SELECT id FROM chapters WHERE id=? AND total>0 AND ready=total""", arrayOf(ch)
        )
        // The queue/page completion or the end of a retake wakes the worker once per chapter.
    }

    fun cached(hash: String) =
        query(
            """SELECT duration,size FROM lines WHERE clip=?
               UNION ALL SELECT duration,size FROM cue_history WHERE clip=? LIMIT 1""",
            hash, hash,
        ) {
                getLong(0) to getLong(1)
            }
            .firstOrNull()

    private fun sameRendering(ch: Long, old: Cue, edited: Cue, options: Options): Boolean {
        val chapter = chapter(ch) ?: return false
        if (!chapter.sameEngine(options)) return false
        val rules = filters(chapter.book)
        val settings = forVolume(chapter.book, options)
        // An automatic solo reference can live outside the role table. Comparing
        // two requests never requires an upload or a replacement sample.
        return try {
            val solo = soloInfo(ch)?.first
            val binding = if (solo != null) {
                val language = rules.forSpeech(old).lang
                if (settings.usesCustom && settings.tts.requiresAudio)
                    savedCustomSolo(chapter.book, settings.copy(singleVoice = solo))?.encode() ?: return false
                else settings.savedHubSolo(sampleContext, language)?.encode()
                    ?: settings.copy(singleVoice = solo).soloBinding(language)
            } else cast(chapter.book).firstOrNull { it.name == old.role }
                ?.binding(settings.externalVoice, settings.voiceScope).orEmpty()
            if (settings.usesHub && settings.hub.model.needsRef && binding.isBlank()) return false
            val voice = binding.ifBlank { "compare" }
            settings.provider.render(rules.forSpeech(old), voice, settings).cacheKey ==
                settings.provider.render(rules.forSpeech(edited), voice, settings).cacheKey
        } catch (_: IllegalArgumentException) {
            // Even if a binding is no longer valid, allow the script edit and keep the undo slot.
            false
        } catch (_: IllegalStateException) {
            false
        } catch (_: org.json.JSONException) {
            false
        }
    }

    fun edit(ch: Long, c: Cue, force: Boolean = false, options: Options = Options()) = write {
        val old = lines(ch).first { it.id == c.id }
        require(old.text == c.text && old.start == c.start) { "台本已变化，请重新打开" }
        val keep =
            !force &&
                old.speech == c.speech &&
                old.role == c.role &&
                old.clip.isNotEmpty() &&
                sameRendering(ch, old, c, options)
        val invalidate = if (keep) "" else ",clip='',size=0,duration=0,prior_voice=''"
        if (force) delete("cue_history", "ch=? AND num=?", arrayOf(ch.toString(), c.id.toString()))
        else if (!keep && hasClip(old)) rememberRecording(ch, c.id)
        if (c.role != old.role || c.speech != old.speech)
            delete("dub_lines", "ch=? AND num=?", arrayOf(ch.toString(), c.id.toString()))
        execSQL(
            "UPDATE lines SET role=?,mood=?,pause=?,lang=?,speech=?$invalidate WHERE ch=? AND num=?",
            arrayOf<Any>(c.role, c.mood, c.pause, c.lang, c.speech, ch, c.id),
        )
        metadata(ch, c)
        recount(ch)
    }

    fun changeActor(
        book: Long,
        actor: Actor,
        mergeInto: String? = null,
        seriesSync: Boolean = false,
    ): Unit = write {
        val previous = cast(book).firstOrNull { it.name == actor.name }
        if (mergeInto == null) {
            if (previous != null)
                for (model in
                    setOf("") +
                        hubBindings(previous.hubVoices).keys +
                        hubBindings(actor.hubVoices).keys) {
                    val old = previous.binding(model.isNotEmpty(), model)
                    val new = actor.binding(model.isNotEmpty(), model)
                    if (old == new) continue
                    execSQL(
                        """UPDATE cue_history SET prior_voice=CASE
                        WHEN prior_voice=? THEN '' WHEN prior_voice='' THEN ? ELSE prior_voice END
                        WHERE role=? AND clip!=? AND solo='' AND model=? AND ch IN
                        (SELECT id FROM chapters WHERE book=?)""",
                        arrayOf<Any>(
                            new.digest(),
                            old.digest(),
                            actor.name,
                            SILENT_CLIP,
                            model,
                            book,
                        ),
                    )
                    // Keep A on disk through A -> B -> C until a successful replacement.
                    // Returning to A dismisses only the clips still voiced by A.
                    execSQL(
                        """UPDATE lines SET prior_voice=CASE
                    WHEN prior_voice=? THEN '' WHEN prior_voice='' THEN ? ELSE prior_voice END
                    WHERE role=? AND clip!='' AND clip!=? AND ch IN
                    (SELECT id FROM chapters WHERE book=? AND hub_model=? AND id NOT IN (SELECT ch FROM production_solo))""",
                        arrayOf<Any>(
                            new.digest(),
                            old.digest(),
                            actor.name,
                            SILENT_CLIP,
                            book,
                            model,
                        ),
                    )
                }
            putActor(book, actor)
            if (!seriesSync) publishCast(book, actor.name)
            return@write
        }
        require(actor.name != NARRATOR && mergeInto != actor.name)
        val target = cast(book).single { it.name == mergeInto }
        execSQL(
            "DELETE FROM cue_history WHERE role=? AND ch IN (SELECT id FROM chapters WHERE book=?)",
            arrayOf<Any>(actor.name, book),
        )
        putActor(
            book,
            target.copy(aliases = (target.aliases + actor.name + actor.aliases).distinct()),
        )
        execSQL("DELETE FROM roles WHERE book=? AND name=?", arrayOf<Any>(book, actor.name))
        val ids =
            query(
                "SELECT DISTINCT ch FROM lines JOIN chapters ON chapters.id=ch WHERE book=? AND role=?",
                book,
                actor.name,
            ) {
                getLong(0)
            }
        ids.forEach {
            execSQL(
                "DELETE FROM dub_lines WHERE ch=? AND num IN (SELECT num FROM lines WHERE ch=? AND role=?)",
                arrayOf<Any>(it, it, actor.name),
            )
            execSQL(
                "UPDATE lines SET role=?,clip='',size=0,duration=0,prior_voice='' WHERE ch=? AND role=?",
                arrayOf<Any>(mergeInto, it, actor.name),
            )
            recount(it)
        }
    }

    fun spend(book: Long, charge: Charge, day: java.time.LocalDate? = null) {
        val db = writableDatabase
        val m = charge.meter
        val sent = charge.sentAt.takeIf { it > 0 } ?: System.currentTimeMillis()
        val date =
            day
                ?: java.time.Instant.ofEpochMilli(sent)
                    .atZone(java.time.ZoneId.systemDefault())
                    .toLocalDate()
        db.execSQL(
            """INSERT INTO ledger(book,day,kind,provider,model,unit,quantity,minimum,maximum,hit,miss,output,sent_at,origin,band)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            arrayOf<Any>(
                book,
                date.toString(),
                m.kind.name,
                m.provider,
                m.model,
                m.unit,
                charge.quantity,
                charge.low,
                charge.high,
                charge.hit,
                charge.miss,
                charge.output,
                sent,
                charge.origin.name,
                charge.band.name,
            ),
        )
        if (!db.inTransaction()) changed()
    }

    fun audioBytes(book: Long = 0): Long =
        recordingBytes(if (book == 0L) null else listOf(book))

    fun bill(book: Long = 0): Bill {
        val where = if (book == 0L) "" else " WHERE book=$book"
        val bytes = audioBytes(book)
        return query(
                """SELECT sum(hit),sum(miss),sum(output),sum(CASE WHEN unit='字符' THEN quantity ELSE 0 END),
            sum(minimum),sum(maximum),max(CASE WHEN origin IN ('UNKNOWN','UNPRICED') THEN 1 ELSE 0 END) FROM ledger$where"""
            ) {
                Bill(
                    getLong(0),
                    getLong(1),
                    getLong(2),
                    getLong(3),
                    getDouble(4),
                    getDouble(5),
                    bytes,
                    getInt(6) > 0,
                )
            }
            .single()
    }

    fun clear(book: Long, remove: Boolean = false) = clearShelfBooks(setOf(book), remove)

    internal fun cacheBytes(bookIds: List<Long>, range: IntRange, history: Boolean = false): Long {
        require(bookIds.isNotEmpty() && !range.isEmpty())
        return recordingBytes(bookIds, range, history)
    }

    internal fun clearAudioRange(book: Long, range: IntRange, history: Boolean) = write {
        val selected = chapters(book).filter { it.no in range }
        require(range.first > 0 && selected.isNotEmpty() && selected.last().no == range.last)
        check(selected.all { it.queue == 0 }) { "所选章节正在制作，请先暂停" }
        for (chapter in selected) {
            if (history) clearHistory(chapter.id) else clearRecordings(chapter.id)
        }
    }

    fun clearChapterAudio(ch: Long) = write { clearRecordings(ch) }

    private fun SQLiteDatabase.clearRecordings(ch: Long) {
        delete("auto_mp3", "ch=?", arrayOf(ch.toString()))
        clearHistory(ch)
        execSQL(
            "UPDATE lines SET clip='',size=0,duration=0,prior_voice='' WHERE ch=?",
            arrayOf<Any>(ch),
        )
        execSQL("UPDATE chapters SET ready=0,duration=0,error='' WHERE id=?", arrayOf<Any>(ch))
        delete("production_solo", "ch=? AND plain=0", arrayOf(ch.toString()))
    }

    fun reset(ch: Long) = write {
        delete("auto_mp3", "ch=?", arrayOf(ch.toString()))
        delete("production_solo", "ch=?", arrayOf(ch.toString()))
        delete("production_jobs", "ch=?", arrayOf(ch.toString()))
        execSQL("DELETE FROM chapter_notes WHERE ch=?", arrayOf<Any>(ch))
        execSQL("DELETE FROM lines WHERE ch=?", arrayOf<Any>(ch))
        execSQL(
            "UPDATE chapters SET ready=0,marked=0,total=0,duration=0,error='' WHERE id=?",
            arrayOf<Any>(ch),
        )
    }

    // Repair interrupted writes before accepting new work, without deleting any source text.
    fun recover() {
        pauseAll("上次任务中断，点击继续即可补齐")
        val bad =
            query(
                    "SELECT clip,size FROM lines WHERE clip!='' UNION SELECT clip,size FROM cue_history"
                ) {
                    getString(0) to getLong(1)
                }
                .filter { (hash, size) -> size <= 0L || recording(hash).size != size }
        if (bad.isNotEmpty())
            write {
                val affected = mutableSetOf<Long>()
                bad.forEach { (hash, size) ->
                    // An older release could overwrite one part of a shared take.
                    // A stale size on that row must not invalidate healthy users of the file.
                    delete("cue_history", "clip=? AND size=?", arrayOf(hash, size.toString()))
                    affected +=
                        query("SELECT DISTINCT ch FROM lines WHERE clip=? AND size=?", hash, size) {
                            getLong(0)
                        }
                    execSQL(
                        "UPDATE lines SET clip='',size=0,duration=0,prior_voice='' WHERE clip=? AND size=?",
                        arrayOf<Any>(hash, size),
                    )
                }
                affected.forEach {
                    recount(it)
                    execSQL(
                        "UPDATE chapters SET error='音频缺失或损坏，可以重新补齐' WHERE id=?",
                        arrayOf<Any>(it),
                    )
                }
            }
        prune()
    }

    fun prune() = synchronized(recordingLock) {
        val packs = livePacks()
        val valid =
            query("SELECT clip FROM lines WHERE clip!='' UNION SELECT clip FROM cue_history") {
                    getString(0)
                }
                .toSet()
        directory.listFiles()?.forEach {
            if (it.extension == "part" ||
                it.nameWithoutExtension !in valid && it.nameWithoutExtension !in packs) it.delete()
        }
        pruneBookArt(context, readableDatabase)
    }
}
