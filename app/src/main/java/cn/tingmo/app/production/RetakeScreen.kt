package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

@Composable
internal fun ColumnScope.RetakeScreen(vm: Reader, book: Book, version: Int, running: Boolean) {
    if (running) {
        Hint("任务结束后可重新检查录音。", Modifier.padding(18.dp))
        return
    }
    val cfg = vm.options
    val scan by
        produceState<Result<RetakeList>?>(null, book.id, version, cfg) {
            value = null
            value =
                try {
                    Result.success(vm.io { vm.db.retakeList(book.id, cfg) })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
        }
    val data = scan?.getOrNull()
    if (data == null) {
        Hint(
            (scan?.exceptionOrNull() as? Exception)?.userMessage() ?: "正在逐章比对录音…",
            Modifier.padding(18.dp),
        )
        return
    }
    var chosen by remember(data) { mutableStateOf(emptySet<ScriptPlace>()) }
    var confirm by remember(data) { mutableStateOf<RetakePlan?>(null) }
    var query by rememberSaveable(book.id) { mutableStateOf("") }
    val shown =
        remember(data, query) {
            data.rows.filter {
                query.isBlank() || it.text.contains(query, true) || it.no.toString() == query
            }
        }
    val affected = data.rows.filter { it.changed }
    val continuous = data.rows.count { it.continuous }
    val picked = remember(data, chosen) { data.rows.filter { it.place in chosen } }
    LazyColumn(
        Modifier.weight(1f),
        contentPadding = pagePadding,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Panel {
                Heading("受影响的录音", size = 18)
                if (affected.isNotEmpty() || continuous == 0)
                    Hint(
                        "${affected.map { it.no }.distinct().size} 章 · ${affected.size} 句有变化 · ${data.unchanged} 句可沿用"
                    )
                if (data.skipped > 0) Hint("跳过 ${data.skipped} 句单音色、其他模型或设置不匹配的录音。")
                if (data.rows.any { it.legacy }) Hint("旧版录音没有逐句参数记录，需手动选择。")
                if (continuous > 0) Hint("有 $continuous 处旧录音可改为整句连读。手动勾选后才会重配。")
                if (data.rows.isNotEmpty()) {
                    OutlinedTextField(
                        query,
                        { query = it.take(80) },
                        Modifier.fillMaxWidth(),
                        shape = small,
                        singleLine = true,
                        placeholder = { Text("人物、台词或章号") },
                    )
                    FlowRow {
                        if (affected.isNotEmpty())
                            TextButton({
                                chosen = chosen + shown.filter { it.changed }.map { it.place }
                            }) {
                                Text("选中有变化的句子")
                            }
                        if (chosen.isNotEmpty()) TextButton({ chosen = emptySet() }) { Text("清空") }
                    }
                }
            }
        }
        items(shown, key = { "${it.place.chapter}.${it.place.line}" }) { row ->
            val checked = row.place in chosen
            Surface(
                onClick = {
                    chosen = if (checked) chosen - row.places.toSet() else chosen + row.places
                },
                shape = small,
                color = if (checked) colors.primaryContainer else colors.surface,
            ) {
                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked, null, Modifier.padding(8.dp))
                    Column(Modifier.weight(1f)) {
                        Hint("${row.location} · ${row.reason}")
                        Text(row.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    if (data.rows.isNotEmpty())
        MainButton(
            "核对费用 · 已选 ${picked.size} 句",
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp),
            chosen.isNotEmpty() && !vm.working,
        ) {
            if (!cfg.speechReady) vm.go(Screen.Settings)
            else {
                val selection = chosen
                vm.run("估算重配费用") { confirm = vm.io { vm.db.planRetakes(book.id, selection, cfg) } }
            }
        }
    confirm?.let { plan ->
        Modal("核对重配范围", { confirm = null }) {
            val joined = picked.any { it.continuous }
            Heading(
                if (joined && picked.size == 1) "整句连读 · ${plan.chosen.size} 个片段"
                else "${plan.chosen.map { it.chapter }.distinct().size} 章 · ${picked.size} 句"
            )
            var expanded by remember { mutableStateOf(false) }
            if (picked.size > 1)
                TextButton({ expanded = !expanded }) { Text(if (expanded) "收起清单" else "查看所选台词") }
            if (expanded || picked.size == 1)
                LazyColumn(Modifier.heightIn(max = 156.dp)) {
                    items(picked) { row ->
                        Hint(
                            "${row.location}\n${row.text}",
                            Modifier.padding(bottom = 4.dp),
                        )
                    }
                }
            if (joined) {
                Text("预计合成 ${plan.requests} 次 · ${plan.estimate.characters} 字符")
                if (plan.estimate.reused > 0) Hint("复用 ${plan.estimate.reused} 个片段")
                if (plan.estimate.silent > 0) Hint("静音 ${plan.estimate.silent} 个片段")
            } else Text(plan.estimate.detail())
            Heading(cfg.engineName + " · " + plan.estimate.cost(cfg), size = 16)
            if (vm.production.cap > 0) Hint("本批预算 " + vm.production.cap.yuan())
            Hint("只发送所选朗读稿。逐句成功后替换，可对比上版。未成功的句子保留原录音。")
            if (!cfg.externalVoice) Hint(MOSS_RETRY_NOTICE)
            MainButton("确认重配", Modifier.fillMaxWidth(), !vm.working) {
                confirm = null
                vm.startRetakes(plan)
            }
        }
    }
}
