package cn.tingmo.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

// Device-local, deliberately excluded from ArchiveRows. Never infer a path from a book title.
internal fun createOriginalTable(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS shelf_original(
        book INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
        uri TEXT NOT NULL,document TEXT NOT NULL,name TEXT NOT NULL,hash TEXT NOT NULL)"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS shelf_document ON shelf_original(document)")
}

internal fun MessageDigest.originalHash() =
    digest().joinToString("") {
        (it.toInt() and 255).toString(16).padStart(2, '0')
    }

internal data class BookOriginal(
    val book: Long,
    val uri: Uri,
    val document: String,
    val name: String,
    val hash: String,
)

internal fun documentKey(uri: Uri): String {
    require(uri.scheme == "content" && !uri.authority.isNullOrBlank())
    return DocumentsContract.buildDocumentUri(uri.authority, DocumentsContract.getDocumentId(uri))
        .toString()
}

internal fun Library.rememberOriginal(
    context: Context,
    book: Long,
    uri: Uri,
    name: String,
    hash: String,
) {
    if (
        name.isBlank() ||
            name.endsWith(".zip", true) ||
            !runCatching { DocumentsContract.isDocumentUri(context, uri) }.getOrDefault(false)
    )
        return
    val key = runCatching { documentKey(uri) }.getOrNull() ?: return
    val original = BookOriginal(book, uri, key, name, hash)
    recordOriginal(original)
    // Do not persist per-file grants under a tree. Folder access is managed separately.
    if (!DocumentsContract.isTreeUri(uri) && originals(setOf(book)).singleOrNull() == original) {
        runCatching { context.contentResolver.takePersistableUriPermission(uri, DOCUMENT_GRANT) }
    }
}

internal fun Library.recordOriginal(o: BookOriginal) {
    // Content deduplication may find the same book in two locations. Do not silently
    // switch the delete target to a different copy on a later scan.
    writableDatabase.execSQL(
        """INSERT OR IGNORE INTO shelf_original(book,uri,document,name,hash)
        VALUES(?,?,?,?,?)""",
        arrayOf<Any>(o.book, o.uri.toString(), o.document, o.name, o.hash),
    )
    writableDatabase.execSQL(
        "UPDATE shelf_original SET uri=?,name=?,hash=? WHERE book=? AND document=?",
        arrayOf<Any>(o.uri.toString(), o.name, o.hash, o.book, o.document),
    )
}

internal fun Library.originals(ids: Set<Long>): List<BookOriginal> {
    if (ids.isEmpty()) return emptyList()
    val condition = if (ids.size == 1) " WHERE book=?" else ""
    return readableDatabase
        .rawQuery(
            "SELECT book,uri,document,name,hash FROM shelf_original$condition ORDER BY name",
            if (ids.size == 1) arrayOf(ids.first().toString()) else null,
        )
        .use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    if (id in ids)
                        add(
                            BookOriginal(
                                id,
                                Uri.parse(c.getString(1)),
                                c.getString(2),
                                c.getString(3),
                                c.getString(4),
                            )
                        )
                }
            }
        }
}

internal fun Library.stillLinked(document: String, exceptBook: Long = -1L) =
    readableDatabase
        .rawQuery(
            "SELECT 1 FROM shelf_original WHERE document=? AND book<>? LIMIT 1",
            arrayOf(document, exceptBook.toString()),
        )
        .use { it.moveToFirst() }

internal fun Context.canRemoveOriginal(o: BookOriginal): Boolean = runCatching {
    val uri = o.uri
    if (o.isSourceDownload) return ownsSourceDownload(o)
    if (
        documentKey(uri) != o.document ||
            !DocumentsContract.isDocumentUri(this, uri) ||
            checkCallingOrSelfUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) !=
                PackageManager.PERMISSION_GRANTED
    )
        return false
    val cols =
        arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS,
        )
    contentResolver.query(uri, cols, null, null, null)?.use {
        it.count == 1 &&
            it.moveToFirst() &&
            it.getString(0) == DocumentsContract.getDocumentId(uri) &&
            it.getString(1) == o.name &&
            it.getString(2) != Document.MIME_TYPE_DIR &&
            it.getInt(3) and Document.FLAG_SUPPORTS_DELETE != 0
    } == true
}
    .getOrDefault(false)

internal fun BookOriginal.matches(input: InputStream, backup: OutputStream? = null): Boolean {
    val hash = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(32768)
    val limit = if (isSourceDownload) Long.MAX_VALUE else 64L * 1024 * 1024
    var bytes = 0L
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        bytes += n
        if (bytes > limit) return false
        backup?.write(buf, 0, n)
        hash.update(buf, 0, n)
    }
    return hash.originalHash() == this.hash
}

private fun Context.deleteOriginal(o: BookOriginal): Boolean {
    if (!canRemoveOriginal(o)) return false
    // A file manager may have replaced the document at this URI since import.
    if (contentResolver.openInputStream(o.uri)?.use { o.matches(it) } != true) return false
    if (o.isSourceDownload) return contentResolver.delete(o.uri, null, null) == 1
    return DocumentsContract.deleteDocument(contentResolver, o.uri)
}

internal data class RemovalResult(val requested: Int, val deleted: Int) {
    val message
        get() =
            when {
                requested == 0 -> "已移出书架，原文件未删除"
                requested == deleted -> "已移出书架，并删除 $deleted 个原文件"
                else -> "已移出书架，" + (requested - deleted) + " 个原文件未删除，请在文件管理中核对"
            }
}

internal fun Library.removeBooks(
    context: Context,
    ids: Set<Long>,
    selected: Set<BookOriginal> = emptySet(),
    delete: (BookOriginal) -> Boolean = context::deleteOriginal,
): RemovalResult {
    val before = originals(ids)
    val requested = selected.filter { it.book in ids }.distinctBy { it.document }
    // No provider deletion on a failed database transaction or a stale confirmation.
    clearShelfBooks(ids, true)
    val deleted = requested.count { o ->
        o in before && !stillLinked(o.document) && runCatching { delete(o) }.getOrDefault(false)
    }
    for (o in before) {
        if (o.isSourceDownload || DocumentsContract.isTreeUri(o.uri) || stillLinked(o.document)) continue
        runCatching {
            context.contentResolver.releasePersistableUriPermission(o.uri, DOCUMENT_GRANT)
        }
    }
    return RemovalResult(requested.size, deleted)
}
