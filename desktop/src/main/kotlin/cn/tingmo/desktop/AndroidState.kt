package cn.tingmo.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.sql.Connection
import java.time.LocalDate
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

private val styleKey =
    Regex(
        """(?:style\.[0-6]\.)?(?:size|font|weight|line|letter|paragraph|indent|justify|bottomAlign|underline|title|titleSize|aboveTitle|belowTitle|left|right|top|bottom|turn|split|transform|opacity|(?:show|line|space|margin)(?:top|bottom)|(?:top|bottom)[0-2])|(?:ink|paper)\.[0-6]|day|night|appearanceMode|speakerMode|spread|continuous|shared|theme"""
    )

private fun JSONObject.fields(allowed: (String) -> Boolean): JSONObject {
    val result = JSONObject()
    for (k in keySet()) {
        if (k.length > 48 || !allowed(k)) continue
        val value = get(k)
        if (value is Boolean || value is Number) result.put(k, value)
    }
    return result
}

private val listenKeys =
    setOf(
        "speed",
        "pacing",
        "minimumGap",
        "align",
        "expression",
        "skipLongSilence",
        "backSeconds",
        "forwardSeconds",
        "playerTheme",
    )
private val shelfKeys = setOf("grid", "sort", "desc", "columns")
private val readerKeys =
    setOf("tap", "autoTime", "select", "timeout", "systemBrightness", "brightness")

private fun readerKey(name: String) =
    name.length <= 48 &&
        (name in readerKeys ||
            name in mobilePapers ||
            name in mobileZones ||
            styleKey.matches(name))

// Never forward arbitrary preference strings or account settings to the shell.
private fun publicPreferences(prefs: JSONObject): JSONObject {
    val result = JSONObject()
    prefs.optJSONObject("listen")?.let { listen ->
        result.put("listen", listen.fields { it in listenKeys })
    }
    prefs.optJSONObject("options")?.let { options ->
        options.getBooleanOrNull("freeDialogue")?.let { result.put("unquoted", it) }
        for (name in listOf("pronunciation", "rhythm")) {
            options.getBooleanOrNull(name)?.let { result.put(name, it) }
        }
    }
    prefs.optJSONObject("reading-v1")?.let { reader ->
        result.put("reader", reader.fields(::readerKey))
    }
    prefs.optJSONObject("shelf-ui")?.let { shelf ->
        result.put("shelf", shelf.fields { it in shelfKeys })
    }
    val raw = prefs.optJSONObject("reader-themes")?.opt("profiles") as? String
    if (raw != null && raw.length <= 192 * 1024) {
        val archive = runCatching { JSONObject(raw) }.getOrNull()
        if (archive?.optString("format") == "tingmo-reader/1") {
            val profiles = archive.optJSONArray("themes")
            val themes = JSONArray()
            val rgb = Regex("#[a-fA-F0-9]{6}")
            if (profiles != null)
                for (i in 0 until minOf(40, profiles.length())) {
                    val row = profiles.optJSONObject(i) ?: continue
                    val name = portableText(row.optString("name"), 36)
                    val paper = row.optString("paper")
                    val ink = row.optString("ink")
                    if (name.isBlank() || !rgb.matches(paper) || !rgb.matches(ink)) continue
                    val display = row.optJSONObject("display") ?: continue
                    themes.put(
                        JSONObject()
                            .put("name", name)
                            .put("paper", paper)
                            .put("ink", ink)
                            .put(
                                "display",
                                display.fields { it == "image" || styleKey.matches(it) },
                            )
                    )
                }
            result.put("themes", themes)
        }
    }
    return result
}

private val mobileZones = (0..8).map { "zone" + it }.toSet()
private val mobilePapers = (0..6).map { "image." + it }.toSet()

private fun JSONObject.getBooleanOrNull(name: String) = opt(name) as? Boolean

