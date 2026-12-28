package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale

internal fun Long.storageLabel() = when {
    this >= 1073741824L -> String.format(Locale.ROOT, "%.2f GB", this / 1073741824.0)
    this in 1..1048575L -> String.format(Locale.ROOT, "%.1f KB", this / 1024.0)
    else -> String.format(Locale.ROOT, "%.2f MB", this / 1048576.0)
}

internal fun Library.remainingAudio(book: Book): Long {
    val chapters = chapters(book.id)
    val start = chapters.indexOfFirst { it.id == book.chapter }
    if (start < 0) return chapters.sumOf { it.duration }
    val current = lines(book.chapter).filter { it.id >= book.line }
    return (current.sumOf { it.duration } - book.offset).coerceAtLeast(0L) +
        chapters.drop(start + 1).sumOf { it.duration }
}

@Composable
internal fun CacheManager(vm: Reader, book: Book, close: () -> Unit) {
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val details by produceState("", book, revision) {
        value = vm.io {
            val volumes = vm.db.seriesFor(book.id)?.books
            val series = volumes?.let { vm.db.cacheBytes(it, 1..Int.MAX_VALUE) }
            "本书 ${vm.db.audioBytes(book.id).storageLabel()}" +
                (series?.let { " · 全系列 ${it.storageLabel()}" } ?: "") +
                "\n进度之后已缓存 ${vm.db.remainingAudio(book).clock()}"
        }
    }
    var first by remember { mutableStateOf("1") }
    var last by remember { mutableStateOf(book.count.toString()) }
    var history by remember { mutableStateOf(true) }
    var compress by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var clearAll by remember { mutableStateOf(false) }
    val active by vm.app.active.collectAsStateWithLifecycle()
    val idle = active == null && vm.busy.isBlank()
    val range = (first.toIntOrNull() ?: 0)..(last.toIntOrNull() ?: 0)
    val valid = !range.isEmpty() && range.first >= 1 && range.last <= book.count
    val bytes by produceState<Long?>(null, revision, range, history) {
        value = null
        if (valid) value = vm.io { vm.db.cacheBytes(listOf(book.id), range, history) }
    }
    val action = if (history) "清理旧版本" else "清理所选录音"
    val scope = if (history) "只移除重配前的旧版本，保留当前录音。" else "将移除当前和旧版录音，再听需要重新合成。"
    if (compress) return CompressionDialog(vm, book) { compress = false }
    Modal("缓存管理", close) {
        Heading(book.name, size = 15, limit = 1)
        Hint(details)
        FilledTonalButton({ compress = true }, Modifier.fillMaxWidth(), idle) {
            Text("压缩录音")
        }
        HorizontalDivider()
        Heading("清理缓存", size = 16)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (start in listOf(true, false)) {
                OutlinedTextField(
                    if (start) first else last,
                    { if (start) first = it.take(8) else last = it.take(8) },
                    Modifier.weight(1f),
                    label = { Text(if (start) "起始章" else "结束章") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = !valid,
                    singleLine = true,
                )
            }
        }
        ListenSwitch("仅清理旧版本", history) { history = it }
        Hint(scope + "原文、台本、角色和进度保留。")
        if (!valid) Hint("请输入 1 至 ${book.count} 之间的有效章节范围")
        else bytes?.let {
            if (it == 0L) Hint(if (history) "所选章节没有旧版本可清理。" else "所选章节没有录音。")
            else Hint("选中录音 ${it.storageLabel()}，其他章节共用的文件会保留。")
        }
        OutlinedButton({ confirm = true }, Modifier.fillMaxWidth(), idle && valid && (bytes ?: 0L) > 0L,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.error)) {
            Text(action)
        }
        HorizontalDivider()
        TextButton({ clearAll = true }, Modifier.fillMaxWidth(), idle && vm.data.bill.bytes > 0L,
            colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) {
            Text("清空本书音频")
        }
    }
    if (clearAll) Confirm(
        "清空本书音频？",
        "将移除全书的原始录音、压缩录音和重配旧版本。保留原文、台本、角色和进度。再次生成可能产生费用。",
        "确认清空", { clearAll = false },
    ) {
        clearAll = false
        vm.change(book.id, { vm.db.clear(book.id) }, close)
    }
    if (confirm) Confirm(action, "本书第 $first 至 $last 章。$scope", action, { confirm = false }) {
        confirm = false
        vm.change(book.id, { vm.db.clearAudioRange(book.id, range, history) }, close)
    }
}
