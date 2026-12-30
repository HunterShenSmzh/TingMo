package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.CancellationException

// Each full chunk fits one 64 KiB Base64 field in existing backups.
internal const val TEXT_CHUNK = 49152

internal fun createTextTables(db: SQLiteDatabase) {
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS text_sources(book INTEGER REFERENCES books(id) ON DELETE CASCADE,part INTEGER,raw TEXT NOT NULL,PRIMARY KEY(book,part))"
    )
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS text_rules(id INTEGER PRIMARY KEY AUTOINCREMENT,book INTEGER NOT NULL,pattern TEXT NOT NULL,replacement TEXT NOT NULL,flags INTEGER NOT NULL)"
    )
    db.execSQL(
        "CREATE TRIGGER IF NOT EXISTS forget_rules AFTER DELETE ON books BEGIN DELETE FROM text_rules WHERE book=old.id; END"
    )
}

internal fun storeSource(
    db: SQLiteDatabase,
    id: Long,
    source: () -> InputStream,
    cancel: () -> Boolean,
) {
    if (
        db.rawQuery("SELECT 1 FROM text_sources WHERE book=? LIMIT 1", arrayOf(id.toString())).use {
            it.moveToFirst()
        }
    )
        return
    source().use { input ->
        val buffer = ByteArray(TEXT_CHUNK)
        val encoder = Base64.getEncoder()
        var size = 0L
        db.compileStatement("INSERT INTO text_sources VALUES(?,?,?)").use { st ->
            while (true) {
                if (cancel()) throw CancellationException("已停止导入")
                var n = 0
                while (n < buffer.size) {
                    val read = input.read(buffer, n, buffer.size - n)
                    if (read < 0) break
                    n += read
                }
                if (n == 0) break
                require(size + n <= MAX_BOOK_BYTES) { "文件超过 64 MB" }
                st.bindLong(1, id)
                st.bindLong(2, size / TEXT_CHUNK)
                st.bindString(3, encoder.encodeToString(if (n == buffer.size) buffer else buffer.copyOf(n)))
                st.executeInsert()
                size += n
            }
        }
    }
}

internal fun Library.refine(book: Book, temp: File, encoding: String, pattern: String): BookInput {
    val custom = pattern.takeIf { it.isNotBlank() }?.let { safePattern(it) }
    temp.outputStream().buffered().use { out ->
        readableDatabase
            .rawQuery(
                "SELECT raw FROM text_sources WHERE book=? ORDER BY part",
                arrayOf(book.id.toString()),
            )
            .use { c ->
                var size = 0
                while (c.moveToNext()) {
                    val bytes = Base64.getDecoder().decode(c.getString(0))
                    size += bytes.size
                    require(size <= MAX_BOOK_BYTES)
                    out.write(bytes)
                }
            }
    }
    val result =
        when {
            temp.length() == 0L -> {
                require(encoding == "自动") { "旧书没有原始文件，请重新选择 TXT 文件以更改编码" }
                temp.bufferedWriter().use { writer ->
                    for (chapter in chapters(book.id)) {
                        writer.appendLine(chapter.title)
                        writer.appendLine(body(chapter.id))
                    }
                }
                openText(temp, book.name, "UTF-8", custom).copy(format = book.format, source = null)
            }
            book.format.startsWith("粘贴") ->
                openText(temp, book.name, "UTF-8", custom).copy(format = book.format)
            else -> openText(temp, book.name, encoding, custom)
        }
    return result.copy(title = book.name + " · 重排", author = book.author)
}

internal fun safePattern(expression: String): Regex {
    require(expression.length in 1..160 && expression.isNotBlank()) { "表达式需为 1 至 160 个字符" }
    require(!Regex("""\([^()]*[+*][^()]*\)\s*[+*{]""").containsMatchIn(expression)) { "请避免嵌套重复匹配" }
    val rule =
        try {
            Regex(expression, RegexOption.MULTILINE)
        } catch (_: IllegalArgumentException) {
            error("正则表达式无效，请检查括号和转义")
        }
    require(!rule.matches("")) { "规则不能匹配空文本" }
    return rule
}

internal const val DISPLAY = 1
internal const val ANALYSIS = 2
internal const val VOICE = 4
internal const val TITLE = 8
internal const val REGEX = 16
internal const val DISABLED = 32

internal data class TextRule(
    val book: Long,
    val pattern: String,
    val replacement: String,
    val flags: Int,
    val id: Long = 0,
) {
    fun enabled(stage: Int) = flags and stage != 0 && flags and DISABLED == 0

    val matcher by lazy {
        require(
            pattern.isNotBlank() &&
                pattern.length <= 160 &&
                replacement.length <= 160 &&
                flags and 15 != 0
        ) {
            "请填写匹配文本并选择作用范围"
        }
        if (flags and REGEX != 0) safePattern(pattern) else Regex.fromLiteral(pattern)
    }
}

