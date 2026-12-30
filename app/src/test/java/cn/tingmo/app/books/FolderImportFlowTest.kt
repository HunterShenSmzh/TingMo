package cn.tingmo.app

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.lifecycle.ViewModelProvider
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FolderImportFlowTest {
    /** The document IDs deliberately contain neither the displayed folder nor a usable path. */
    class Tree : ContentProvider() {
        var opened = 0
        private val names = mapOf("r" to "书库", "a" to "云端", "b" to "海岸",
            "1" to "第二卷.txt", "2" to "第一卷.txt", "3" to "第一卷.txt", "4" to "第二卷.txt")
        private val children = mapOf("r" to listOf("a", "b"), "a" to listOf("1", "2"), "b" to listOf("3", "4"))

        override fun onCreate() = true

        override fun query(
            uri: Uri, projection: Array<out String>?, where: String?, args: Array<out String>?, order: String?
        ): MatrixCursor {
            val id = DocumentsContract.getDocumentId(uri)
            val ids = if (uri.lastPathSegment == "children") children.getValue(id) else listOf(id)
            val fields = checkNotNull(projection)
            return MatrixCursor(fields).apply {
                for (item in ids) {
                    val row = newRow()
                    for (column in fields) row.add(when (column) {
                        Document.COLUMN_DOCUMENT_ID -> item
                        Document.COLUMN_DISPLAY_NAME -> names.getValue(item)
                        Document.COLUMN_MIME_TYPE -> if (item in children) Document.MIME_TYPE_DIR else "text/plain"
                        Document.COLUMN_LAST_MODIFIED -> 123L
                        Document.COLUMN_SIZE -> 80L
                        else -> null
                    })
                }
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            opened++
            val id = DocumentsContract.getDocumentId(uri)
            val file = File(checkNotNull(context).cacheDir, "local-$id.txt")
            file.writeText("这本书的独立正文为编号 $id。")
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun getType(uri: Uri) = "text/plain"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("只读")
        override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?): Int = error("只读")
        override fun delete(uri: Uri, where: String?, args: Array<out String>?): Int = error("只读")
    }

    @Test
    fun treeScanNamesTheSeriesAndRecoversUnchangedBooksFromPreviousScan() {
        val authority = "cn.tingmo.test.tree"
        val provider = Robolectric.buildContentProvider(Tree::class.java).create(authority).get()
        UserAgreement.accept(org.robolectric.RuntimeEnvironment.getApplication())
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val vm = ViewModelProvider(activity.get())[Reader::class.java]
            val db = vm.db
            val tree = DocumentsContract.buildTreeDocumentUri(authority, "r")
            val existing = db.add(Importer.text("第一卷", "这本书的独立正文为编号 2。"))
            db.markScanned(ShelfSource(DocumentsContract.buildDocumentUriUsingTree(tree, "2"),
                "第一卷.txt", 123L, 80L), "自动", existing)
            fun scan(root: Uri) {
                vm.shelfImport.start(vm, "自动", tree = root)
                val until = System.nanoTime() + 12_000_000_000L
                while (vm.busy.isNotEmpty() && System.nanoTime() < until) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(10)
                }
                val result = checkNotNull(vm.shelfImport.state)
                assertFalse(result.running)
                assertEquals(result.errors.toString(), 0, result.failed)
            }
            scan(tree)
            assertEquals(3, provider.opened)
            assertEquals("云端", db.seriesFor(existing)?.title)
            assertEquals(existing, db.seriesFor(existing)?.books?.first())
            assertEquals(setOf("云端", "海岸"), db.allSeries().map { it.title }.toSet())
            scan(tree)
            assertEquals(4, vm.shelfImport.state?.skipped)
            assertEquals(3, provider.opened)
            assertEquals(4, db.books().size)
            assertEquals(2, db.allSeries().size)
        } finally {
            activity.pause().stop().destroy()
        }
    }
}
