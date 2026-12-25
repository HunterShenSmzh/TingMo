package cn.tingmo.app

import java.io.*
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.Charset

data class Part(val name: String, val body: String)

data class Manuscript(
    val title: String,
    val author: String,
    val format: String,
    val parts: List<Part>,
    val art: BookArt? = null,
)

/**
 * References into the original archive are materialised by Library.add before the temp file is
 * released.
 */
data class BookArt(
    val file: File,
    val cover: String?,
    val chapters: Map<Int, List<ArtMark>>,
    val embedded: Map<String, ByteArray>? = null,
)

data class ArtMark(
    val anchor: Int,
    val width: Int,
    val kind: String,
    val target: String = "",
    val label: String = "",
    val plate: Boolean = false,
)

fun InputStream.readLimited(max: Int): ByteArray =
    ByteArrayOutputStream().use { target ->
        val buf = ByteArray(16384)
        while (true) {
            val n = read(buf)
            if (n < 0) break
            require(target.size() + n <= max) { "文件或响应过大，已停止读取" }
            target.write(buf, 0, n)
        }
        target.toByteArray()
    }

object Importer {
    private const val MB = 1024 * 1024
    private val chapter =
        Regex(
            """^(?:正文\s*)?(?:第\s*[零〇一二三四五六七八九十百千万亿两壹贰叁肆伍陆柒捌玖拾\d０-９廿卅]+\s*[卷章节回部篇集幕话折季]|卷[一二三四五六七八九十\d]+|(?:chapter|part|book)\s+[\divxlc]+|序章|楔子|序言|前言|引子|尾声|后记|终章|番外|大结局).{0,60}$""",
            RegexOption.IGNORE_CASE,
        )
    private val numeric = Regex("""^\d{1,5}(?:[、.．:：]|\s)\s*\D.{0,40}$""")
    private val md = Regex("""^#{1,3}\s+.{1,60}$""")

    internal fun appendChapterParts(name: String, body: String, target: MutableList<Part>) {
        val text = body.trim()
        if (text.isEmpty()) return
        var p = 0
        var count = 0
        while (p < text.length) {
            var end = text.length
            if (end - p > 8500) {
                // A break inside dialogue would make the next part sound like narration.
                val closes = ArrayDeque<Char>()
                val quotes =
                    mapOf('“' to '”', '「' to '」', '『' to '』', '‘' to '’', '"' to '"', '＂' to '＂')
                var boundary = 0
                var fallback = 0
                for (i in p until p + 7000) {
                    val c = text[i]
                    if (closes.lastOrNull() == c) closes.removeLast()
                    else quotes[c]?.let { closes.addLast(it) }
                    if (i < p + 4000) continue
                    if (c in "\n。！？….!?") fallback = i + 1
                    if (closes.isEmpty() && (fallback == i + 1 || c in quotes.values))
                        boundary = i + 1
                }
                end =
                    when {
                        boundary > 0 -> boundary
                        fallback > 0 -> fallback
                        else -> p + 7000
                    }
                if (text[end - 1].isHighSurrogate()) end--
            }
            count++
            val n =
                if (name.isBlank()) "第 ${target.size+1} 节"
                else if (count == 1) name else "$name · $count"
            val section = text.substring(p, end).trim()
            if (section.isNotEmpty()) target += Part(n.take(120), section)
            require(target.size <= 30000) { "章节过多，请拆分成多个文件导入" }
            p = end
        }
    }

