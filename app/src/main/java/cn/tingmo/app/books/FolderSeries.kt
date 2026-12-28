package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.database.sqlite.transaction
import java.text.Normalizer

/** Use the provider's directory identity, even when two unrelated folders have the same name. */
internal data class ShelfFolder(val key: String, val title: String) {
    companion object {
        fun document(uri: Uri, id: String, name: String) =
            ShelfFolder("saf\n${uri.authority}\n$id".digest(), name)

        // Android's external-storage provider uses explicit volume-relative paths. Other
        // providers may supply opaque IDs. Do not guess their hierarchy from URI segments.
        fun selected(uri: Uri): ShelfFolder? {
            if (uri.authority != "com.android.externalstorage.documents") return null
            val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
            val parent = id.substringBeforeLast('/', "")
            val name = parent.substringAfterLast('/').substringAfterLast(':')
            return if (name.isBlank()) null else document(uri, parent, name)
        }

        fun zip(uri: Uri, archive: String, path: String): ShelfFolder {
            val parent = path.substringBeforeLast('/', "")
            val name = parent.substringAfterLast('/').ifBlank { archive.substringBeforeLast('.') }
            val source = runCatching { DocumentsContract.getDocumentId(uri) }.getOrDefault(uri.toString())
            return ShelfFolder("zip\n${uri.authority}\n$source\n$parent".digest(), name)
        }
    }
}

internal data class FolderVolume(val book: Long, val file: String)

internal class FolderImport {
    private val volumes = linkedMapOf<ShelfFolder, MutableList<FolderVolume>>()

    fun add(folder: ShelfFolder?, file: String, book: Long) {
        if (folder == null || folder.title.isBlank()) return
        volumes.getOrPut(folder) { mutableListOf() }.add(FolderVolume(book, file))
    }

    fun apply(db: Library): Int {
        if (volumes.isEmpty()) return 0
        // Books with the same content in several source directories have no unique owner.
        val copies = volumes.values.flatMap { group -> group.map { it.book }.distinct() }
            .groupingBy { it }.eachCount()
        val index = db.books().associateBy { it.id }
        var added = 0
        for ((folder, files) in volumes) {
            val candidates = mutableMapOf<Long, VolumeTitle>()
            val numeric = mutableSetOf<Long>()
            for ((id, file) in files) {
                val book = index[id] ?: continue
                if (copies[id] != 1) continue
                val stem = file.substringBeforeLast('.').trim()
                folderVolume(stem, book.name)?.let { candidates[id] = it }
                if (Normalizer.normalize(stem, Normalizer.Form.NFKC).all(Char::isDigit)) numeric += id
            }
            val labels = candidates.values.map { it.series }.filter { it.isNotBlank() }
            val common = labels.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            val coherent = common != null && labels.all { relatedTitles(it, common) }
            val numbers = candidates.filterValues { volume ->
                volume.series.isBlank() || coherent && (labels.size >= 2 ||
                    relatedTitles(volume.series, folder.title.seriesKey()))
            }.mapValues { it.value.number }
            // An unrelated title ending in e.g. "Vol. 1" must not remove 01 from a
            // 00, 01, 02 sequence. Two numeric files with the same number remain ambiguous.
            val byNumber = numbers.entries.groupBy { it.value }.toSortedMap()
            val numbered = byNumber.mapValues { (_, entries) ->
                entries.singleOrNull { it.key in numeric }?.key
            }
            val unambiguous = byNumber.mapNotNull { (number, entries) ->
                entries.singleOrNull()?.key ?: numbered[number]?.takeIf {
                    numbered[number - 1] != null || numbered[number + 1] != null
                }
            }
            if (unambiguous.isNotEmpty()) added += db.joinFolder(folder, unambiguous)
        }
        // The nested saveSeries notification may have been observed before the outer commit.
        if (added > 0) db.changed()
        return added
    }
}

private fun String.seriesKey() = lowercase().filter(Char::isLetterOrDigit)

private fun relatedTitles(a: String, b: String): Boolean =
    a == b || minOf(a.length, b.length) >= 3 &&
        (a.endsWith(b) || b.endsWith(a) || a.commonSuffixWith(b).length >= 9)

private val brackets = Regex("""[\[\]【】]""")

private fun folderVolume(stem: String, title: String): VolumeTitle? {
    val name = Normalizer.normalize(stem, Normalizer.Form.NFKC).trim()
    // Reuse the same Chinese and Arabic volume grammar as automatic title suggestions.
    val simple = volumeTitle("@ $name")
    if (simple?.series == "@") return simple.copy(series = "")
    val explicit = volumeTitle(title.trim()) ?: volumeTitle(name.replace(brackets, " ").trim())
        ?: return null
    val prefix = explicit.series.seriesKey()
    if (prefix.isBlank()) return null
    return explicit.copy(series = prefix)
}

internal fun SQLiteDatabase.rememberDetached(books: Collection<Long>) {
    for (book in books)
        execSQL("INSERT OR IGNORE INTO shelf_detached(book) VALUES(?)", arrayOf<Any>(book))
}

private fun Library.joinFolder(folder: ShelfFolder, sorted: List<Long>): Int =
    writableDatabase.transaction {
        val existing = allSeries()
        val byBook = existing.flatMap { s -> s.books.map { it to s } }.toMap()
        val manuallyRemoved = rawQuery("SELECT book FROM shelf_detached", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getLong(0)) }
        }
        val fresh = sorted.filter { it !in byBook && it !in manuallyRemoved }
        if (fresh.isEmpty()) return@transaction 0
        val title = folder.title.trim().take(80)
        val bound = rawQuery("SELECT sid FROM shelf_folders WHERE folder=?", arrayOf(folder.key))
            .use { if (it.moveToFirst()) it.getLong(0) else null }
        // After restore, re-associate using actual shared members, never the display name alone.
        val matched = sorted.mapNotNull { byBook[it] }
        val current = existing.find { it.id == bound } ?: matched.distinctBy { it.id }
            .singleOrNull()?.takeIf { it.title.equals(title, true) ||
                matched.size >= 2 && matched.size == it.books.size }
        if (current == null && fresh.size < 2) return@transaction 0
        val unique = generateSequence(1) { it + 1 }.map {
            if (it == 1) title else title.take(80 - " ($it)".length) + " ($it)"
        }.first { candidate -> existing.none { it.title == candidate } }
        val previous = current?.books.orEmpty()
        val order = if (previous == sorted.filter { it in previous }) {
            sorted.filter { it in previous || it in fresh }
        } else previous + fresh
        val sid = saveSeries(Series(current?.id ?: 0L, current?.title ?: unique, order))
        execSQL("INSERT OR REPLACE INTO shelf_folders(folder,sid) VALUES(?,?)", arrayOf<Any>(folder.key, sid))
        fresh.size
    }
