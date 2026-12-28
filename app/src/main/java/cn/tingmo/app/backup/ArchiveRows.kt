package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import org.json.JSONArray

/**
 * Parents precede children. Only trusted, app-owned tables are portable. Adding a table requires a
 * privacy review here. Voice sample URLs, SAF scan paths and account caches are intentionally
 * local. SQL identifiers and storage classes always come from the installed database, never the
 * archive.
 */
internal object ArchiveRows {
    val tables =
        listOf(
            "books",
            "chapters",
            "roles",
            "lines",
            "cue_flags",
            "reading",
            "bookmarks",
            "cue_meta",
            "chapter_notes",
            "ledger",
            "shelf_groups",
            "shelf_members",
            "shelf_details",
            "book_art",
            "chapter_art",
            "text_sources",
            "text_rules",
            "production_solo",
            "playlist",
            "journal_day",
            "source_books",
            "source_entries",
        ) + languageTables + seriesTables + listOf("proofs", "render_keys", "voice_labels") +
            automationTables + listOf("role_readers", "role_origins")
    private const val MAX_TEXT = 1536 * 1024
    private const val MAX_ROWS = 10_000_000
    private val hash = Regex("[a-f0-9]{64}")

    private data class Column(val name: String, val type: String)

    private fun fields(db: SQLiteDatabase, table: String): List<Column> =
        db.rawQuery("PRAGMA table_info($table)", null)
            .use { c ->
                buildList {
                    while (c.moveToNext()) add(Column(c.getString(1), c.getString(2).uppercase()))
                }
            }
            .also { check(it.isNotEmpty()) { "本机数据库缺少 $table" } }

    // A text-only backup never carries cache references, and queued jobs never start on import.
    private fun clearInt(table: String, key: String, audio: Boolean) =
        table == "chapters" && (key == "queue" || (!audio && key in listOf("ready", "duration"))) ||
            table == "lines" && !audio && (key == "duration" || key == "size")

    private fun clearString(table: String, key: String, audio: Boolean) =
        table == "chapters" && key == "error" ||
            table == "lines" && (key == "clip" || key == "prior_voice") && !audio

    fun write(db: SQLiteDatabase, stream: OutputStream, audio: Boolean) {
        val output = DataOutputStream(stream.buffered(64 * 1024))
        var count = 0
        for (table in tables) {
            val cols = fields(db, table)
            output.writeUTF(table)
            output.writeInt(cols.size)
            for (col in cols) {
                output.writeUTF(col.name)
                output.writeUTF(col.type)
            }
            val restrict = if (table == "render_keys" && !audio) " WHERE 0" else ""
            db.rawQuery("SELECT * FROM $table$restrict", null).use { c ->
                while (c.moveToNext()) {
                    require(++count <= MAX_ROWS) { "书库记录过多" }
                    output.writeByte(1)
                    for ((i, col) in cols.withIndex()) {
                        require(!c.isNull(i)) { "书库有缺失字段，请检查 $table" }
                        when (col.type) {
                            "INTEGER" ->
                                output.writeLong(
                                    if (clearInt(table, col.name, audio)) 0 else c.getLong(i)
                                )
                            "REAL" -> output.writeDouble(c.getDouble(i))
                            "TEXT" -> {
                                val s =
                                    if (clearString(table, col.name, audio)) "" else c.getString(i)
                                val bytes = s.toByteArray()
                                require(bytes.size <= MAX_TEXT) { "单条记录过长" }
                                output.writeInt(bytes.size)
                                output.write(bytes)
                            }
                            else -> error("不支持的本地字段类型")
                        }
                    }
                }
            }
            output.writeByte(0)
        }
        output.flush()
    }

