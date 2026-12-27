package cn.tingmo.app

import android.app.Application
import android.net.Uri
import java.io.File
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Import the complete local selection in an isolated library, without touching source folders. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FolderCorpusTest {
    @Test
    fun foldersAndAutomaticChapters() {
        val manifest = System.getenv("TINGMO_FOLDER_TSV") ?: System.getenv("TINGMO_SHELF_TSV")
        Assume.assumeTrue(!manifest.isNullOrBlank())
        val rows = File(checkNotNull(manifest)).readLines().filter { it.isNotBlank() }
            .map { it.substringBefore('\t') to File(it.substringAfter('\t')) }
        val expected = linkedMapOf<String, MutableList<Long>>()
        val out = System.getenv("TINGMO_SHELF_PREVIEW")?.let { File(it, "folders.txt") }
        val app = RuntimeEnvironment.getApplication()
        val batch = FolderImport()
        val counts = mutableMapOf<String, Int>()
        val numbered = mutableMapOf<ShelfFolder, MutableList<Pair<Int, Long>>>()
        val failures = mutableListOf<Int>()
        var imported = 0
        out?.writeText("files=${rows.size}\n")
        Library(app).use { db ->
            fun add(file: File, name: String, folder: ShelfFolder, series: String = "-") {
                val manuscript = Importer.fromFile(file, name)
                val id = db.add(manuscript)
                if (series != "-") expected.getOrPut(series) { mutableListOf() }.add(id)
                imported++
                batch.add(folder, name, id)
                val volume = volumeTitle("@ " + name.substringBeforeLast('.'))
                if (volume?.series == "@")
                    numbered.getOrPut(folder) { mutableListOf() }.add(volume.number to id)
                val chapters = db.chapters(id)
                Assert.assertEquals(manuscript.parts.size, chapters.size)
                for (chapter in chapters.filter { it.extraReason.isNotBlank() }) {
                    val reason = chapter.extraReason
                    counts[reason] = (counts[reason] ?: 0) + 1
                    out?.appendText("item=$imported ch=${chapter.no} length=${chapter.chars} $reason ${chapter.title}\n")
                }
                Assert.assertTrue(chapters.automaticScope(true).isNotEmpty())
                Assert.assertEquals(chapters, chapters.automaticScope(false))
            }
            for ((i, row) in rows.withIndex()) {
                val (series, file) = row
                try {
                    if (file.extension.equals("zip", true)) {
                        // Expansion uses a sibling scratch file. Keep it in the test app's cache.
                        val copy = File.createTempFile("corpus-", ".zip", app.cacheDir)
                        try {
                            file.copyTo(copy, overwrite = true)
                            ExtraFormats.expand(copy, file.name, includeParent = true) { part, path ->
                                add(part, path.substringAfterLast('/'),
                                    ShelfFolder.zip(Uri.fromFile(file), file.name, path))
                            }
                        } finally {
                            copy.delete()
                        }
                    } else {
                        val parent = checkNotNull(file.parentFile)
                        add(file, file.name, ShelfFolder(parent.path.digest(), parent.name), series)
                    }
                } catch (e: Exception) {
                    out?.appendText("failed=${i + 1} ${e.javaClass.simpleName}\n")
                    failures += i + 1
                }
            }
            val attached = batch.apply(db)
            Assert.assertEquals(0, batch.apply(db))
            val books = db.books()
            val members = db.allSeries().flatMap { it.books }
            Assert.assertEquals(members.distinct(), members)
            out?.appendText("imported=$imported books=${books.size} chapters=${books.sumOf { it.count }} attached=$attached groups=${db.allSeries().map { it.books.size }} skipped=$counts\n")
            for ((_, group) in numbered) {
                val order = group.sortedBy { it.first }.map { it.second }
                if (group.size < 2 || group.distinctBy { it.first }.size != group.size) continue
                val current = db.seriesFor(order.first())
                Assert.assertEquals(order, current?.books?.filter { it in order })
            }
            for (order in expected.values) {
                Assert.assertEquals(order.distinct(), db.seriesFor(order.first())?.books)
            }
            Assert.assertTrue("Unimported rows: $failures", failures.isEmpty())
        }
    }
}
