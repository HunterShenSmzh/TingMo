package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal data class RepairPoint(val book: Book, val chapter: Chapter, val cue: Cue)

@Composable
internal fun PlayerRepair(vm: Reader, point: RepairPoint, dismiss: () -> Unit) {
    val (book, chapter, original) = point
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val task by vm.app.active.collectAsStateWithLifecycle()
    var panel by remember { mutableIntStateOf(0) }
    val data by produceState<PageData?>(null, revision, point) {
        value = vm.io {
            PageData(
                book = book,
                ch = vm.db.chapter(chapter.id),
                lines = vm.db.lines(chapter.id),
                people = vm.db.cast(book.id),
                series = vm.db.seriesFor(book.id),
                voices = (vm.db.personal(vm.options.moss) + vm.db.voices()).distinctBy { it.id },
            )
        }
    }
    val page = data ?: return
    val ch = page.ch ?: return
    val line = page.lines.firstOrNull { it.id == original.id } ?: return
    val actor = page.people.firstOrNull { it.name == line.role }
    val busy = task != null || vm.busy.isNotEmpty()
    val updated = line.clip != original.clip && line.clip.isNotEmpty()
    fun resume() {
        dismiss()
        if (line.clip.isNotBlank()) vm.play(ch.id, line.id)
        else vm.go(Screen.Chapter, book.id, ch.id, line.id)
    }
    fun close() {
        if (vm.app.listening.value?.ch?.id == ch.id && !updated) dismiss() else resume()
    }
    if (vm.confirm.isNotEmpty()) return
    when {
        panel == 1 -> CueEditor(vm, ch, line, page.people) { panel = 0 }
        panel == 2 && actor != null -> {
            when {
                vm.options.usesHub -> HubActorDialog(vm, actor, data = page) { panel = 0 }
                vm.options.usesCustom || vm.options.usesFish ->
                    CustomActorDialog(vm, actor, data = page) { panel = 0 }
                else -> ActorDialog(vm, actor, page) { panel = 0 }
            }
        }
        else -> Modal("第 ${line.id} 句 · ${line.role}", { if (!busy) close() }) {
            var expand by remember { mutableStateOf(false) }
            var clipped by remember { mutableStateOf(false) }
            Text(
                line.text,
                maxLines = if (expand) Int.MAX_VALUE else 4,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                onTextLayout = { if (!expand) clipped = it.hasVisualOverflow },
            )
            if (clipped) TextButton({ expand = !expand }) { Text(if (expand) "收起" else "展开全文") }
            if (updated) Hint("新录音已保存，可试听或换回上一版。", tint = colors.primary)
            if (busy) Hint(task?.label ?: vm.busy)
            else key(line.clip) {
                RecordingVersions(vm, ch, line) { panel = 0 }
            }
            if (updated)
                MainButton("保留当前录音并继续", Modifier.fillMaxWidth(), !busy) { resume() }
            if (!updated)
                MainButton("重新生成这一句", Modifier.fillMaxWidth(), !busy) {
                    vm.prepare(listOf(ch), only = line.id, expand = false, edit = CueRevision(line, line))
                }
            TextButton({ panel = 1 }, Modifier.fillMaxWidth(), enabled = !busy) {
                Text("修改角色或读音")
            }
            if (actor != null)
                TextButton({ panel = 2 }, Modifier.fillMaxWidth(), enabled = !busy) {
                    Text("调整「${line.role}」的音色")
                }
            val flagged by produceState(false, revision) {
                value = vm.io { line.id in vm.db.flaggedLines(ch.id) }
            }
            TextButton({
                vm.run("保存标记") { vm.io { vm.db.flagCue(ch.id, line.id, !flagged) } }
            }, Modifier.fillMaxWidth()) { Text(if (flagged) "取消标错" else "标记错误") }
            if (!updated)
                OutlinedButton({ resume() }, Modifier.fillMaxWidth(), enabled = !busy) {
                    Text(if (line.clip.isBlank()) "查看台本" else "从这句继续听")
                }
        }
    }
}