    fun read(db: SQLiteDatabase, stream: InputStream, header: ArchiveHeader) {
        check(db.inTransaction())
        val input = DataInputStream(stream.buffered(64 * 1024))
        val audio = header.spec.audio
        val restoredTables = tables.filterNot {
            header.schema < 20 && it == "voice_labels" || header.schema < 21 && it in automationTables ||
                header.schema < 23 && it in setOf("role_readers", "role_origins")
        }
        restoredTables.asReversed().forEach { db.delete(it, null, null) }
        var count = 0
        var bytes = 0L
        for (table in restoredTables) {
            if (header.schema < 19 && table in setOf("proofs", "render_keys")) continue
            if (header.schema < 18 && table in seriesTables) continue
            if (header.schema < 17 && table == "cue_flags") continue
            if (header.schema < 15 && table in languageTables) continue
            val cols =
                fields(db, table).filterNot {
                    header.schema < 14 && table == "chapters" && it.name == "hub_model"
                }
            require(input.readUTF() == table && input.readInt() == cols.size) { "备份的表结构与当前版本不同" }
            for (col in cols) require(input.readUTF() == col.name && input.readUTF() == col.type) {
                "备份字段与当前版本不同"
            }
            val placeholders = cols.joinToString(",") { "?" }
            db.compileStatement(
                    "INSERT INTO $table (${cols.joinToString(","){it.name}}) VALUES ($placeholders)"
                )
                .use { stmt ->
                    while (true) {
                        val flag = input.readUnsignedByte()
                        if (flag == 0) break
                        require(flag == 1 && ++count <= MAX_ROWS) { "备份记录异常" }
                        var rowSize = 0
                        for ((i, col) in cols.withIndex()) {
                            when (col.type) {
                                "INTEGER" -> {
                                    val value = input.readLong()
                                    require(value in -2147483648L..9007199254740991L)
                                    stmt.bindLong(
                                        i + 1,
                                        if (clearInt(table, col.name, audio)) 0 else value,
                                    )
                                }
                                "REAL" -> {
                                    val value = input.readDouble()
                                    require(value.isFinite() && value >= 0)
                                    stmt.bindDouble(i + 1, value)
                                }
                                "TEXT" -> {
                                    val size = input.readInt()
                                    require(size in 0..MAX_TEXT)
                                    rowSize += size
                                    bytes += size
                                    require(
                                        rowSize <= MAX_TEXT && bytes <= 8L * 1024 * 1024 * 1024
                                    ) {
                                        "书库数据过大"
                                    }
                                    val raw = ByteArray(size)
                                    input.readFully(raw)
                                    val value = raw.decodeToString(throwOnInvalidSequence = true)
                                    when {
                                        table == "voice_labels" ->
                                            when (col.name) {
                                                "owner" -> require(value.matches(hash))
                                                "id" -> require(value.isNotBlank())
                                                "label" -> require(value.length <= 50)
                                            }
                                        table == "proofs" || table == "render_keys" ->
                                            require(value.matches(hash))
                                        table == "lines" &&
                                            col.name in listOf("clip", "prior_voice") &&
                                            value.isNotEmpty() -> require(value.matches(hash))
                                        table in listOf("roles", "series_people") &&
                                            col.name == "aliases" -> {
                                            val list = JSONArray(value)
                                            for (j in 0 until list.length()) require(
                                                list.get(j) is String
                                            )
                                        }
                                        table in listOf("series", "volume_dict") &&
                                            col.name == "dict" -> Script.dictionary(value)
                                        table in listOf("roles", "series_people") &&
                                            col.name == "voice" -> require("://" !in value)
                                        table in listOf("roles", "series_people") &&
                                            col.name == "breeze" &&
                                            value.isNotEmpty() -> {
                                            require(value.length <= 64000)
                                            for ((model, voice) in hubBindings(value)) {
                                                if (customScopePattern.matches(model)) {
                                                    val binding = CustomVoice.decode(voice)
                                                    if (model == fishScope) require(fishId.matches(binding.id) || binding.fishReference)
                                                    continue
                                                }
                                                require(HubModels.get(model).tts)
                                                HubVoice.decode(voice)
                                                    .validateFor(HubModels.get(model))
                                            }
                                        }
                                        table == "chapters" &&
                                            col.name == "hub_model" &&
                                            value.isNotEmpty() ->
                                            require(
                                                customScopePattern.matches(value) ||
                                                    HubModels.get(value).tts
                                            )
                                        table == "text_sources" && col.name == "raw" -> {
                                            require(size <= 65536)
                                            Base64.getDecoder().decode(value)
                                        }
                                        table in languageTables && col.name == "mode" ->
                                            ListeningLanguage.read(value)
                                        table == "dub_lines" && col.name == "target" ->
                                            require(value in languages)
                                        table == "dub_lines" && col.name == "words" ->
                                            require(value.isNotBlank() && value.length <= 1000)
                                        table == "dub_lines" && col.name == "fingerprint" ->
                                            require(value.matches(hash))
                                        table == "cue_meta" && col.name == "hints" ->
                                            LineHints.read(value)
                                    }
                                    stmt.bindString(
                                        i + 1,
                                        if (clearString(table, col.name, audio)) "" else value,
                                    )
                                }
                                else -> error("不支持的本地字段类型")
                            }
                        }
                        stmt.executeInsert()
                    }
                }
        }
        require(input.read() == -1) { "备份附有多余数据" }
        if (header.schema < 21) classifyExistingChapters(db)
        require(
            db.compileStatement("SELECT count(*) FROM books").use { it.simpleQueryForLong() } ==
                header.books.toLong()
        )
        fun reject(sql: String) {
            db.rawQuery(sql, null).use { require(!it.moveToFirst()) { "备份记录不完整或包含无效数据" } }
        }
        if (header.schema < 14)
            db.execSQL("UPDATE chapters SET hub_model='breeze-tts' WHERE breeze=1")
        reject(
            "SELECT 1 FROM chapters WHERE breeze NOT IN (0,1) OR (hub_model='' OR hub_model LIKE 'custom:%')!=(breeze=0) LIMIT 1"
        )
        reject("PRAGMA foreign_key_check")
        if (header.schema >= 23) {
            for (table in listOf("role_readers", "role_origins"))
                reject("SELECT 1 FROM $table t WHERE NOT EXISTS (SELECT 1 FROM roles r WHERE r.book=t.book AND r.name=t.role) LIMIT 1")
            reject("SELECT 1 FROM role_origins WHERE length(stamp)!=64 OR manual NOT IN (0,1) LIMIT 1")
            db.rawQuery("SELECT DISTINCT model, source, fallback FROM role_readers", null).use { rows ->
                while (rows.moveToNext()) {
                    fun source(i: Int) = rows.getString(i).takeIf(String::isNotBlank)?.let(SampleSource::valueOf)
                    RoleReader(rows.getString(0), source(1), source(2))
                }
            }
        }
        reject("SELECT 1 FROM series_books WHERE ord<0 LIMIT 1")
        reject("SELECT 1 FROM series WHERE length(title) NOT BETWEEN 1 AND 80 LIMIT 1")
        reject(
            "SELECT 1 FROM series_people WHERE length(name) NOT BETWEEN 1 AND 32 OR length(traits)>120 OR length(relations)>120 OR length(habits)>120 LIMIT 1"
        )
        // A paid sample requested from Settings is account usage with no book.
        reject(
            """SELECT 1 FROM ledger WHERE book<0 OR (book=0 AND (kind!='TTS' OR provider!='MOSS'))
            OR sent_at<0 OR quantity<0 OR minimum<0 OR maximum<minimum
            OR hit<0 OR miss<0 OR output<0 LIMIT 1"""
        )
        db.rawQuery("SELECT DISTINCT day FROM ledger UNION SELECT day FROM journal_day", null)
            .use { c ->
                while (c.moveToNext()) require(
                    java.time.LocalDate.parse(c.getString(0)).year in 1..9999
                )
            }
        db.rawQuery("SELECT DISTINCT kind,provider,model,unit FROM ledger", null).use { c ->
            while (c.moveToNext()) Meter(
                ServiceKind.valueOf(c.getString(0)),
                c.getString(1),
                c.getString(2),
                c.getString(3),
            )
        }
        db.rawQuery("SELECT DISTINCT origin,band FROM ledger", null).use { c ->
            while (c.moveToNext()) {
                UsageOrigin.valueOf(c.getString(0))
                RateBand.valueOf(c.getString(1))
            }
        }
        reject(
            "SELECT 1 FROM books WHERE id<=0 OR NOT EXISTS (SELECT 1 FROM chapters WHERE book=books.id) LIMIT 1"
        )
        reject(
            "SELECT 1 FROM chapters WHERE id<=0 OR num<=0 OR total<marked OR marked<0 OR total>1000000 OR chars<0 LIMIT 1"
        )
        reject(
            "SELECT 1 FROM lines WHERE num<1 OR mood NOT BETWEEN 0 AND ${moods.lastIndex} OR size<0 OR duration<0 LIMIT 1"
        )
        reject("SELECT 1 FROM reading r JOIN chapters c ON c.id=r.ch WHERE r.book!=c.book LIMIT 1")
        reject(
            "SELECT 1 FROM text_rules WHERE book!=0 AND book NOT IN (SELECT id FROM books) LIMIT 1"
        )
        val lastPart = (MAX_BOOK_BYTES - 1) / TEXT_CHUNK
        reject(
            """SELECT 1 FROM text_sources WHERE part NOT BETWEEN 0 AND $lastPart
            OR (part=$lastPart AND length(rtrim(raw,'='))*3/4 > ${MAX_BOOK_BYTES - lastPart * TEXT_CHUNK})
            LIMIT 1"""
        )
        db.rawQuery("SELECT book,pattern,replacement,flags FROM text_rules", null).use { c ->
            while (c.moveToNext()) TextRule(
                    c.getLong(0),
                    c.getString(1),
                    c.getString(2),
                    c.getInt(3),
                )
                .matcher
        }
        db.execSQL(
            """UPDATE chapters SET ready=(SELECT count(*) FROM lines WHERE ch=chapters.id AND clip!=''),
            duration=coalesce((SELECT sum(duration) FROM lines WHERE ch=chapters.id),0)"""
        )
        reject(
            "SELECT 1 FROM chapters WHERE ready>marked OR marked!=(SELECT count(*) FROM lines WHERE ch=chapters.id) LIMIT 1"
        )
        // The ledger intentionally survives individual book deletions. Never reassign such a book
        // id.
        db.execSQL(
            """INSERT INTO sqlite_sequence(name,seq) SELECT 'books',0 WHERE NOT EXISTS
            (SELECT 1 FROM sqlite_sequence WHERE name='books')"""
        )
        db.execSQL(
            """UPDATE sqlite_sequence SET seq=max(seq,coalesce((SELECT max(book) FROM ledger),0)) WHERE name='books'"""
        )
    }

    fun assets(db: SQLiteDatabase, audio: Boolean, accept: (String, Long) -> Unit) {
        db.rawQuery(
                "SELECT cover FROM book_art UNION SELECT target FROM chapter_art WHERE kind='image' ORDER BY 1",
                null,
            )
            .use { c ->
                while (c.moveToNext()) {
                    val digest = c.getString(0)
                    require(hash.matches(digest)) { "图片标识无效" }
                    accept(digest, 0)
                }
            }
        if (audio)
            db.rawQuery("SELECT DISTINCT clip,size FROM lines WHERE clip!='' ORDER BY clip", null)
                .use { c ->
                    while (c.moveToNext()) {
                        val digest = c.getString(0)
                        val size = c.getLong(1)
                        require(hash.matches(digest) && size > 0) { "音频标识无效" }
                        accept(digest, size)
                    }
                }
    }
}