internal fun Library.filters(book: Long): List<TextRule> =
    readableDatabase
        .rawQuery(
            "SELECT book,pattern,replacement,flags,id FROM text_rules WHERE book=0 OR book=? ORDER BY book,id",
            arrayOf(book.toString()),
        )
        .use { c ->
            buildList {
                while (c.moveToNext()) add(
                    TextRule(
                        c.getLong(0),
                        c.getString(1),
                        c.getString(2),
                        c.getInt(3),
                        c.getLong(4),
                    )
                )
            }
        }

internal fun Library.saveRule(rule: TextRule) {
    rule.matcher
    if (rule.id == 0L) {
        require(filters(rule.book).size < 100) { "规则数量已达上限" }
        writableDatabase.execSQL(
            "INSERT INTO text_rules(book,pattern,replacement,flags) VALUES(?,?,?,?)",
            arrayOf<Any>(rule.book, rule.pattern, rule.replacement, rule.flags),
        )
    } else
        writableDatabase.execSQL(
            "UPDATE text_rules SET book=?,pattern=?,replacement=?,flags=? WHERE id=?",
            arrayOf<Any>(rule.book, rule.pattern, rule.replacement, rule.flags, rule.id),
        )
    changed()
}

internal data class Filtered(val text: String, val source: IntArray)

internal fun List<TextRule>.transform(raw: String, stage: Int): Filtered {
    var current = Filtered(raw, IntArray(raw.length + 1) { it })
    val limit = maxOf(4096, raw.length * 4 + 256)
    for (rule in this) {
        if (!rule.enabled(stage)) continue
        val input = current.text
        val m = rule.matcher.toPattern().matcher(input)
        if (!m.find()) continue
        val out = StringBuilder()
        val pos = IntArray(limit + 1)
        var prev = 0
        fun copy(to: Int) {
            require(out.length + to - prev <= limit) { "替换内容增长过多，请调整净化规则" }
            current.source.copyInto(pos, out.length, prev, to)
            out.append(input, prev, to)
        }
        do {
            if (m.end() == m.start()) continue
            copy(m.start())
            val v =
                if (rule.flags and REGEX == 0) rule.replacement
                else
                    Regex("""[$]([0-9])""").replace(rule.replacement) { hit ->
                        val n = hit.groupValues[1].toInt()
                        if (n <= m.groupCount()) m.group(n).orEmpty() else hit.value
                    }
            require(out.length + v.length <= limit) { "替换内容增长过多，请调整净化规则" }
            for (j in v.indices) pos[out.length + j] =
                current.source[m.start() + (j.toLong() * (m.end() - m.start()) / v.length).toInt()]
            out.append(v)
            prev = m.end()
        } while (m.find())
        copy(input.length)
        pos[out.length] = raw.length
        current = Filtered(out.toString(), pos.copyOf(out.length + 1))
    }
    return current
}

internal fun List<TextRule>.clean(text: String, stage: Int) =
    if (none { it.enabled(stage) }) text else transform(text, stage).text

internal fun typesetFiltered(
    title: String,
    body: String,
    style: Typesetting,
    dp: Float,
    sp: Float,
    highlight: String,
    filters: List<TextRule>,
): PageText {
    return runCatching {
        val filtered = filters.transform(body, DISPLAY)
        val page = typeset(title, filtered.text, style, dp, sp, highlight)
        PageText(
            page.text,
            IntArray(page.source.size) { filtered.source[page.source[it]] },
            page.contentStart,
        )
    }
        .getOrElse { typeset(title, body, style, dp, sp, highlight) }
}

/** Keep all playback metadata outside the TTS model, including custom provider templates. */
internal fun Cue.withoutSoundTracks(): Cue {
    if (scene.isEmpty() && score.isEmpty() && !hints.keepScene && !hints.keepScore) return this
    return copy(hints = hints.copy(scene = "", score = "", keepScene = false, keepScore = false))
}

internal fun List<TextRule>.forSpeech(source: Cue): Cue {
    val cue = source.withoutSoundTracks()
    if (cue.speech.isNotBlank()) return cue
    cue.dub?.let { draft ->
        return cue.copy(
            lang = draft.target,
            speech = if (draft.words == cue.text) "" else draft.words,
        )
    }
    val words = clean(cue.text, VOICE)
    return if (words == cue.text) cue else cue.copy(speech = words)
}
