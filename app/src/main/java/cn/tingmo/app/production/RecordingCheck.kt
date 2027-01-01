package cn.tingmo.app

import android.content.Context
import android.media.MediaPlayer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

private suspend fun playTake(source: Recording) {
    val done = CompletableDeferred<Unit>()
    val player = MediaPlayer()
    try {
        player.setOnErrorListener { _, _, _ ->
            done.completeExceptionally(IllegalStateException("这段录音无法播放"))
            true
        }
        player.setOnCompletionListener { done.complete(Unit) }
        player.setOnPreparedListener {
            runCatching { it.start() }.onFailure { error -> done.completeExceptionally(error) }
        }
        source.file.inputStream().use { player.setDataSource(it.fd, source.start, source.size) }
        player.prepareAsync()
        done.await()
    } finally {
        player.setOnPreparedListener(null)
        player.release()
    }
}

@Composable
internal fun RecordingCheck(vm: Reader, book: Book, chapters: List<Chapter>, running: Boolean, version: Int) {
    val series = vm.data.series
    val options = if (series == null) listOf("本书", "选章") else listOf("本书", "选章", "全系列")
    val ready = remember(chapters) { chapters.filter { it.ready > 0 } }
    var scope by rememberSaveable(series?.id) { mutableIntStateOf(0) }
    var selected by rememberSaveable { mutableLongStateOf(vm.route.chapter.takeIf { it > 0 } ?: book.chapter) }
    val chapter = ready.find { it.id == selected } ?: ready.firstOrNull()
    var choosing by remember { mutableStateOf(false) }
    var request by rememberSaveable { mutableIntStateOf(0) }
    var paused by rememberSaveable { mutableStateOf(false) }
    var failure by remember { mutableStateOf("") }
    var report by remember { mutableStateOf<RecordingReport?>(null) }
    var completed by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var progress by remember { mutableStateOf<ScanProgress?>(null) }
    var editing by remember { mutableStateOf<TakeIssue?>(null) }
    var playing by remember { mutableStateOf<List<TakeIssue>>(emptyList()) }
    var current by remember { mutableStateOf<TakeIssue?>(null) }
    val listening by vm.app.listening.collectAsStateWithLifecycle()
    val occupied = listening?.let { it.playing || it.waiting } == true ||
        vm.speech.status?.let { !it.paused && !it.finished && it.error.isEmpty() } == true
    val blocked = occupied || running
    val scanning = request > 0 && report == null && failure.isEmpty()
    val listState = rememberLazyListState()
    val prefs = remember { vm.app.getSharedPreferences("checked-takes", Context.MODE_PRIVATE) }
    var reviews by remember { mutableIntStateOf(0) }
    var filter by remember { mutableIntStateOf(0) }
    val volumes = if (scope == 2 && series != null) series.books else listOf(book.id)
    val only = if (scope == 1) chapter?.id else 0L
    val rows = remember(report, reviews, filter) {
        report?.issues.orEmpty().filter { item ->
            val checked = prefs.getString(item.key, "") == item.stamp
            if (filter == 4) checked
            else !checked && (filter == 0 || item.evidence.any { it.type.ordinal + 1 == filter })
        }
    }
    fun reset() {
        playing = emptyList()
        paused = false
        failure = ""
        progress = null
        report = null
        completed = null
        request = 0
        filter = 0
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        playing = emptyList()
        if (scanning) paused = true
    }
    LaunchedEffect(request, version, blocked, volumes, only) {
        if (request == 0 || only == null) return@LaunchedEffect
        if (blocked) {
            playing = emptyList()
            return@LaunchedEffect
        }
        if (report != null && completed == (request to version)) return@LaunchedEffect
        failure = ""
        report = null
        try {
            report = vm.io {
                vm.db.scanRecordings(volumes, only, beforeTake = {
                    if (paused) snapshotFlow { paused }.first { !it }
                }) { progress = it }
            }
            completed = request to version
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.userMessage()
        }
    }
    LaunchedEffect(playing) {
        if (playing.isEmpty()) return@LaunchedEffect
        try {
            for ((index, item) in playing.withIndex()) {
                current = item
                if (playing.size > 1) listState.scrollToItem(index + 1)
                val clips = vm.io { vm.db.auditContext(item) }
                for (source in clips) playTake(source)
                if (playing.size > 1) delay(450)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            vm.say(e.userMessage())
        } finally {
            current = null
        }
        playing = emptyList()
    }

    if (choosing && chapter != null) {
        TrackSearch("选择质检章节", "章节名或序号", ready, ready.indexOf(chapter),
            { c, q -> c.title.contains(q, true) || c.no == q.toIntOrNull() },
            { it.title }, { choosing = false }) {
            reset()
            selected = it.id
            choosing = false
        }
    }
    editing?.let { item ->
        val data by produceState<Triple<Chapter, Cue, List<Actor>>?>(null, item) {
            value = vm.io {
                val ch = vm.db.chapter(item.chapter.id) ?: return@io null
                val line = vm.db.lines(ch.id).find { it.id == item.line && it.clip == item.clip }
                    ?: return@io null
                Triple(ch, line, vm.db.cast(ch.book))
            }
            if (value == null) {
                editing = null
                vm.say("台词已变化，请重新检测")
            }
        }
        data?.let { (ch, cue, people) -> CueEditor(vm, ch, cue, people) { editing = null } }
    }

    LazyColumn(state = listState, contentPadding = pagePadding,
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Panel {
                Heading(if (scope == 2 && series != null) series.title else book.name, size = 17)
                Chips(options, scope) { if (scope != it) { reset(); scope = it } }
                if (scope == 1 && chapter != null) {
                    OutlinedButton({ choosing = true }, Modifier.fillMaxWidth(), shape = small) {
                        Text(chapter.title, maxLines = 2)
                        Icon(Icons.Rounded.ArrowDropDown, "选择质检章节")
                    }
                }
                val result = report
                if (result == null) {
                    Hint("在本机检查原始人声的静音、音量突变和句尾截断。不改录音，不产生费用。")
                }
                if (failure.isNotEmpty()) Hint(failure, tint = colors.error)
                if (blocked) Hint("播放或制作期间暂停检测和试听。")
                if (scanning) {
                    val p = progress
                    LinearProgressIndicator(progress = {
                        if (p == null) 0f else (p.processed.toFloat() / p.total.coerceAtLeast(1)).coerceIn(0f, 1f)
                    }, modifier = Modifier.fillMaxWidth())
                    if (p != null) Hint((if (scope == 2) "第 ${p.volume} 卷 · " else "") +
                        "第 ${p.chapter} 章 · ${p.processed} / ${p.total} 句")
                    TextButton({ paused = !paused }, enabled = !blocked) {
                        Text(if (paused) "继续检测" else "暂停检测")
                    }
                } else if (result == null) {
                    if (ready.isEmpty() && scope != 2) Hint("本书还没有录音，完成配音后再来检查。")
                    else MainButton("开始检测", Modifier.fillMaxWidth(), !blocked) { request++ }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Heading("已检测 ${result.inspected} 句", Modifier.weight(1f), 17)
                        TextButton({ playing = emptyList(); request++ }, enabled = !blocked) { Text("重新检测") }
                    }
                    Hint(buildList {
                        add(when {
                            result.inspected == 0 -> "没有可检查的录音"
                            result.issues.isEmpty() -> "未发现疑点"
                            else -> "共发现 ${result.issues.size} 句疑点"
                        })
                        if (result.reused > 0) add("复用 ${result.reused} 句")
                        if (result.skipped > 0) add("跳过有意静音或标点 ${result.skipped} 句")
                    }.joinToString(" · "))
                    if (result.unreadable > 0) Hint("${result.unreadable} 句缺失或无法解码，未计入检测结果。", tint = colors.error)
                    if (result.issues.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ChipOptions(listOf("待核对") + AudioConcern.entries.map { it.label } + "已确认", filter) {
                                playing = emptyList()
                                filter = it
                            }
                        }
                        if (rows.size > 1) OutlinedButton({
                            playing = if (playing.isEmpty()) rows else emptyList()
                        }, Modifier.fillMaxWidth(), enabled = !blocked) {
                            Text(if (playing.isEmpty()) "连续试听（${rows.size} 句）" else "停止试听")
                        }
                    }
                    if (rows.isEmpty() && result.issues.isNotEmpty()) Hint("当前筛选下没有其他疑点。")
                }
            }
        }
        items(rows, key = { it.key }) { item ->
            val active = current == item
            Panel(color = if (active) colors.primaryContainer else colors.surface) {
                val prefix = if (scope == 2) "第 ${volumes.indexOf(item.chapter.book) + 1} 卷 · " else ""
                Hint("${prefix}第 ${item.chapter.no} 章 · 第 ${item.line} 句 · ${item.role}", tint = colors.secondary)
                Text(item.text, maxLines = 5)
                for (e in item.evidence) Hint("${e.type.label} · ${e.detail}", tint = colors.primary)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilledTonalButton({ playing = if (active) emptyList() else listOf(item) }, enabled = !blocked) {
                        Text(if (active) "停止试听" else "试听上下文")
                    }
                    TextButton({ playing = emptyList(); editing = item }, enabled = !vm.working && !running) {
                        Text("修订")
                    }
                    TextButton({
                        playing = emptyList()
                        prefs.edit { if (filter == 4) remove(item.key) else putString(item.key, item.stamp) }
                        reviews++
                    }) { Text(if (filter == 4) "撤销确认" else "确认无误") }
                }
            }
        }
    }
}
