package cn.tingmo.app

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal data class ZipChoice(
    val uri: Uri,
    val encoding: String,
    val entries: List<String>,
    val chosen: Set<Int> = entries.indices.toSet(),
)

@Composable
internal fun ZipChoices(vm: Reader, choice: ZipChoice) {
    var picked by remember(choice) { mutableStateOf(choice.chosen) }
    Modal("选择要导入的书籍", { vm.zipPrompt = null }) {
        Hint("ZIP 内有 ${choice.entries.size} 本书。会逐本解压到临时目录，导入后释放临时文件。")
        TextButton({
            picked =
                if (picked.size == choice.entries.size) emptySet()
                else choice.entries.indices.toSet()
        }) {
            Text(if (picked.size == choice.entries.size) "全部取消" else "全选")
        }
        LazyColumn(Modifier.heightIn(max = 350.dp)) {
            itemsIndexed(choice.entries) { i, name ->
                val enabled = i in picked
                Row(
                    Modifier.fillMaxWidth().clickable {
                        picked = if (enabled) picked - i else picked + i
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(enabled, null)
                    Text(name, Modifier.padding(8.dp), maxLines = 4)
                }
            }
        }
        MainButton(
            "导入 ${picked.size} 本",
            Modifier.fillMaxWidth(),
            picked.isNotEmpty() && !vm.working,
        ) {
            vm.zipPrompt = null
            vm.go(Screen.Home)
            vm.shelfImport.start(
                vm,
                choice.encoding,
                uris = listOf(choice.uri),
                selection = choice.copy(chosen = picked),
            )
        }
    }
}
