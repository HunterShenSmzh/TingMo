package cn.tingmo.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/** A portable role-to-voice map. Never infer identity from a title, timestamp or list order. */
internal fun readVoiceList(input: String, known: Set<String>): Map<String, String> {
    val data = JSONObject(input.removePrefix("\uFEFF").trim())
    require(data.length() in 1..known.size) { "清单为空或音色数量超出当前音色库" }
    return buildMap {
        for (name in data.keys()) {
            val label = name.trim()
            val id = (data.opt(name) as? String)?.trim()
            require(label.length in 1..50 && label.none(Char::isISOControl)) { "名称须为 1 到 50 个字" }
            require(id != null && id in known) { "清单包含未找到的音色，请核对账号并刷新" }
            require(put(id, label) == null) { "清单中有重复音色 ID" }
        }
    }
}

@Composable
internal fun OrganizeVoices(vm: Reader, voices: List<Voice>, close: () -> Unit) {
    val key = vm.options.moss
    val ids = remember(voices) { voices.map { it.id }.toSet() }
    var names by remember { mutableStateOf(emptyMap<String, String>()) }
    var checked by remember { mutableStateOf(emptySet<String>()) }
    var search by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val selected = voices.filter { it.id in checked }
    if (importing)
        VoiceListImport(vm, ids, { importing = false }) {
            names = it
            checked = it.keys
            search = ""
            importing = false
        }
    if (confirm) {
        val labels =
            selected.joinToString("、", limit = 6, truncated = "…") { names[it.id] ?: it.name }
        Confirm(
            "仅保留 ${selected.size} 个音色？",
            "保留「$labels」。其余 ${voices.size-selected.size} 个可在「已移除」中恢复。仅整理听墨列表，云端、角色绑定与录音保留。",
            "确认整理",
            { confirm = false },
        ) {
            confirm = false
            val keep = checked
            val labelsToSave = names
            vm.run("整理私有音色") {
                vm.io { vm.db.organizePrivateVoices(key, ids, keep, labelsToSave) }
                close()
            }
        }
    }
    Modal("批量整理", close) {
        Hint("勾选要保留的音色，或用已有的角色清单匹配。清单中的名称会作为听墨显示名。")
        OutlinedButton({ importing = true }, Modifier.fillMaxWidth(), enabled = !vm.working) {
            Text("导入角色清单")
        }
        OutlinedTextField(
            search,
            { search = it },
            Modifier.fillMaxWidth(),
            label = { Text("搜索名称或 ID") },
            singleLine = true,
        )
        val result = voices.filter {
            it.matchesVoice(search) || names[it.id]?.contains(search, true) == true
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
            items(result, key = { it.id }) { v ->
                val picked = v.id in checked
                Row(
                    Modifier.fillMaxWidth()
                        .toggleable(picked, enabled = !vm.working) {
                            checked = if (it) checked + v.id else checked - v.id
                        }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(picked, null, modifier = Modifier.padding(end = 10.dp))
                    Column(Modifier.weight(1f)) {
                        Heading(names[v.id] ?: v.name, size = 16)
                        Hint(v.detail, limit = 1)
                    }
                }
            }
        }
        MainButton(
            "保留所选 · ${checked.size}/${voices.size}",
            Modifier.fillMaxWidth(),
            !vm.working && checked.isNotEmpty() && ids.containsAll(checked),
        ) {
            confirm = true
        }
    }
}

@Composable
private fun VoiceListImport(
    vm: Reader,
    ids: Set<String>,
    close: () -> Unit,
    loaded: (Map<String, String>) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    fun match(raw: String) {
        try {
            loaded(readVoiceList(raw, ids))
        } catch (e: org.json.JSONException) {
            error = "请使用 JSON 格式的角色清单"
        } catch (e: IllegalArgumentException) {
            error = e.userMessage()
        }
    }
    val open =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                vm.run("读取角色清单") {
                    val raw = vm.io {
                        vm.app.contentResolver
                            .openInputStream(uri)
                            ?.use { it.readLimited(256 * 1024).decodeToString() }
                            .orEmpty()
                    }
                    match(raw)
                }
        }
    Modal("导入角色清单", close) {
        Hint("选择 JSON 文件或粘贴内容。每个角色对应一个完整音色 ID，匹配后可再勾选。")
        OutlinedButton(
            { open.launch(arrayOf("application/json", "text/plain")) },
            Modifier.fillMaxWidth(),
            enabled = !vm.working,
        ) {
            Text("选择清单文件")
        }
        OutlinedTextField(
            text,
            {
                text = it.take(65536)
                error = ""
            },
            Modifier.fillMaxWidth(),
            label = { Text("角色清单内容") },
            placeholder = { Text("""{"角色名":"音色 ID"}""") },
            minLines = 2,
            maxLines = 5,
        )
        if (error.isNotEmpty()) Hint(error, tint = colors.error)
        MainButton("匹配音色", Modifier.fillMaxWidth(), text.isNotBlank() && !vm.working) {
            match(text)
        }
    }
}
