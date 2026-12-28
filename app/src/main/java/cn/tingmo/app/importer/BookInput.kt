package cn.tingmo.app

import java.io.File

data class Part(val name: String, val body: String, val epubType: String = "")

data class Manuscript(
    val title: String,
    val author: String,
    val format: String,
    val parts: List<Part>,
    val art: BookArt? = null,
)

/** Repeatable while the private import file is alive. TXT emits one bounded part at a time. */
internal data class BookInput(
    val title: String,
    val author: String,
    val format: String,
    val art: BookArt? = null,
    val source: File? = null,
    val forEachPart: ((Part) -> Unit) -> Unit,
) {
    fun materialize() = Manuscript(title, author, format, buildList { forEachPart { add(it) } }, art)
}

internal fun Manuscript.asInput() = BookInput(title, author, format, art) { parts.forEach(it) }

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
