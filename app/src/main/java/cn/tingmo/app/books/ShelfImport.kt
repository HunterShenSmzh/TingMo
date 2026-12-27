package cn.tingmo.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.core.content.edit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*

internal val shelfExtensions = setOf("epub", "txt") + ExtraFormats.extensions

internal data class ShelfSource(
    val uri: Uri,
    val name: String,
    val modified: Long = 0,
    val bytes: Long = 0,
    val folder: ShelfFolder? = null,
) {
    val key: String
        get() = uri.toString().digest()
}

internal fun Library.scanMatch(source: ShelfSource, encoding: String): Long? {
    if (source.modified <= 0L || source.bytes <= 0L) return null
    return readableDatabase
        .rawQuery(
            "SELECT book FROM shelf_scan WHERE uri=? AND modified=? AND bytes=? AND encoding=?",
            arrayOf(source.key, source.modified.toString(), source.bytes.toString(), encoding),
        )
        .use { c ->
            if (c.moveToFirst()) c.getLong(0) else null
        }
}

internal fun Library.markScanned(source: ShelfSource, encoding: String, book: Long) {
    if (source.modified <= 0L || source.bytes <= 0L) return
    writableDatabase.execSQL(
        "INSERT OR REPLACE INTO shelf_scan(uri,modified,bytes,encoding,book) VALUES(?,?,?,?,?)",
        arrayOf<Any>(source.key, source.modified, source.bytes, encoding, book),
    )
}

internal fun Context.shelfPrefs() = getSharedPreferences("shelf-ui", Context.MODE_PRIVATE)

private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
internal const val DOCUMENT_GRANT = READ or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

internal fun Context.saveTree(uri: Uri?) {
    val p = shelfPrefs()
    val old = p.getString("tree", null)
    if (uri != null) {
        try {
            contentResolver.takePersistableUriPermission(uri, DOCUMENT_GRANT)
        } catch (_: SecurityException) {
            contentResolver.takePersistableUriPermission(uri, READ)
        }
        p.edit { putString("tree", uri.toString()) }
    } else p.edit { remove("tree") }
    if (old != null && old != uri?.toString()) {
        runCatching {
            contentResolver.releasePersistableUriPermission(Uri.parse(old), DOCUMENT_GRANT)
        }
    }
}

internal data class ShelfScanState(
    val running: Boolean = true,
    val finding: Boolean = true,
    val name: String = "",
    val found: Int = 0,
    val done: Int = 0,
    val added: Int = 0,
    val duplicate: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val errors: List<String> = emptyList(),
    val stopped: Boolean = false,
    val note: String = "",
)

private fun Context.childrenOf(
    tree: Uri,
    parent: String,
    visit: (String, String, Boolean, Long, Long) -> Boolean,
) {
    val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
    val fields =
        arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_SIZE,
        )
    val c = contentResolver.query(uri, fields, null, null, null) ?: error("目录不可用")
    c.use {
        while (it.moveToNext()) {
            val id = it.getString(0) ?: continue
            val name = it.getString(1) ?: continue
            if (
                !visit(
                    id,
                    name,
                    it.getString(2) == Document.MIME_TYPE_DIR,
                    it.getLong(3),
                    it.getLong(4),
                )
            )
                break
        }
    }
}

