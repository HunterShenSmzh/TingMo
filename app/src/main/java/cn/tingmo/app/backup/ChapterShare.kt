package cn.tingmo.app

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

private fun Context.sharedChapters() = File(cacheDir, "shared-chapters")

/** Only the generated file identified by an exact, temporary read grant can be opened. */
class ChapterProvider : ContentProvider() {
    private val token = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}[.](wav|mp3)")

    override fun onCreate() = true

    private fun resolve(uri: Uri): File {
        val name = uri.pathSegments.singleOrNull() ?: throw FileNotFoundException()
        if (!token.matches(name)) throw FileNotFoundException()
        val file = File(checkNotNull(context).sharedChapters(), name)
        if (!file.isFile) throw FileNotFoundException()
        return file
    }

    override fun getType(uri: Uri) =
        if (resolve(uri).extension == "wav") "audio/wav" else "audio/mpeg"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("只读录音")
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): MatrixCursor {
        val file = resolve(uri)
        val values = mapOf(
            OpenableColumns.DISPLAY_NAME to (uri.getQueryParameter("name") ?: file.name),
            OpenableColumns.SIZE to file.length(),
        )
        val columns = projection?.filter { it in values } ?: values.keys.toList()
        return MatrixCursor(columns.toTypedArray(), 1).apply { addRow(columns.map { values[it] }) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int =
        throw UnsupportedOperationException()
}

internal fun cleanSharedChapters(context: Context) {
    val cutoff = System.currentTimeMillis() - 86_400_000L
    context.sharedChapters().listFiles()?.forEach {
        if (it.isFile && it.lastModified() < cutoff) it.delete()
    }
}

internal fun shareChapter(
    context: Context, db: Library, chapter: Chapter, mp3: Boolean, mode: Int, align: Boolean,
    mix: ExportMix? = null,
    report: (String) -> Unit = {},
): Intent {
    cleanSharedChapters(context)
    val folder = context.sharedChapters().apply { mkdirs() }
    val name = ArchiveAudio.filename(chapter, mp3)
    val temp = File(folder, UUID.randomUUID().toString() + if (mp3) ".mp3" else ".wav")
    try {
        temp.outputStream().buffered(65536).use { out ->
            ArchiveAudio.export(context, db, listOf(chapter), mode, out, align, mp3, mix, report)
        }
        val uri = Uri.Builder().scheme("content").authority(context.packageName + ".chapters")
            .appendPath(temp.name).appendQueryParameter("name", name).build()
        val send = Intent(Intent.ACTION_SEND).apply {
            type = if (mp3) "audio/mpeg" else "audio/wav"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, name)
            clipData = ClipData.newRawUri(name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "分享章节音频")
    } catch (e: Throwable) {
        temp.delete()
        throw e
    }
}