// ArchiveSettings always exports per-book fields with the library, including
// when general settings were not backed up or the user did not request them.
internal fun mobileLibraryPreferences(
    raw: JSONObject,
    library: Boolean,
    settings: Boolean,
    stats: Boolean,
): JSONObject {
    val result = JSONObject()
    if (settings) {
        raw.optJSONObject("listen")?.let {
            result.put("listen", it.fields { k -> k in listenKeys })
        }
        raw.optJSONObject("options")?.let { source ->
            val options = source.fields { it in setOf("freeDialogue", "pronunciation", "rhythm") }
            (source.opt("dict") as? String)?.let { options.put("dict", it) }
            result.put("options", options)
        }
        raw.optJSONObject("shelf-ui")?.let { source ->
            val shelf = source.fields { it in shelfKeys }
            if (library) (source.opt("positions") as? String)?.let { shelf.put("positions", it) }
            result.put("shelf-ui", shelf)
        }
        (raw.optJSONObject("reader-themes")?.opt("profiles") as? String)?.let {
            result.put("reader-themes", JSONObject().put("profiles", it))
        }
    }
    val source = raw.optJSONObject("reading-v1") ?: return result
    val reader = JSONObject()
    val byBook = Regex("""(purify|seconds)\.[0-9]{1,16}""")
    for (name in source.keySet()) {
        val value = source.get(name)
        if (byBook.matches(name)) {
            if (!library) continue
            if (name.startsWith("purify.") && value is Boolean) reader.put(name, value)
            if (stats && name.startsWith("seconds.") && (value is Int || value is Long)) {
                val seconds = (value as Number).toLong()
                if (seconds in 1L..Int.MAX_VALUE.toLong()) reader.put(name, seconds)
            }
        } else if (settings && readerKey(name) && (value is Boolean || value is Number))
            reader.put(name, value)
    }
    if (!reader.isEmpty) result.put("reading-v1", reader)
    return result
}

// Android stores a folder as one "series-N" grid slot. Desktop orders individual
// books before folding them, so expand only known folders in their saved volume order.
internal fun Connection.mobileShelfOrder(raw: Any?) {
    if (raw !is String || raw.isBlank() || raw.length > 1024 * 1024) return
    val books = mutableSetOf<Long>()
    val folders = mutableMapOf<Long, MutableList<Long>>()
    createStatement().use { s ->
        s.executeQuery(
                """SELECT b.id, v.sid FROM books b
                LEFT JOIN m_series_books v ON v.book=b.id
                ORDER BY v.sid, v.ord, b.id"""
            )
            .use { rows ->
                while (rows.next()) {
                    val book = rows.getLong(1)
                    if (book !in 1L..9007199254740991L) continue
                    books.add(book)
                    val sid = rows.getLong(2)
                    if (sid > 0) folders.getOrPut(sid) { mutableListOf() }.add(book)
                }
            }
    }
    val order = linkedSetOf<Long>()
    for (key in raw.splitToSequence(',')) {
        val id = key.removePrefix("series-").toLongOrNull() ?: continue
        if (key.startsWith("series-")) folders.remove(id)?.let { order.addAll(it) }
        else if (id in books) order.add(id)
    }
    if (order.isNotEmpty()) saveShelfState("shelf", JSONObject().put("order", JSONArray(order)))
}

internal fun Connection.mobileShelfMetadata() {
    // A phone folder ID represents a local path and cannot move between devices.
    // A user's decision to keep a book out of automatic folders is portable.
    val detached = JSONArray()
    createStatement().use { s ->
        s.executeQuery(
                """SELECT DISTINCT b.id FROM m_shelf_detached d JOIN books b ON d.book=b.id"""
            )
            .use { rows -> while (rows.next()) detached.put(rows.getLong(1)) }
        // Preserve only the EPUB hints that an offline import can otherwise lose.
        // The normal text and title checks still decide whether to skip the chapter.
        s.execute(
            """INSERT INTO chapter_types(book,chapter,kind)
            SELECT c.book,c.num,CASE x.reason
              WHEN '目录' THEN 'toc' WHEN '封面与扉页' THEN 'titlepage' ELSE 'copyright-page' END
            FROM m_chapter_extras x JOIN m_chapters c ON c.id=x.ch
            WHERE x.reason IN ('目录','封面与扉页','版权与出版信息')
            GROUP BY c.id HAVING count(*)=1"""
        )
    }
    if (!detached.isEmpty)
        saveShelfState(
            "folders",
            JSONObject().put("bindings", JSONArray()).put("detached", detached),
        )
}

