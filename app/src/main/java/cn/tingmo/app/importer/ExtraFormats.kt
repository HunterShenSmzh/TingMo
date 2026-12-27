package cn.tingmo.app

import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal const val EXTRA_MB = 1024 * 1024

/**
 * ZIP entry paths are labels only. A fresh private temporary file lives through each import
 * callback.
 */
internal object ExtraFormats {
    val extensions = setOf("mobi", "azw3", "umd", "fb2", "html", "htm", "xhtml", "docx", "zip")
    private val books = extensions - "zip" + setOf("txt", "epub")

    private fun String.ext() = substringAfterLast('.', "").lowercase()

    private fun contents(zip: ZipFile): List<ZipEntry> {
        require(zip.size() <= 20000) { "压缩包条目过多" }
        if (zip.getEntry("META-INF/container.xml") != null) return emptyList()
        val found = mutableListOf<ZipEntry>()
        val names = mutableSetOf<String>()
        var size = 0L
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val e = entries.nextElement()
            if (e.isDirectory || e.name.ext() !in books) continue
            val path = e.name.replace('\\', '/')
            val parts = path.split('/')
            require(
                path.length <= 1024 &&
                    !path.startsWith('/') &&
                    ':' !in path &&
                    parts.none { it == ".." || it == "." || it.isBlank() } &&
                    path.none { it.isISOControl() }
            ) {
                "压缩包包含不安全的文件名"
            }
            if (parts.any { it.startsWith('.') || it == "__MACOSX" }) continue
            require(names.add(path)) { "压缩包包含重复路径" }
            require(found.size < 100) { "一次最多导入 100 本书" }
            require(
                e.size in 1L..64L * EXTRA_MB &&
                    e.compressedSize > 0 &&
                    e.size <= maxOf(EXTRA_MB.toLong(), e.compressedSize * 300)
            ) {
                "压缩包内文件大小或压缩比异常"
            }
            size += e.size
            require(size <= 96L * EXTRA_MB) { "压缩包内书籍展开后超过 96 MB" }
            found += e
        }
        require(found.isNotEmpty()) { "压缩包中没有支持的书籍，暂不展开嵌套压缩包" }
        return found
    }

    private fun open(file: File): ZipFile {
        require(file.length() in 1L..64L * EXTRA_MB) { "请选择 64 MB 以内的 ZIP" }
        return try {
            ZipFile(file)
        } catch (_: java.util.zip.ZipException) {
            try {
                ZipFile(file, charset("GB18030"))
            } catch (_: Exception) {
                error("无法读取 ZIP，请检查文件是否完整且未加密")
            }
        }
    }

    fun entries(file: File, name: String): List<String> {
        if (name.ext() != "zip") return emptyList()
        return open(file).use { zip -> contents(zip).map { it.name } }
    }

    fun expand(
        file: File,
        name: String,
        selected: Set<Int>? = null,
        cancel: () -> Boolean = { false },
        fail: ((String, Exception) -> Unit)? = null,
        includeParent: Boolean = false,
        consume: (File, String) -> Unit,
    ): Boolean {
        if (name.ext() != "zip") return false
        open(file).use { zip ->
            val list = contents(zip)
            if (list.isEmpty()) return false
            val buffer = ByteArray(65536)
            for ((index, entry) in list.withIndex()) {
                if (cancel()) break
                if (selected != null && index !in selected) continue
                val temp = File.createTempFile("book-", ".tmp", file.parentFile)
                try {
                    val crc = CRC32()
                    var bytes = 0L
                    zip.getInputStream(entry).use { input ->
                        temp.outputStream().use { output ->
                            while (true) {
                                if (cancel()) return true
                                val n = input.read(buffer)
                                if (n < 0) break
                                bytes += n
                                require(bytes <= entry.size) { "压缩包文件长度异常" }
                                crc.update(buffer, 0, n)
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                    require(bytes == entry.size && entry.crc == crc.value) { "压缩包内文件校验失败" }
                    val path = entry.name.replace('\\', '/')
                    consume(temp, if (includeParent) path else path.substringAfterLast('/'))
                } catch (e: java.util.concurrent.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (fail != null) fail(entry.name, e) else throw e
                } finally {
                    temp.delete()
                }
            }
        }
        return true
    }

    fun read(
        file: File,
        name: String,
        encoding: String = "自动",
        custom: Regex? = null,
    ): Manuscript? {
        val ext = name.ext()
        if (ext !in extensions) return null
        require(file.length() in 1L..64L * EXTRA_MB) { "请选择 64 MB 以内的非空文件" }
        val title = name.substringBeforeLast('.').trim().take(160).ifBlank { "无题" }
        val book = ExtraBook(file, title, ext.uppercase(), custom)
        when (ext) {
            "zip" -> {
                require(entries(file, name).isEmpty()) { "请通过批量导入展开 ZIP 内书籍" }
                return null // A renamed EPUB, still parsed by the ordinary EPUB reader.
            }
            "docx" -> ExtraDocuments.docx(file, book)
            "fb2" -> ExtraDocuments.fb2(file, book, encoding)
            "mobi",
            "azw3" -> ExtraPalm.read(file, book, encoding)
            "umd" -> ExtraUmd.read(file, book)
            else -> {
                book.format = "HTML"
                ExtraDocuments.html(file, book, encoding)
            }
        }
        return book.finish()
    }
}

/** Shared by local document parsers. Maintain UTF-16 offsets when a source chapter is split. */
internal class ExtraBook(
    private val file: File,
    var name: String,
    var format: String,
    private val custom: Regex?,
) {
    var author = ""
    var cover: String? = null
    private val images = linkedMapOf<String, ByteArray>()
    private var remaining = 10 * EXTRA_MB
    private val parts = mutableListOf<Part>()
    private val chapterMarks = mutableMapOf<Int, MutableList<ArtMark>>()
    private val anchors = mutableMapOf<String, String>()
    private val pending = mutableListOf<ArtMark>()
    private var label = ""
    private val body = StringBuilder()
    private var size = 0
    private var marks = 0
    val offset
        get() = body.length

    fun embed(key: String, data: ByteArray): String? {
        if (key in images) return key
        if (data.size !in 1..minOf(4 * EXTRA_MB, remaining) || images.size >= 1024) return null
        remaining -= data.size
        images[key] = data
        return key
    }

    fun mark(m: ArtMark) {
        require(++marks <= 60000) { "文件中的链接或图像过多" }
        pending += m
    }

    fun heading(text: String) {
        val next = text.trim().take(120)
        if (next.isEmpty()) return
        flush()
        label = next
    }

    fun text(s: String) {
        size += s.length
        require(size <= 12 * EXTRA_MB) { "正文过长，请分卷导入" }
        for (ch in s) {
            if (ch.isWhitespace() || ch == '\u00a0') {
                if (body.isNotEmpty() && body.last() != ' ' && body.last() != '\n') body.append(' ')
            } else if (!ch.isISOControl()) body.append(ch)
        }
    }

    fun end() {
        if (body.lastOrNull() == ' ') body.setLength(body.length - 1)
        if (body.isNotEmpty() && body.last() != '\n') body.append('\n')
    }

    fun newLine(line: String) {
        end()
        text(line)
        end()
    }

    fun link(at: Int, target: String, kind: String = "web") {
        if (at in 0 until offset && target.length <= 3000 && (kind != "web" || httpLink(target)))
            mark(ArtMark(at, offset - at, kind, target))
    }

    private fun flush() {
        val value = body.toString().trimEnd()
        body.setLength(0)
        if (value.isEmpty()) return
        val auto = label.isEmpty() || custom != null
        val split = Importer.text(name, value, format, if (auto) custom else Regex("(?!)")).parts
        var offset = 0
        val spans = pending.sortedBy { it.anchor }
        var cursor = 0
        for ((i, part) in split.withIndex()) {
            val from = value.indexOf(part.body, offset).let { if (it < 0) offset else it }
            val until = from + part.body.length
            offset = until
            val title =
                when {
                    auto && (label.isEmpty() || split.size > 1) -> part.name
                    i == 0 -> label
                    else -> "$label · ${i+1}"
                }
            parts += Part(title.take(120), part.body)
            require(parts.size <= 30000) { "章节过多" }
            while (cursor < spans.size && (spans[cursor].anchor < until || i == split.lastIndex)) {
                val m = spans[cursor++]
                val start = (m.anchor - from).coerceIn(0, part.body.length)
                val length = (m.anchor + m.width - from).coerceIn(start, part.body.length) - start
                if (m.kind == "anchor") anchors.putIfAbsent(m.target, "${parts.size}:$start")
                else if (m.kind == "image" || length > 0)
                    chapterMarks
                        .getOrPut(parts.size) { mutableListOf() }
                        .add(m.copy(anchor = start, width = length))
            }
        }
        pending.clear()
    }

    fun finish(): Manuscript {
        flush()
        require(parts.isNotEmpty()) { "文件内没有可阅读的文字" }
        val final = chapterMarks.mapValues { (_, list) ->
            list.mapNotNull { m ->
                if (m.kind == "ref") anchors[m.target]?.let { m.copy(kind = "jump", target = it) }
                else m
            }
        }
        val art =
            if (final.isEmpty() && cover == null) null else BookArt(file, cover, final, images)
        return Manuscript(name.trim().take(160), author.trim().take(160), format, parts, art)
    }
}
