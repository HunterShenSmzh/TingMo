package cn.tingmo.app

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.provider.OpenableColumns
import androidx.core.content.contentValuesOf
import androidx.core.database.sqlite.transaction
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

internal const val SOURCE_TREE = "sourceDownloadTree"
internal const val SOURCE_LOCATION = "下载/听墨"
private val relativeFolder = Environment.DIRECTORY_DOWNLOADS + "/听墨/"
private val sourceFileLock = Any()

internal fun sourceFileName(title: String): String {
    val clean =
        title
            .replace(Regex("""[\p{Cc}/\\:*?"<>|]"""), "_")
            .trim { it.isWhitespace() || it == '.' }
            .ifEmpty { "听墨书籍" }
    // Leave room for a numeric suffix even on filesystems with a 255-byte name limit.
    return clean.take(
        clean.offsetByCodePoints(0, minOf(60, clean.codePointCount(0, clean.length)))
    ) + ".txt"
}

internal fun Context.sourceTree(): Uri? =
    shelfPrefs().getString(SOURCE_TREE, null)?.let(Uri::parse)?.takeIf { tree ->
        contentResolver.persistedUriPermissions.any {
            it.uri == tree && it.isReadPermission && it.isWritePermission
        }
    }

private fun treeFolder(tree: Uri) =
    DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

private fun publicDocument(name: String) =
    DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents",
        "primary:$relativeFolder$name".trimEnd('/'),
    )

internal fun BookOriginal.sourceFolder(): Uri =
    if (isSourceDownload) publicDocument("") else treeFolder(uri)

internal val BookOriginal.isSourceDownload: Boolean
    get() {
        if (
            Build.VERSION.SDK_INT < 29 ||
                uri.scheme != "content" ||
                uri.authority != MediaStore.AUTHORITY
        )
            return false
        val path = uri.pathSegments
        return path.size == 3 &&
            (path[0] == MediaStore.VOLUME_EXTERNAL_PRIMARY ||
                path[0] == MediaStore.VOLUME_EXTERNAL) &&
            path[1] == "downloads" &&
            path[2].toLongOrNull() != null
    }

// MediaStore grants access by ownership. Never infer ownership from a title or a filename.
internal fun Context.ownsSourceDownload(o: BookOriginal): Boolean {
    if (
        Build.VERSION.SDK_INT < 29 ||
            !o.isSourceDownload ||
            o.document != publicDocument(o.name).toString()
    )
        return false
    val projection =
        arrayOf(
            MediaColumns.DISPLAY_NAME,
            MediaColumns.RELATIVE_PATH,
            MediaColumns.OWNER_PACKAGE_NAME,
        )
    return contentResolver.query(o.uri, projection, null, null, null)?.use { row ->
        row.count == 1 &&
            row.moveToFirst() &&
            row.getString(0) == o.name &&
            row.getString(1)?.trimEnd('/') == relativeFolder.trimEnd('/') &&
            row.getString(2) == packageName
    } == true
}

private fun Context.newSourceFile(name: String): Uri {
    if (Build.VERSION.SDK_INT >= 29) {
        val values =
            contentValuesOf(
                MediaColumns.DISPLAY_NAME to name,
                MediaColumns.MIME_TYPE to "text/plain",
                MediaColumns.RELATIVE_PATH to relativeFolder,
                MediaColumns.IS_PENDING to 1,
            )
        return contentResolver.insert(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            values,
        ) ?: error("无法在$SOURCE_LOCATION 创建文件")
    }
    val tree = sourceTree() ?: error("请先选择保存目录")
    return DocumentsContract.createDocument(contentResolver, treeFolder(tree), "text/plain", name)
        ?: error("无法在所选目录创建文件")
}

private fun <T> Context.writeSource(uri: Uri, write: (OutputStream) -> T): T {
    val output = contentResolver.openOutputStream(uri, "wt") ?: throw IOException("无法打开 TXT")
    return output.use(write)
}

private fun Library.writeChapters(book: Long, output: OutputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestOutputStream(output, digest).bufferedWriter(Charsets.UTF_8).use { writer ->
        readableDatabase
            .rawQuery(
                "SELECT title,body FROM chapters WHERE book=? ORDER BY num",
                arrayOf(book.toString()),
            )
            .use { rows ->
                check(rows.count > 0) { "没有已下载的章节" }
                while (rows.moveToNext()) {
                    writer.append(rows.getString(0)).append("\n\n")
                    writer.append(rows.getString(1)).append("\n\n")
                }
            }
    }
    return digest.originalHash()
}

// Keep a private rollback copy only while updating an unchanged, unshared download.
private fun Library.backupSource(context: Context, original: BookOriginal, backup: File): Boolean {
    if (stillLinked(original.document, original.book) || !context.canRemoveOriginal(original))
        return false
    if (!original.isSourceDownload) {
        val tree = context.sourceTree() ?: return false
        if (
            !DocumentsContract.isTreeUri(original.uri) ||
                treeFolder(original.uri) != treeFolder(tree)
        )
            return false
    }
    val input =
        context.contentResolver.openInputStream(original.uri) ?: throw IOException("无法核对 TXT")
    return input.use { backup.outputStream().use { output -> original.matches(it, output) } }
}

internal fun Library.saveSourceFile(context: Context, book: Long): BookOriginal =
    synchronized(sourceFileLock) {
        val title =
            query(
                    "SELECT name FROM books JOIN source_books ON source_books.book=books.id WHERE books.id=?",
                    book,
                ) {
                    getString(0)
                }
                .singleOrNull() ?: error("找不到书源书籍")
        val old = originals(setOf(book)).singleOrNull()
        val resolver = context.contentResolver
        val backup =
            if (old != null) File.createTempFile("source-", ".bak", context.cacheDir) else null
        try {
            val reuse = old != null && backup != null && backupSource(context, old, backup)
            val uri = if (reuse) old!!.uri else context.newSourceFile(sourceFileName(title))
            val media = Build.VERSION.SDK_INT >= 29 && uri.authority == MediaStore.AUTHORITY
            try {
                val hash = context.writeSource(uri) { writeChapters(book, it) }
                if (!reuse && Build.VERSION.SDK_INT >= 29 && media) {
                    check(
                        resolver.update(
                            uri,
                            contentValuesOf(MediaColumns.IS_PENDING to 0),
                            null,
                            null,
                        ) == 1
                    )
                }
                // Use the provider’s final name, including any suffix for duplicate titles.
                val name =
                    resolver
                        .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use {
                            if (it.moveToFirst()) it.getString(0) else null
                        } ?: error("无法读取文件名")
                val key = if (media) publicDocument(name).toString() else documentKey(uri)
                val next = BookOriginal(book, uri, key, name, hash)
                writableDatabase.transaction {
                    check(
                        sourceOrigin(book) != null && originals(setOf(book)).singleOrNull() == old
                    )
                    if (!reuse && old != null)
                        delete("shelf_original", "book=?", arrayOf(book.toString()))
                    recordOriginal(next)
                }
                changed()
                next
            } catch (e: Exception) {
                runCatching {
                    when {
                        reuse ->
                            context.writeSource(uri) { output ->
                                backup!!.inputStream().use { it.copyTo(output) }
                            }
                        media -> resolver.delete(uri, null, null)
                        else -> DocumentsContract.deleteDocument(resolver, uri)
                    }
                }
                    .onFailure { e.addSuppressed(it) }
                throw e
            }
        } finally {
            backup?.delete()
        }
    }