internal fun Connection.mobileJournal(target: File, summary: JSONObject, reader: JSONObject?) {
    val file = File(target, "usage.json")
    var count = 0
    var charges = 0
    // Legacy seconds are cumulative. Keep only the amount not already covered
    // by dated millisecond records. Never attribute this remainder to today.
    val undated = mutableMapOf<Long, Long>()
    createStatement().use { s ->
        if (reader != null)
            s.executeQuery("SELECT id FROM books").use { books ->
                while (books.next()) {
                    val id = books.getLong(1)
                    val seconds = reader.optLong("seconds." + id, 0L)
                    if (seconds in 1L..Int.MAX_VALUE.toLong()) undated[id] = seconds * 1000
                }
            }
        s.executeQuery(
                """SELECT j.day,j.book,j.reading,j.listening FROM m_journal_day j
        JOIN books b ON b.id=j.book ORDER BY j.day,j.book"""
            )
            .use { r ->
                Files.newBufferedWriter(file.toPath(), Charsets.UTF_8, CREATE_NEW, WRITE).use { out
                    ->
                    out.write("{\"version\":1,\"days\":{")
                    var current = ""
                    while (r.next()) {
                        val date = r.getString(1)
                        if (date != current) {
                            require(date.length == 10 && LocalDate.parse(date).toString() == date)
                            if (current.isNotEmpty()) out.write("},")
                            out.write("\"" + date + "\":{")
                            current = date
                        } else out.write(",")
                        val read = r.getLong(3)
                        val listen = r.getLong(4)
                        require(read >= 0 && listen >= 0 && ++count <= 1000000)
                        val id = r.getLong(2)
                        undated[id]?.let {
                            if (it > read) undated[id] = it - read else undated.remove(id)
                        }
                        out.write("\"" + r.getLong(2) + "\":[" + read + "," + listen + "]")
                    }
                    if (current.isNotEmpty()) out.write("}")
                    out.write("}")
                    if (undated.isNotEmpty()) {
                        val carry = JSONObject()
                        for ((id, ms) in undated) carry.put(id.toString(), ms)
                        out.write(",\"undatedRead\":" + carry.toString())
                        summary.put("undatedBooks", undated.size)
                    }
                    out.write(",\"charges\":[")
                    charges = writeMobileCharges(out)
                    out.write("]}")
                }
            }
    }
    require(file.length() <= 32L * MOBILE_MB)
    summary
        .put("stats", count > 0 || charges > 0 || undated.isNotEmpty())
        .put("usageBytes", file.length())
}

