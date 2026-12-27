package cn.tingmo.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun PrivateVoiceList(
    vm: Reader,
    preview: VoicePreview,
    idle: Boolean,
    choose: ((Voice) -> Unit)?,
    refresh: () -> Unit,
) {
    val all = vm.data.voices.filter { it.personal }
    val removed = all.count { it.hidden }
    var removedTab by remember { mutableStateOf(false) }
    val hidden = removed > 0 && removedTab
    var query by remember { mutableStateOf("") }
    val list = all.filter { it.hidden == hidden && it.matchesVoice(query) }
    var selected by remember { mutableStateOf("") }
    var limit by remember(query, hidden) { mutableIntStateOf(12) }
    var organize by remember { mutableStateOf(false) }
    if (organize)
        OrganizeVoices(vm, all) {
            organize = false
            removedTab = false
            query = ""
        }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        MainButton("刷新私有音色", Modifier.weight(1f), idle, click = refresh)
        if (all.isNotEmpty())
            TextButton(
                {
                    preview.stop()
                    organize = true
                },
                enabled = idle,
            ) {
                Text("批量整理")
            }
    }
    if (all.isEmpty()) {
        Hint("刷新后可试听、重命名或移除。改名仅在听墨生效。")
        return
    }
    if (removed > 0) {
        WrappedChips(listOf("常用 ${all.size - removed}", "已移除 $removed"), if (hidden) 1 else 0) {
            preview.stop()
            removedTab = it == 1
        }
    }
    OutlinedTextField(
        query,
        { query = it },
        Modifier.fillMaxWidth(),
        label = { Text("查找角色、书名、音色名或 ID") },
        singleLine = true,
    )
    Hint(
        when {
            hidden -> "点右侧恢复。已有绑定与录音保留。"
            choose != null -> "点名称选用，回到角色页保存。点铅笔可改名或移除。"
            else -> "点铅笔可改名、查看 ID 或从列表移除。"
        }
    )
    if (list.isEmpty()) Hint("没有匹配的音色")
    for (v in list.take(limit)) {
        HorizontalDivider()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(
                Modifier.weight(1f)
                    .clickable(enabled = idle) {
                        preview.stop()
                        if (!hidden && choose != null && v.available) choose(v) else selected = v.id
                    }
                    .padding(vertical = 4.dp)
            ) {
                Heading(v.name, size = 16)
                Hint(v.detail, limit = 2)
            }
            val playing = preview.current == v.id
            Act(
                if (playing) Icons.Rounded.StopCircle else Icons.Rounded.PlayCircle,
                if (playing) "停止试听" else "试听${v.name}",
            ) {
                preview.listen(v)
            }
            Act(
                if (hidden) Icons.Rounded.Restore else Icons.Rounded.Edit,
                if (hidden) "恢复${v.name}" else "管理${v.name}",
                idle,
            ) {
                preview.stop()
                if (hidden) {
                    val key = vm.options.moss
                    vm.run("恢复音色") { vm.io { vm.db.editPrivateVoice(key, v.id, hidden = false) } }
                } else selected = v.id
            }
        }
    }
    if (list.size > limit) TextButton({ limit += 12 }) { Text("显示更多") }
    all.find { it.id == selected }
        ?.let { v ->
            ManagePrivateVoice(vm, v) { selected = "" }
        }
}

@Composable
private fun ManagePrivateVoice(vm: Reader, voice: Voice, close: () -> Unit) {
    var title by remember(voice.id) { mutableStateOf(voice.name) }
    var remove by remember { mutableStateOf(false) }
    val key = vm.options.moss
    fun save(hide: Boolean) {
        val name = if (hide) null else title.trim()
        vm.run(if (hide) "移除音色" else "重命名音色") {
            vm.io { vm.db.editPrivateVoice(key, voice.id, name, hidden = if (hide) true else null) }
            close()
        }
    }
    Modal("管理私有音色", close) {
        OutlinedTextField(
            title,
            { title = it.take(50) },
            Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("音色名称") },
        )
        Hint("改名仅在听墨生效，刷新后保留。")
        if (voice.uses.isNotEmpty()) Hint("正在使用 · " + voice.uses.joinToString("、", limit = 5))
        SelectionContainer { Hint("ID · ${voice.id}") }
        MainButton("保存名称", Modifier.fillMaxWidth(), !vm.working && title.trim().length in 1..50) {
            save(false)
        }
        TextButton({ remove = true }, enabled = !vm.working) { Text("从列表移除", color = colors.error) }
    }
    if (remove)
        Confirm(
            "移除「${voice.name}」？",
            "将从听墨的选声列表移除，可在「已移除」恢复。MOSS 云端音色、已绑定的角色和录音都会保留。",
            "移除",
            { remove = false },
        ) {
            remove = false
            save(true)
        }
}
