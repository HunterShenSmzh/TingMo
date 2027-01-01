package cn.tingmo.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun PickSources(
    rules: List<SourceRule>,
    current: List<SourceRule>,
    close: () -> Unit,
    confirm: (Set<String>) -> Unit,
) {
    var selected by remember(rules) { mutableStateOf(current.map { it.origin }.toSet()) }
    var query by remember { mutableStateOf("") }
    val filtered =
        remember(rules, query) {
            rules.filter { it.name.contains(query, true) || it.summary.contains(query, true) }
        }
    Modal("选择书源", close) {
        if (rules.size > 6)
            OutlinedTextField(
                query,
                { query = it.take(80) },
                Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("筛选站点名称或域名") },
            )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Hint("已选 ${selected.size} 个", Modifier.weight(1f))
            TextButton({ selected = selected + filtered.map { it.origin } }) {
                Text(if (query.isBlank()) "全选" else "选中筛选项")
            }
            TextButton({ selected = emptySet() }) { Text("清空") }
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
            items(filtered, key = { it.origin }) { rule ->
                val checked = rule.origin in selected
                Row(
                    Modifier.fillMaxWidth()
                        .clickable {
                            selected =
                                if (checked) selected - rule.origin else selected + rule.origin
                        }
                        .padding(vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked, null, Modifier.padding(end = 10.dp))
                    Column(Modifier.weight(1f)) {
                        Heading(rule.name, size = 16)
                        Hint(rule.summary, limit = 2)
                    }
                    TextButton({ confirm(setOf(rule.origin)) }) { Text("仅此站") }
                }
            }
        }
        Hint("搜索词将发送到所选站点，最多同时查询 $SEARCH_PARALLEL 个。")
        MainButton("确定", Modifier.fillMaxWidth(), selected.isNotEmpty()) { confirm(selected) }
    }
}

@Composable
internal fun SearchSummary(search: SourceSearch, details: () -> Unit) {
    val total = search.progress.size
    val failed = search.progress.values.count { it.error.isNotEmpty() }
    val stopped = search.progress.values.count { it.state == "已停止" }
    val done = total - search.running - stopped
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Heading("${search.keyword} · ${search.groups.size} 本", limit = 1)
                Hint(
                    "已处理 $done / $total 个站点" +
                        when {
                            stopped > 0 -> " · 已停止"
                            failed > 0 -> " · $failed 个失败"
                            else -> ""
                        }
                )
            }
            if (search.running > 0) TextButton(search::stop) { Text("停止") }
            TextButton(details) { Text("详情") }
        }
        if (search.running > 0)
            LinearProgressIndicator(
                { done.toFloat() / total.coerceAtLeast(1) },
                Modifier.fillMaxWidth(),
            )
    }
}

@Composable
internal fun SearchStatus(
    vm: Reader,
    search: SourceSearch,
    use: (Set<String>) -> Unit,
    close: () -> Unit,
) {
    Modal("书源状态", close) {
        val rows = search.progress.values.sortedBy { it.rule.name }
        val count = rows.count { it.count > 0 }
        Hint(
            "$count 个有结果 · ${rows.count { it.state == "无结果" }} 个无结果 · ${rows.count { it.error.isNotEmpty() }} 个失败"
        )
        if (search.running == 0 && count in 1 until rows.size) {
            OutlinedButton({ use(search.keepResponding()) }, Modifier.fillMaxWidth()) {
                Text("下次仅搜索有结果的 $count 个站点")
            }
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp)) {
            items(rows, key = { it.rule.origin }) { entry ->
                Row(
                    Modifier.padding(vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Heading(entry.rule.name, size = 16)
                        Hint(entry.rule.summary, limit = 2)
                        if (entry.error.isNotBlank()) Hint(entry.error, tint = colors.error)
                        else Hint(entry.state + if (entry.count > 0) " · ${entry.count} 条" else "")
                    }
                    if (entry.error.isNotEmpty() || entry.state == "已停止")
                        TextButton({ search.retry(entry.rule.origin) }) { Text("重试") }
                    else if (entry.more && entry.state == "已返回")
                        TextButton({ search.retry(entry.rule.origin) }) { Text("下一页") }
                }
            }
        }
        if (rows.any { it.error.isNotEmpty() || it.state == "已停止" })
            MainButton("重试未完成的站点", Modifier.fillMaxWidth()) {
                rows
                    .filter { it.error.isNotEmpty() || it.state == "已停止" }
                    .forEach { search.retry(it.rule.origin) }
            }
    }
}