private suspend fun walkTree(
    context: Context,
    tree: Uri,
    files: MutableList<ShelfSource>,
    cancel: AtomicBoolean,
    onDir: (String) -> Unit,
    onError: (String, Exception) -> Unit,
) {
    val queue = ArrayDeque<Pair<String, String>>()
    val seen = mutableSetOf<String>()
    val root = DocumentsContract.getTreeDocumentId(tree)
    val rootUri = DocumentsContract.buildDocumentUriUsingTree(tree, root)
    val rootName = runCatching {
        context.contentResolver.query(rootUri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: if (tree.authority == "com.android.externalstorage.documents")
        root.substringAfterLast('/').substringAfterLast(':') else ""
    queue.add(root to rootName)
    seen += root
    while (queue.isNotEmpty() && !cancel.get()) {
        currentCoroutineContext().ensureActive()
        val (parent, folder) = queue.removeFirst()
        val source = ShelfFolder.document(tree, parent, folder)
        onDir(folder)
        try {
            context.childrenOf(tree, parent) { id, name, isDir, modified, bytes ->
                if (cancel.get()) return@childrenOf false
                if (!seen.add(id)) return@childrenOf true
                if (isDir) queue.add(id to name)
                else if (name.substringAfterLast('.', "").lowercase() in shelfExtensions) {
                    files +=
                        ShelfSource(
                            DocumentsContract.buildDocumentUriUsingTree(tree, id),
                            name,
                            modified,
                            bytes,
                            source,
                        )
                    if (files.size % 100 == 0) onDir(folder)
                }
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(folder, e)
        }
    }
}

/** Owned by Reader. Only one batch may run, including across configuration changes. */
class ShelfImport {
    internal var state by mutableStateOf<ShelfScanState?>(null)
        private set

    private val stop = AtomicBoolean()

    internal fun cancel() {
        stop.set(true)
    }

    internal fun dismiss() {
        if (state?.running != true) state = null
    }

    internal fun start(
        vm: Reader,
        encoding: String,
        uris: List<Uri> = emptyList(),
        tree: Uri? = null,
        force: Boolean = false,
        group: Long = 0,
        rememberTree: Boolean = false,
        selection: ZipChoice? = null,
    ) {
        if (vm.working || state?.running == true) {
            vm.say("请先等待当前任务结束")
            return
        }
        if (uris.isEmpty() && tree == null) return
        stop.set(false)
        state = ShelfScanState()
        vm.run("批量导入") {
            try {
                vm.io {
                    var result = ShelfScanState()
                    val files = mutableListOf<ShelfSource>()
                    fun fail(name: String, e: Exception) {
                        val hint =
                            if (e is SecurityException) "无读取权限，请重新选择目录或文件" else e.userMessage()
                        val errors =
                            if (result.errors.size < 30) result.errors + "${name.take(90)} · $hint"
                            else result.errors
                        result = result.copy(failed = result.failed + 1, errors = errors)
                    }
                    if (tree != null) {
                        if (rememberTree)
                            try {
                                vm.app.saveTree(tree)
                            } catch (_: SecurityException) {
                                result = result.copy(note = "系统未授予长期读取权限，下次请再选择目录。")
                            }
                        walkTree(
                            vm.app,
                            tree,
                            files,
                            stop,
                            { folder ->
                                result = result.copy(name = folder, found = files.size)
                                state = result
                            },
                            ::fail,
                        )
                        files.sortBy { it.name }
                    } else
                        for (uri in uris.distinct()) {
                            if (stop.get()) break
                            val name =
                                runCatching {
                                    vm.app.contentResolver
                                        .query(
                                            uri,
                                            arrayOf(OpenableColumns.DISPLAY_NAME),
                                            null,
                                            null,
                                            null,
                                        )
                                        ?.use {
                                            if (it.moveToFirst()) it.getString(0) else null
                                        }
                                }
                                    .getOrNull() ?: uri.lastPathSegment.orEmpty()
                            files += ShelfSource(uri, name, folder = ShelfFolder.selected(uri))
                        }
                    val existing = vm.db.books().mapTo(mutableSetOf()) { it.id }
                    val folders = FolderImport()
                    result = result.copy(finding = false, found = files.size)
                    for (file in files) {
                        if (stop.get()) break
                        currentCoroutineContext().ensureActive()
                        state = result.copy(name = file.name)
                        try {
                            val previous = if (force) null else vm.db.scanMatch(file, encoding)
                            if (previous != null) {
                                folders.add(file.folder, file.name, previous)
                                if (group > 0) vm.db.assignGroup(setOf(previous), group, true)
                                result = result.copy(skipped = result.skipped + 1)
                            } else {
                                val books =
                                    vm.importBooks(file.uri, encoding, stop::get, ::fail, selection,
                                        folders = folders, folder = file.folder)
                                if (group > 0 && books.isNotEmpty())
                                    vm.db.assignGroup(books.toSet(), group, true)
                                if (books.size == 1 && !file.name.endsWith(".zip", true))
                                    vm.db.markScanned(file, encoding, books.first())
                                for (book in books) {
                                    result =
                                        if (existing.add(book))
                                            result.copy(added = result.added + 1)
                                        else result.copy(duplicate = result.duplicate + 1)
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            fail(file.name, e)
                        }
                        result = result.copy(done = result.done + 1)
                    }
                    if (!stop.get()) {
                        val count = folders.apply(vm.db)
                        if (count > 0) result = result.copy(
                            note = listOf(result.note, "已将 $count 本书归入系列。")
                                .filter { it.isNotBlank() }.joinToString(" ")
                        )
                    }
                    state = result.copy(running = false, stopped = stop.get())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state =
                    ShelfScanState(running = false, failed = 1, errors = listOf(e.userMessage()))
            }
        }
    }
}
