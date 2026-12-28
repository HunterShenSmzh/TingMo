package cn.tingmo.app

import java.io.*
import java.net.URI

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

    internal fun appendChapterParts(name: String, body: String, target: MutableList<Part>) {
        val writer = ChapterWriter(target.size) { target.add(it) }
        writer.append(name, body.trim())
        writer.finish(name)
    }

    fun fromFile(
        file: File,
        name: String,
        encoding: String = "自动",
        custom: Regex? = null,
    ): Manuscript = open(file, name, encoding, custom).materialize()

    internal fun open(
        file: File,
        name: String,
        encoding: String = "自动",
        custom: Regex? = null,
        cancel: () -> Boolean = { false },
    ): BookInput {
        require(file.length() in 1..MAX_BOOK_BYTES) { "请选择 64 MB 以内的非空文件" }
        if (name.substringAfterLast('.').lowercase() in setOf("docx", "zip")) {
            require(file.inputStream().use { it.read() == 80 && it.read() == 75 }) {
                "文件与扩展名不符，请检查是否损坏、加密或需要转换格式"
            }
        }
        ExtraFormats.read(file, name, encoding, custom)?.let {
            return it.asInput()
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
        if (zip) return readEpub(file, title).asInput()
        require(!name.endsWith(".epub", true)) { "无法打开 EPUB，请检查文件是否完整" }
        return openText(file, title, encoding, custom, cancel)
    }

    fun text(
        title: String,
        raw: String,
        format: String = "粘贴文本",
        custom: Regex? = null,
    ): Manuscript {
        require(raw.length <= 12 * MB) { "文本过长，请分卷导入" }
        return textInput(title, format, custom, raw).materialize()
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