internal fun Connection.mobileTexts(prefs: JSONObject, summary: JSONObject) {
    prepareStatement("INSERT INTO text_sources(book,part,raw) VALUES(?,?,?)").use { write ->
        createStatement().use { s ->
            s.executeQuery(
                    """SELECT m.book,m.part,m.raw FROM m_text_sources m JOIN books b ON b.id=m.book
                WHERE b.format LIKE 'TXT%' OR b.format='粘贴文本' ORDER BY m.book,m.part"""
                )
                .use { r ->
                    var current = 0L
                    var next = 0
                    var total = 0
                    while (r.next()) {
                        val book = r.getLong(1)
                        if (current != book) {
                            current = book
                            next = 0
                            total = 0
                        }
                        val raw = r.getString(3)
                        require(r.getLong(2) == next.toLong() && raw.length <= 65536)
                        val bytes = Base64.getDecoder().decode(raw)
                        total += bytes.size
                        require(bytes.size in 1..49152 && total <= 64 * MOBILE_MB)
                        write.setLong(1, book)
                        write.setInt(2, next++)
                        write.setBytes(3, bytes)
                        write.executeUpdate()
                    }
                }
        }
    }
    var skipped = 0
    val reader = prefs.optJSONObject("reading-v1")
    prepareStatement("INSERT INTO desktop_state(name,data) VALUES(?,?)").use { write ->
        var current = -1L
        var rules = JSONArray()
        fun finish() {
            if (current < 0) return
            val enabled = reader?.getBooleanOrNull("purify." + current) ?: true
            write.setString(1, "text-filters-" + current)
            write.setString(2, JSONObject().put("enabled", enabled).put("rules", rules).toString())
            write.executeUpdate()
        }
        createStatement().use { s ->
            s.executeQuery(
                    """SELECT t.book,t.pattern,t.replacement,t.flags FROM m_text_rules t
                WHERE t.book=0 OR t.book IN (SELECT id FROM books) ORDER BY t.book,t.id"""
                )
                .use { r ->
                    while (r.next()) {
                        val id = r.getLong(1)
                        if (id != current) {
                            finish()
                            rules = JSONArray()
                            current = id
                        }
                        val pattern = r.getString(2)
                        val replacement = r.getString(3)
                        val flags = r.getInt(4)
                        if (
                            rules.length() >= 100 ||
                                flags !in 1..63 ||
                                flags and 15 == 0 ||
                                portableText(pattern, 160).isEmpty() ||
                                replacement.length > 160 ||
                                (replacement.isNotBlank() &&
                                    portableText(replacement, 160).isEmpty()) ||
                                (flags and 16 != 0 &&
                                    runCatching { safeExpression(pattern) }.isFailure)
                        ) {
                            skipped++
                            continue
                        }
                        rules.put(
                            JSONObject()
                                .put("pattern", pattern)
                                .put("replacement", replacement)
                                .put("flags", flags)
                        )
                    }
                }
        }
        finish()
    }
    // A book that only used global rules may have no per-book row at all.
    if (reader != null)
        prepareStatement("INSERT OR IGNORE INTO desktop_state(name,data) VALUES(?,?)").use { write
            ->
            createStatement().use { s ->
                s.executeQuery("SELECT id FROM books").use { books ->
                    while (books.next()) {
                        val id = books.getLong(1)
                        if (reader.getBooleanOrNull("purify." + id) != false) continue
                        write.setString(1, "text-filters-" + id)
                        write.setString(2, """{"enabled":false,"rules":[]}""")
                        write.executeUpdate()
                    }
                }
            }
        }
    summary.put("skippedRules", skipped)
}

internal fun Connection.mobileState(
    archive: MobileArchive,
    target: File,
    stats: Boolean,
    summary: JSONObject,
) {
    if (stats) mobileJournal(target, summary, archive.preferences.optJSONObject("reading-v1"))
    if (archive.library) mobileShelfMetadata()
    mobileTexts(archive.preferences, summary)
    mobileScenes(summary)
    if (!archive.includeSettings) return
    if (archive.library)
        mobileShelfOrder(archive.preferences.optJSONObject("shelf-ui")?.opt("positions"))
    val prefs = publicPreferences(archive.preferences)
    val languages = mobileLanguagesByBook()
    if (!languages.isEmpty) prefs.put("languages", languages)
    val exceptions = JSONArray()
    createStatement().use { s ->
        s.executeQuery(
                """SELECT 'book:'||a.book FROM m_book_unfiltered a JOIN books b ON b.id=a.book
            UNION SELECT 'series:'||substr(s.title,1,80) FROM m_series_unfiltered a JOIN m_series s ON s.id=a.sid"""
            )
            .use { r ->
                var size = 0
                while (r.next()) {
                    val value = portableText(r.getString(1), 88)
                    if (value.isEmpty()) continue
                    size += value.toByteArray().size + 3
                    if (size > 512 * 1024) break
                    exceptions.put(value)
                }
            }
    }
    if (!exceptions.isEmpty) prefs.put("unfilteredBooks", exceptions)
    summary.put("mobilePreferences", prefs)
}
