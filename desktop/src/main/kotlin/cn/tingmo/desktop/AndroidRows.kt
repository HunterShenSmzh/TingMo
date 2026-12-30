package cn.tingmo.desktop

import java.io.DataInputStream
import java.sql.Connection

// The wire order is ArchiveRows.tables on Android. Only the column constants
// below are ever used as SQL. Account owners, routing fingerprints, service
// credentials and job rows are skipped, including in the temporary database.
private val portable =
    mapOf(
        "books" to "id name author format recent chapter line offset",
        "chapters" to "id book num title body total marked",
        "roles" to "book name gender age style aliases voice locked priority leadRole brief",
        "lines" to "ch num source role mood pause clip size speech lang",
        "cue_flags" to "ch num created",
        "reading" to "book ch anchor opened",
        "bookmarks" to "ch anchor quote note",
        "cue_meta" to "ch num start_at hints",
        "chapter_notes" to "ch summary",
        "shelf_groups" to "id name",
        "shelf_members" to "book grp",
        "shelf_details" to "book pinned description",
        "book_art" to "book cover",
        "source_books" to "book host link",
        "source_entries" to "ch link",
        // Only the presence of a solo script and the local-splitting bit are portable. The
        // Android voice field may carry a provider-specific identifier or private sample.
        "production_solo" to "ch plain",
        "dub_books" to "book mode",
        "dub_chapters" to "ch mode",
        "dub_lines" to "ch num target words",
        "chapter_art" to "ch seq anchor width kind target label plate",
        "playlist" to "ch ord",
        "series" to "id title dict",
        "series_books" to "book sid ord",
        "series_people" to
            "sid name gender age style aliases voice locked priority lead brief traits relations habits",
        "series_local" to "book name",
        "volume_dict" to "book dict",
        "voice_labels" to "id label hidden",
        "ledger" to
            "book day kind provider model unit quantity minimum maximum hit miss output origin band",
        "journal_day" to "book day reading listening",
        "text_sources" to "book part raw",
        "text_rules" to "id book pattern replacement flags",
        "chapter_extras" to "ch reason",
        "shelf_detached" to "book",
        "book_unfiltered" to "book",
        "series_unfiltered" to "sid",
    )
private val textColumns =
    setOf(
        "name",
        "host",
        "link",
        "author",
        "description",
        "format",
        "title",
        "body",
        "source",
        "role",
        "clip",
        "speech",
        "mode",
        "words",
        "quote",
        "note",
        "cover",
        "kind",
        "target",
        "label",
        "gender",
        "age",
        "style",
        "aliases",
        "voice",
        "brief",
        "lang",
        "hints",
        "summary",
        "dict",
        "traits",
        "relations",
        "habits",
        "provider",
        "model",
        "unit",
        "origin",
        "band",
        "day",
        "raw",
        "pattern",
        "replacement",
        "reason",
    )

private fun storage(name: String, key: String) =
    when {
        key == "minimum" || key == "maximum" -> "REAL"
        key in textColumns || (name == "voice_labels" && key == "id") -> "TEXT"
        else -> "INTEGER"
    }

private val column = Regex("[a-zA-Z_][a-zA-Z0-9_]{0,63}")

private fun mobileTables(version: Int) = buildList {
    addAll(listOf("books", "chapters", "roles", "lines"))
    if (version >= 17) add("cue_flags")
    addAll(
        listOf(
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
        )
    )
    if (version >= 15) addAll(listOf("dub_books", "dub_chapters", "dub_lines"))
    if (version >= 18)
        addAll(listOf("series", "series_books", "series_people", "series_local", "volume_dict"))
    if (version >= 19) addAll(listOf("proofs", "render_keys"))
    if (version >= 20) add("voice_labels")
    if (version >= 21)
        addAll(listOf("chapter_extras", "book_unfiltered", "series_unfiltered", "shelf_detached"))
    if (version >= 23) addAll(listOf("role_readers", "role_origins"))
}

private data class Field(val type: String, val slot: Int)

internal fun Connection.createMobileTables() {
    createStatement().use { s ->
        for ((name, columns) in portable) {
            val definition =
                columns.split(" ").joinToString(",") { key ->
                    val type = storage(name, key)
                    "$key $type NOT NULL"
                }
            s.execute("CREATE TEMP TABLE m_$name($definition)")
        }
    }
}

