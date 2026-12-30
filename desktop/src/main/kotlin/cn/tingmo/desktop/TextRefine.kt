package cn.tingmo.desktop

import cn.tingmo.app.BookInput
import cn.tingmo.app.ChapterWriter
import cn.tingmo.app.MAX_BOOK_BYTES
import cn.tingmo.app.Part
import cn.tingmo.app.openText
import com.google.re2j.Pattern
import java.io.File
import java.io.InputStream
import java.io.Reader
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import org.json.JSONArray
import org.json.JSONObject

private const val CHUNK = 49152
internal val textEncodings =
    setOf("自动", "UTF-8", "UTF-16LE", "UTF-16BE", "GB18030", "GBK", "Big5", "Shift_JIS")

internal fun Connection.sourceTable() {
    createStatement().use {
        it.execute(
            """CREATE TABLE IF NOT EXISTS text_sources(
            book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
            part INTEGER NOT NULL,raw BLOB NOT NULL,PRIMARY KEY(book,part))"""
        )
    }
}

private fun Connection.hasSource(book: Long) =
    prepareStatement("SELECT 1 FROM text_sources WHERE book=? LIMIT 1").use {
        it.setLong(1, book)
        it.executeQuery().use { r -> r.next() }
    }

internal fun Connection.storeSource(book: Long, input: BookInput) {
    val source = input.source ?: return
    if (!input.format.startsWith("TXT") || hasSource(book)) return
    source.inputStream().use { storeRaw(book, it) }
}

internal fun Connection.storePaste(book: Long, text: String) {
    if (hasSource(book)) return
    transaction { text.byteInputStream().use { storeRaw(book, it) } }
}

private fun Connection.storeRaw(book: Long, source: InputStream) {
    prepareStatement("INSERT INTO text_sources(book,part,raw) VALUES(?,?,?)").use { write ->
        var part = 0
        var total = 0L
        while (true) {
            val data = source.readNBytes(CHUNK)
            if (data.isEmpty()) break
            total += data.size
            require(total <= MAX_BOOK_BYTES) { "文本超过 64 MB" }
            write.setLong(1, book)
            write.setInt(2, part++)
            write.setBytes(3, data)
            write.executeUpdate()
        }
    }
}

// Old desktop libraries and updated editions can be reconstructed from their current chapters.
// Never let this fallback masquerade as original bytes for a change of character encoding.
private fun Connection.restoreText(book: Long, file: File): Boolean {
    if (hasSource(book)) {
        file.outputStream().buffered().use { out ->
            prepareStatement("SELECT part,raw FROM text_sources WHERE book=? ORDER BY part").use { q
                ->
                q.setLong(1, book)
                q.executeQuery().use { r ->
                    var total = 0L
                    var number = 0
                    while (r.next()) {
                        val bytes = r.getBytes(2)
                        total += bytes.size
                        require(
                            r.getInt(1) == number++ &&
                                bytes.size in 1..CHUNK &&
                                total <= MAX_BOOK_BYTES
                        ) {
                            "原始文本记录无效"
                        }
                        out.write(bytes)
                    }
                }
            }
        }
        return true
    }
    file.outputStream().buffered().use { out ->
        prepareStatement("SELECT title,body FROM chapters WHERE book=? ORDER BY num").use { q ->
            q.setLong(1, book)
            q.executeQuery().use { r ->
                var total = 0L
                while (r.next()) {
                    val bytes = (r.getString(1) + "\n" + r.getString(2) + "\n").toByteArray()
                    total += bytes.size
                    require(total <= MAX_BOOK_BYTES) { "当前文字过多，请重新选择原文件" }
                    out.write(bytes)
                }
            }
        }
    }
    return false
}

