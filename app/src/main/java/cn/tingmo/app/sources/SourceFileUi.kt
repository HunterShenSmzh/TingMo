package cn.tingmo.app

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

// Android 8 and 9 need a writable folder grant. Keep it separate from the shelf scanner.
@Composable
internal fun rememberSourceDestination(vm: Reader, save: () -> Unit): () -> Unit {
    if (Build.VERSION.SDK_INT >= 29) return save
    val choose =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                try {
                    vm.app.contentResolver.takePersistableUriPermission(uri, DOCUMENT_GRANT)
                    vm.app.shelfPrefs().edit().putString(SOURCE_TREE, uri.toString()).apply()
                    save()
                } catch (_: SecurityException) {
                    vm.say("无法写入这个目录，请重新选择")
                }
            }
        }
    return { if (vm.app.sourceTree() != null) save() else choose.launch(null) }
}

internal fun Context.openSourceFolder(file: BookOriginal): Boolean {
    val folder = file.sourceFolder()
    val view =
        Intent(Intent.ACTION_VIEW).setDataAndType(folder, DocumentsContract.Document.MIME_TYPE_DIR)
    val browse =
        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, folder)
        }
    return runCatching { startActivity(view) }.isSuccess ||
        runCatching { startActivity(browse) }.isSuccess ||
        (file.isSourceDownload &&
            runCatching { startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }.isSuccess)
}

private fun BookOriginal.location(): String {
    val folder =
        if (isSourceDownload) SOURCE_LOCATION
        else DocumentsContract.getTreeDocumentId(uri).substringAfter(':').trimEnd('/')
    return "$folder/$name"
}

@Composable
internal fun SourceFileActions(vm: Reader, book: Long) {
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val file by
        produceState<BookOriginal?>(null, book, revision) {
            value = vm.io {
                vm.db.originals(setOf(book)).singleOrNull()?.takeIf {
                    (it.isSourceDownload || DocumentsContract.isTreeUri(it.uri)) &&
                        vm.app.canRemoveOriginal(it)
                }
            }
        }
    val context = LocalContext.current
    val save =
        rememberSourceDestination(vm) {
            vm.run("保存 TXT") {
                val saved = vm.io { vm.db.saveSourceFile(vm.app, book) }
                vm.say("已保存到 ${saved.location()}")
            }
        }
    val current = file
    if (current != null) {
        SelectionContainer { Hint(current.location()) }
    } else Hint("可将已导入的章节保存为本地 TXT")
    Row {
        if (current != null)
            TextButton({
                if (!context.openSourceFolder(current)) vm.say("请在文件管理中查看 ${current.location()}")
            }) {
                Text("打开文件夹")
            }
        TextButton(save, enabled = !vm.working) {
            Text(if (current == null) "保存为 TXT" else "更新 TXT")
        }
    }
}