internal fun Connection.mobileRows(
    input: DataInputStream,
    size: Long,
    schema: Int,
    stats: Boolean = true,
) {
    createMobileTables()
    var rows = 0
    var textSize = 0L
    val discard = ByteArray(8192)
    for (name in mobileTables(schema)) {
        require(input.readUTF() == name)
        val keys =
            if (!stats && (name == "journal_day" || name == "ledger")) emptyList()
            else portable[name]?.split(" ").orEmpty()
        val count = input.readInt()
        require(count in 1..96)
        val found = mutableSetOf<String>()
        val fields =
            List(count) {
                val key = input.readUTF()
                val type = input.readUTF()
                require(column.matches(key) && found.add(key))
                require(type == "INTEGER" || type == "TEXT" || type == "REAL")
                val slot = keys.indexOf(key) + 1
                if (slot > 0) require(type == storage(name, key))
                Field(type, slot)
            }
        val defaults =
            when (name) {
                "ledger" -> listOf("origin", "band")
                "chapters" -> listOf("total", "marked")
                "shelf_details" -> listOf("description")
                else -> emptyList()
            }.filter { it !in found }
        val complete = (found + defaults).containsAll(keys)
        // Older archives without optional metadata remain usable as offline libraries.
        require(
            complete ||
                name == "source_books" ||
                name == "source_entries" ||
                name == "production_solo" ||
                name == "ledger" ||
                name == "chapter_notes" ||
                name == "chapter_extras" ||
                name == "shelf_detached" ||
                name in setOf("dub_books", "dub_chapters", "dub_lines")
        )
        val write =
            if (!complete || keys.isEmpty()) null
            else
                prepareStatement(
                    "INSERT INTO m_$name VALUES(" + keys.joinToString(",") { "?" } + ")"
                )
        write.use {
            while (true) {
                val flag = input.readUnsignedByte()
                if (flag == 0) break
                require(flag == 1 && ++rows <= 10_000_000)
                var rowSize = 0
                for ((type, slot) in fields) {
                    when (type) {
                        "INTEGER" -> {
                            val value = input.readLong()
                            if (write != null && slot > 0) {
                                require(value in -2147483648L..9007199254740991L)
                                write.setLong(slot, value)
                            }
                        }
                        "REAL" -> {
                            val amount = input.readDouble()
                            require(amount.isFinite())
                            if (write != null && slot > 0) write.setDouble(slot, amount)
                        }
                        "TEXT" -> {
                            val n = input.readInt()
                            require(n in 0..(1536 * 1024 - rowSize))
                            rowSize += n
                            textSize += n
                            require(textSize <= size)
                            if (write != null && slot > 0) {
                                val raw = ByteArray(n)
                                input.readFully(raw)
                                val text = raw.decodeToString(throwOnInvalidSequence = true)
                                require('\u0000' !in text)
                                write.setString(slot, text)
                            } else {
                                var left = n
                                while (left > 0) {
                                    val part = minOf(left, discard.size)
                                    input.readFully(discard, 0, part)
                                    left -= part
                                }
                            }
                        }
                    }
                }
                for (key in defaults) {
                    val slot = keys.indexOf(key) + 1
                    when (key) {
                        "origin" -> write?.setString(slot, "OLD")
                        "band" -> write?.setString(slot, "FLAT")
                        in textColumns -> write?.setString(slot, "")
                        else -> write?.setInt(slot, 0)
                    }
                }
                write?.executeUpdate()
            }
        }
    }
    createStatement().use { s ->
        for ((table, key) in
            listOf(
                "books" to "id",
                "chapters" to "id",
                "lines" to "ch,num",
                "cue_meta" to "ch,num",
                "chapter_notes" to "ch",
                "shelf_groups" to "id",
                "shelf_details" to "book",
                "reading" to "book",
                "series" to "id",
                "series_books" to "book",
                "roles" to "book,name",
                "series_people" to "sid,name",
                "series_local" to "book,name",
                "journal_day" to "day,book",
                "volume_dict" to "book",
                "dub_books" to "book",
                "dub_chapters" to "ch",
                "dub_lines" to "ch,num",
                "text_sources" to "book,part",
                "chapter_art" to "ch,seq",
                "book_art" to "book",
            )) s.execute("CREATE UNIQUE INDEX key_$table ON m_$table($key)")
        s.execute("CREATE UNIQUE INDEX chapter_num ON m_chapters(book,num)")
        s.execute("CREATE INDEX mobile_assets ON m_chapter_art(kind,target)")
        s.execute("CREATE INDEX mobile_cover ON m_book_art(cover)")
        s.execute("CREATE INDEX mobile_lines ON m_lines(clip,size)")
        s.execute("CREATE INDEX mobile_groups ON m_shelf_members(book,grp)")
        s.execute("CREATE INDEX mobile_source_links ON m_source_entries(ch)")
    }
}
