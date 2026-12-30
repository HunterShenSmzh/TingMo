package cn.tingmo.desktop

import cn.tingmo.app.BookInput
import cn.tingmo.app.ExtraFormats
import cn.tingmo.app.Importer
import java.io.File

internal data class ImportBatch(val entries: List<ImportEntry>, val failures: List<ImportFailure>)

internal data class ImportEntry(val id: Long, val name: String)

internal data class ImportFailure(val name: String, val error: String)

internal fun parseBook(file: File, name: String, encoding: String): BookInput {
    try {
        return Importer.open(file, name, encoding)
    } catch (e: Exception) {
        throw IllegalArgumentException(importError(e))
    }
}

internal fun archiveEntries(file: File, name: String = file.name): List<String> {
    require(file.isFile && name.endsWith(".zip", true)) { "请选择 ZIP 文件" }
    try {
        return ExtraFormats.entries(file, name)
    } catch (e: Exception) {
        throw IllegalArgumentException(importError(e))
    }
}

internal fun importError(error: Exception): String {
    // The parsers expose short Chinese validation errors. Do not leak paths from OS/JDBC errors.
    if (error is IllegalArgumentException || error is IllegalStateException) {
        error.message
            ?.takeIf { text ->
                text.length <= 160 &&
                    text.any { it in '\u4e00'..'\u9fff' } &&
                    '\\' !in text &&
                    '/' !in text
            }
            ?.let {
                return it
            }
    }
    return "无法读取书籍，请检查文件格式、编码和完整性"
}
