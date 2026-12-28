package cn.tingmo.app

import java.io.InputStream

// EpubReader uses these three entry points from Android's multi-format dispatcher.
// Keep its read budget, and delegate all chapter boundaries to the shared writer.
internal fun InputStream.readLimited(max: Int): ByteArray =
    readNBytes(max + 1).also { require(it.size <= max) { "EPUB 内部文件过大" } }

internal object Importer {
    fun appendChapterParts(name: String, body: String, target: MutableList<Part>) {
        val writer = ChapterWriter(target.size) { target.add(it) }
        writer.append(name, body.trim())
        writer.finish(name)
    }
}

// The text-only studio deliberately discards external link targets.
@Suppress("UNUSED_PARAMETER") internal fun httpLink(text: String): Boolean = false