// Bound the title probe to 500 UTF-16 units and never materialize a whole line or book.
private fun Reader.splitRows(regex: Pattern, emit: (Part) -> Unit) {
    val writer = ChapterWriter(emit = emit)
    var title = ""
    val line = StringBuilder()
    var long = false
    var cr = false
    var first = true
    fun flush() {
        val text = line.toString()
        val trimmed = text.trim()
        if (!long && trimmed.isNotEmpty() && regex.matcher(trimmed).matches()) {
            writer.finish(title)
            title = trimmed.take(validOffset(trimmed, 120))
        } else if (long || trimmed.isNotEmpty()) {
            writer.append(title, if (long) text else trimmed)
            writer.append(title, "\n")
        }
        line.clear()
        long = false
    }
    val buffer = CharArray(8192)
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        for (i in 0 until n) {
            val c = buffer[i]
            if (first) {
                first = false
                if (c == '\uFEFF') continue
            }
            if (c == '\r' || c == '\n') {
                if (!cr || c != '\n') flush()
            } else {
                line.append(c)
                if (line.length > 500) long = true
                if (line.length >= 4096) {
                    writer.append(title, line)
                    line.clear()
                }
            }
            cr = c == '\r'
        }
    }
    flush()
    writer.finish(title)
    require(writer.count > 0) { "未找到可阅读的正文，请调整分章表达式" }
}

private fun bookHash(input: BookInput, preview: JSONArray): String {
    val digest = MessageDigest.getInstance("SHA-256")
    input.forEachPart { part ->
        if (preview.length() < 80)
            preview.put(
                JSONObject()
                    .put("title", part.name)
                    .put("length", part.body.length)
                    .put("sample", part.body.take(validOffset(part.body, 96)))
            )
        for (value in listOf(part.name, part.body)) {
            val bytes = value.toByteArray()
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}

internal fun Connection.refineText(
    params: JSONObject,
    dir: File,
    saveInput: (BookInput, ByteArray?) -> Long,
): JSONObject {
    val book = params.getLong("book")
    val (format, author) =
        prepareStatement(
                "SELECT b.format,d.author FROM books b LEFT JOIN book_details d ON d.book=b.id WHERE b.id=?"
            )
            .use { q ->
                q.setLong(1, book)
                q.executeQuery().use { r ->
                    require(
                        r.next() && (r.getString(1).startsWith("TXT") || r.getString(1) == "粘贴文本")
                    ) {
                        "只支持 TXT 或粘贴导入的书籍"
                    }
                    r.getString(1) to r.getString(2).orEmpty()
                }
            }
    val title = params.getString("title").trim()
    require(
        title.length in 1..160 && '\u0000' !in title && Charsets.UTF_8.newEncoder().canEncode(title)
    ) {
        "请填写有效的新书名"
    }
    val encoding = params.optString("encoding", "自动")
    require(encoding in textEncodings) {
        "不支持的编码"
    }
    val regex = params.optString("pattern").takeIf { it.isNotBlank() }?.let { safeExpression(it) }
    val temp = Files.createTempFile(dir.toPath(), "reflow-", ".txt").toFile()
    try {
        val original = restoreText(book, temp)
        require(original || encoding == "自动") { "原书未保存原始字节，请重新选择 TXT 文件更改编码" }
        val choice =
            when {
                !original || format.contains("粘贴") -> "UTF-8"
                encoding != "自动" -> encoding
                else ->
                    format.substringAfterLast(" · ").takeIf {
                        it in textEncodings
                    } ?: encoding
            }
        val scanned = openText(temp, title, choice, null)
        val charset = Charset.forName(scanned.format.substringAfterLast(" · "))
        var count = 0
        val input =
            scanned.copy(
                author = author,
                format = if (format.contains("粘贴")) "TXT · 粘贴" else scanned.format,
                source = if (original) temp else null,
                forEachPart = { emit ->
                    fun add(part: Part) {
                        count++
                        emit(part)
                    }
                    if (regex == null) scanned.forEachPart(::add)
                    else temp.reader(charset).use { it.splitRows(regex, ::add) }
                },
            )
        val preview = JSONArray()
        val hash = bookHash(input, preview)
        val existing =
            prepareStatement("SELECT id FROM books WHERE fingerprint=?").use { q ->
                q.setString(1, hash)
                q.executeQuery().use { r -> if (r.next()) r.getLong(1) else null }
            }
        val result =
            JSONObject()
                .put("count", count)
                .put("entries", preview)
                .put("original", original)
                .put("format", input.format)
                .put("token", hash)
                .put("existing", existing ?: JSONObject.NULL)
        if (params.optBoolean("save")) {
            require(hash == params.getString("token")) { "预览内容已变化，请重新预览" }
            require(existing == null) { "相同内容已在书架，无需重复另存" }
            result.put("id", saveInput(input, null))
        }
        return result
    } finally {
        Files.deleteIfExists(temp.toPath())
    }
}