    fun fromFile(
        file: File,
        name: String,
        encoding: String = "自动",
        custom: Regex? = null,
    ): Manuscript {
        require(file.length() in 1..64L * MB) { "请选择 64 MB 以内的非空文件" }
        if (name.substringAfterLast('.').lowercase() in setOf("docx", "zip")) {
            require(file.inputStream().use { it.read() == 80 && it.read() == 75 }) {
                "文件与扩展名不符，请检查是否损坏、加密或需要转换格式"
            }
        }
        ExtraFormats.read(file, name, encoding, custom)?.let {
            return it
        }
        val title = name.substringBeforeLast('.').trim().ifEmpty { "无题" }
        require(
            name.substringAfterLast('.', "").lowercase() !in
                setOf("rar", "doc", "pdf", "7z", "cbz", "odt")
        ) {
            "暂不支持此格式，请转换为 TXT、DOCX 或 EPUB"
        }
        val zip =
            file.inputStream().use {
                it.read() == 80 && it.read() == 75 && it.read() == 3 && it.read() == 4
            }
        if (zip) return readEpub(file, title)
        require(!name.endsWith(".epub", true)) { "无法打开 EPUB，请检查文件是否完整" }
        require(file.length() <= 12L * MB) { "TXT 大于 12 MB，请分卷导入" }
        val bytes = file.readBytes()
        fun bom(vararg marks: Int) =
            marks.indices.all { bytes.size > it && bytes[it].toInt() and 255 == marks[it] }
        val charset =
            when {
                encoding != "自动" -> Charset.forName(encoding)
                bom(255, 254) -> Charsets.UTF_16LE
                bom(254, 255) -> Charsets.UTF_16BE
                bom(239, 187, 191) -> Charsets.UTF_8
                else -> {
                    val decoder = Charsets.UTF_8.newDecoder()
                    val buffer = java.nio.CharBuffer.allocate(8192)
                    val input = ByteBuffer.wrap(bytes)
                    var status = decoder.decode(input, buffer, true)
                    while (status.isOverflow) {
                        buffer.clear()
                        status = decoder.decode(input, buffer, true)
                    }
                    if (status.isError) Charset.forName("GB18030") else Charsets.UTF_8
                }
            }
        val decoded = String(bytes, charset).removePrefix("\uFEFF")
        require('\u0000' !in decoded && decoded.count { it == '\uFFFD' } <= decoded.length / 1000) {
            "无法识别文本，请指定编码或选择 TXT、EPUB 文件"
        }
        return text(title, decoded, "TXT · ${charset.name()}", custom)
    }

    fun text(
        title: String,
        raw: String,
        format: String = "粘贴文本",
        custom: Regex? = null,
    ): Manuscript {
        require(raw.length <= 12 * MB) { "文本过长，请分卷导入" }
        val parts = mutableListOf<Part>()
        val found =
            if (custom != null) custom to 0
            else
                listOf(chapter, md, numeric)
                    .map { rule ->
                        var offset = 0
                        var last = -1000
                        var hits = 0
                        raw.lineSequence().forEach { line ->
                            if (
                                line.length <= 100 &&
                                    offset - last >= 450 &&
                                    rule.matches(line.trim())
                            ) {
                                hits++
                                last = offset
                            }
                            offset += line.length + 1
                        }
                        rule to hits
                    }
                    .maxBy { it.second }
        val rule = found.first
        var name = ""
        val body = StringBuilder()
        for (line in raw.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val heading =
                if (custom != null) t.length <= 500 && custom.matches(t)
                else
                    t.length <= 100 &&
                        (rule.matches(t) && (rule != numeric || found.second >= 2) ||
                            chapter.matches(t))
            if (heading) {
                appendChapterParts(name.ifBlank { "前言" }, body.toString().ifBlank { name }, parts)
                name = t.trimStart('#', ' ')
                body.setLength(0)
            } else {
                if (body.isNotEmpty()) body.append('\n')
                body.append(t)
            }
        }
        appendChapterParts(name, body.toString().ifBlank { name }, parts)
        require(parts.isNotEmpty()) { "没有找到正文" }
        return Manuscript(title.trim().take(160).ifBlank { "未命名" }, "", format, parts)
    }
}

internal fun httpLink(text: String): Boolean {
    if (text.length !in 8..2048 || text.any { it.isISOControl() || it == '\\' }) return false
    val uri =
        try {
            URI(text)
        } catch (_: Exception) {
            return false
        }
    return uri.scheme?.lowercase() in setOf("http", "https") &&
        !uri.host.isNullOrBlank() &&
        uri.userInfo == null
}
