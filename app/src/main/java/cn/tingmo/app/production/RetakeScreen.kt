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
                query.isBlank() || it.text.contains(query, true) ||
                    it.reason.contains(query, true) || it.no.toString() == query
            }
        }
    val affected = data.rows.filter { it.changed }
    val repairs = data.rows.count { it.reason == HUB_TRUNCATED }
    val continuous = data.rows.count { it.continuous } - repairs
    val picked = remember(data, chosen) { data.rows.filter { it.place in chosen } }
    LazyColumn(
        Modifier.weight(1f),
        contentPadding = pagePadding,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Panel {
                Heading("受影响的录音", size = 18)
                if (affected.isNotEmpty() || continuous + repairs == 0)
                    Hint(
                        "${affected.map { it.no }.distinct().size} 章 · ${affected.size} 句有变化 · ${data.unchanged} 句可沿用"
                    )
                if (data.skipped > 0) Hint("跳过 ${data.skipped} 句单音色或设置不匹配的录音。")
                if (data.rows.any { it.legacy }) Hint("旧版录音缺少逐句参数，需手动勾选。")
                if (repairs > 0) Hint("Hub 合并漏读 $repairs 处，可搜索「漏读」筛选。", tint = colors.primary)
                if (continuous > 0) Hint("$continuous 处旧录音可勾选改为整句连读。")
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
            Heading("语音 · " + plan.estimate.cost(cfg), limit = Int.MAX_VALUE)
            FeeBudget(vm.production.cap, plan.estimate.price)
            Hint("逐句成功后替换，可对比上版。未完成的句子保留原录音。", tint = colors.onSurface)
            Hint(cfg.speechDestination())
            if (plan.estimate.readerSummary.isNotEmpty()) Hint(plan.estimate.readerSummary, tint = colors.primary)
            Hint("仅处理有权使用的内容")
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
            FeeDetails {
                if (joined) {
                    Hint("预计合成 ${plan.requests} 次 · ${plan.estimate.characters} " +
                        if (cfg.usesFish) "字节" else "字符")
                    if (plan.estimate.reused > 0) Hint("复用 ${plan.estimate.reused} 个片段")
                    if (plan.estimate.silent > 0) Hint("静音 ${plan.estimate.silent} 个片段")
                } else Hint(plan.estimate.detail(cfg))
                SpeechBillingNotes(cfg)
            }
            MainButton("确认重配", Modifier.fillMaxWidth(), !vm.working) {
                confirm = null
                vm.startRetakes(plan)
            }
        }
    }
}
