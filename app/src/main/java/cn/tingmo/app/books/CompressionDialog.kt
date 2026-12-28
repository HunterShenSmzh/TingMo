package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal const val COMPRESSING = "正在压缩录音"

internal fun Reader.compressRecordings(
    request: List<CompressionChoice>,
    drop: Boolean,
    task: ArchiveTask,
    titles: Map<Long, String> = emptyMap(),
    complete: (String) -> Unit,
) {
    if (working || request.isEmpty()) return
    task.start()
    val playing = app.listening.value?.book?.id
    if (drop && request.any { it.chapter.book == playing }) app.deck?.close()
    run(COMPRESSING) {
        val summary = io {
            var count = 0
            var change = 0L
            var failure = ""
            for ((index, choice) in request.withIndex()) {
                if (task.cancel.get()) break
                val chapter = choice.chapter
                val prefix = titles[chapter.book]?.let { "$it · " }.orEmpty()
                try {
                    val label = prefix + "第 ${chapter.no} 章 · ${index + 1}/${request.size} 章"
                    task.info = label
                    val outcome = db.compressChapter(chapter, drop, app.cacheDir, task.cancel::get) { at, total ->
                        task.info = "$label\n正在编码 $at/$total 句"
                    }
                    count++
                    change += outcome.delta
                } catch (e: Exception) {
                    if (!task.cancel.get()) failure = prefix + "第 ${chapter.no} 章 · " + e.userMessage()
                    break
                }
            }
            val storage = if (change > 0) "释放 ${change.storageLabel()}"
                else if (change < 0) "新增 ${(-change).storageLabel()}" else "空间无变化"
            listOfNotNull(
                "已完成 $count/${request.size} 章 · $storage",
                if (task.cancel.get()) "已取消，未完成的章节保留原音。" else null,
                failure.takeIf { it.isNotEmpty() },
                if (count > 0 && !drop) "已保留原录音，仍按原音播放。" else null,
                if (count > 0 && drop) "已切换为 MP3，共用录音及重配历史保留。" else null
            ).joinToString("\n")
        }
        complete(summary)
    }
}

@Composable
internal fun CompressionDialog(vm: Reader, book: Book, close: () -> Unit) {
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val active by vm.app.active.collectAsStateWithLifecycle()
    val task = remember { ArchiveTask() }
    var result by remember { mutableStateOf("") }
    val busy = vm.busy == COMPRESSING
    val choices by produceState<List<CompressionChoice>?>(null, book.id, revision, busy) {
        if (!busy) value = vm.io { vm.db.compressionChoices(book.id) }
    }
    var selected by remember { mutableStateOf<Set<Long>?>(null) }
    var remove by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val chapters = choices.orEmpty().map { it.chapter }
    val ids = selected ?: chapters.mapTo(mutableSetOf()) { it.id }
    val picked = choices.orEmpty().filter { it.chapter.id in ids }
    val pending = picked.filter { remove || !it.retained }
    val before = picked.sumOf { it.wav }
    val after = picked.sumOf { it.mp3 }
    val added = picked.filterNot { it.retained }.sumOf { it.mp3 }
    val idle = active == null && vm.busy.isEmpty()

    fun begin() {
        confirm = false
        if (vm.working || pending.isEmpty()) return
        val drop = remove
        val request = pending.toList()
        remove = false
        vm.compressRecordings(request, drop, task) { result = it }
    }

    if (busy) {
        task.Status(vm.busy)
        return
    }
    Modal("压缩录音", close) {
        if (result.isNotEmpty()) {
            Hint(result)
            MainButton("完成", Modifier.fillMaxWidth(), click = close)
        } else if (choices == null) Hint("正在检查本书录音…")
        else if (chapters.isEmpty()) Hint("没有可压缩的 WAV 录音。仅处理已完成合成的章节。")
        else {
            Hint("本机转为 MP3 · 96 kbps · 支持逐句定位和重配")
            ChapterPicker(chapters, ids) { selected = it }
            HorizontalDivider()
            Heading("已选 ${picked.size} 章", size = 16)
            Hint("原录音 ${before.storageLabel()}  →  MP3 约 ${after.storageLabel()}")
            Row(
                Modifier.fillMaxWidth().toggleable(remove, role = Role.Checkbox) { remove = it }
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(remove, null)
                Text("压缩并校验成功后删除原始录音", Modifier.padding(start = 8.dp))
            }
            Hint(when {
                picked.isEmpty() -> "请至少选择一章。"
                remove -> "预计释放 ${(before - added).coerceAtLeast(0).storageLabel()}。共用录音和历史版本会保留，实际释放量可能更少。"
                added == 0L -> "已保留原音和 MP3 副本，无需再次压缩。"
                else -> "保留原音，预计额外占用 ${added.storageLabel()}。"
            }, tint = if (remove) colors.error else colors.onSurfaceVariant)
            MainButton(
                when {
                    !remove -> "开始压缩"
                    added == 0L -> "校验并删除原音（${pending.size} 章）"
                    else -> "压缩并删除原音（${pending.size} 章）"
                },
                Modifier.fillMaxWidth(), idle && pending.isNotEmpty(),
            ) {
                if (remove) confirm = true else begin()
            }
        }
    }
    if (confirm) {
        val numbers = pending.map { it.chapter.no }
        val scope = buildList {
            var i = 0
            while (i < numbers.size) {
                val first = numbers[i]
                while (i < numbers.lastIndex && numbers[i + 1] == numbers[i] + 1) i++
                add(if (first == numbers[i]) first.toString() else "$first–${numbers[i]}")
                i++
            }
        }.joinToString("、")
        Confirm("删除原始录音？",
            "《${book.name}》\n第 $scope 章，共 ${pending.size} 章。\n\n每章校验通过后改用 MP3 播放，删除的 WAV 无法恢复。失败或取消的章节保留原音。",
            "确认删除原音", { confirm = false }, ::begin)
    }
}
