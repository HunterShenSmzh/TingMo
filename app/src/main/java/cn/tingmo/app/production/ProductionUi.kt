package cn.tingmo.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun EngineChapter(vm: Reader, ch: Chapter, primary: Boolean = ch.ready == 0) {
    val http = remember { EngineStore(vm.app).load().http }
    val label = if (http) "用自选引擎朗读本章" else "用系统语音朗读本章"
    // This button explicitly names the system or HTTP engine. A saved AI plan must not reroute it.
    val read = chapterNarration(vm, ch, usePlan = false)
    if (primary) MainButton(label, Modifier.fillMaxWidth(), !vm.working, click = read)
    else
        FilledTonalButton(read, Modifier.fillMaxWidth(), enabled = !vm.working) {
            Text(label)
        }
}

internal fun List<Chapter>.firstNarration(reading: Long): Chapter? =
    firstOrNull { it.id == reading && it.chars > 0 } ?: firstOrNull { it.chars > 0 }

@Composable
internal fun chapterNarration(
    vm: Reader,
    ch: Chapter,
    fromBook: Book? = null,
    usePlan: Boolean = true,
): () -> Unit {
    var text by remember(ch.id) { mutableStateOf<Filtered?>(null) }
    var continuous by remember(ch.id) { mutableStateOf(false) }
    if (continuous) {
        ContinuousDialog(vm, ch.book, { skip ->
            text = null
            val first = if (fromBook == null) ch
                else vm.data.chapters.automaticScope(skip).firstNarration(fromBook.reading)
            if (first != null) vm.autoListen(first)
            else vm.say("本书没有可自动收听的章节，可在目录中手动选章。")
        }) { continuous = false }
    } else text?.let {
        EngineDialog(vm, it, ch.id, ch.title, continuous = { continuous = true }) { text = null }
    }
    return {
        vm.run("读取正文") {
            if (usePlan && vm.io { vm.app.plans.read(ch.book).enabled }) {
                vm.autoListen(ch)
                return@run
            }
            val words = vm.io {
                vm.db
                    .filters(ch.book)
                    .transform(vm.db.withoutNotes(ch.id, vm.db.body(ch.id)), VOICE)
            }
            require(words.text.isNotBlank()) { "本章没有可朗读文字" }
            text = words
        }
    }
}

@Composable
internal fun ProductionPanel(vm: Reader) {
    var engine by remember { mutableStateOf(false) }
    var setup by remember { mutableStateOf(false) }
    val cfg = vm.production
    Panel {
        Heading("制作与朗读")
        Hint(
            (if (cfg.solo) "单音色" else "多角色") +
                "  ·  " +
                (if (cfg.cap > 0) "每批上限 ${cfg.cap.yuan()}" else "未设置预算") +
                (if (cfg.ahead > 0) "  ·  预制后 ${cfg.ahead} 章" else "")
        )
        MainButton("制作模式、费用和预制", Modifier.fillMaxWidth()) { setup = true }
        OutlinedButton({ engine = true }, Modifier.fillMaxWidth()) { Text("系统朗读与 HTTP 引擎") }
        TextButton({ vm.showJobs = true }) { Text("管理制作队列") }
        ProductionGuide(vm)
    }
    if (engine) EngineSettings(vm) { engine = false }
    if (setup)
        Modal("制作设置", { setup = false }) {
            var solo by remember { mutableStateOf(cfg.solo) }
            val usesHub = vm.draft.externalVoice
            var voice by remember {
                mutableStateOf(cfg.voice.takeUnless { it == "@hub" }.orEmpty())
            }
            var cap by remember { mutableStateOf(if (cfg.cap > 0) cfg.cap.toString() else "") }
            var ahead by remember { mutableIntStateOf(cfg.ahead) }
            Chips(listOf("多角色", "单音色"), if (solo) 1 else 0) { solo = it == 1 }
            if (solo) {
                Hint("本地分句，全文翻译需调用文字模型。保留角色台本和音色，已制作章节需重置后再切换。")
                if (usesHub) Hint("使用「选声」中的 ${vm.draft.engineName} 旁白音色。")
                else {
                    OutlinedTextField(
                        voice,
                        { voice = it.trim().take(160) },
                        label = { Text("MOSS 音色 ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val list =
                        vm.data.voices.filter {
                            it.available &&
                                (voice.isBlank() || it.id == voice || it.name.contains(voice, true))
                        }
                    if (list.isNotEmpty())
                        LazyColumn(Modifier.heightIn(max = 175.dp)) {
                            items(list) { v ->
                                TextButton({ voice = v.id }) { Text(v.name + " · " + v.detail) }
                            }
                        }
                }
            }
            Heading("单批费用上限", size = 16)
            OutlinedTextField(
                cap,
                { cap = it.take(10) },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("人民币元 · 留空不限制") },
            )
            Hint(
                if (vm.draft.usesFish)
                    "Fish 按 UTF-8 字节计费，付费模型需填写美元折算汇率。"
                else if (vm.draft.usesCustom || vm.draft.textApi != TextApi.DEEPSEEK)
                    "请填写接口单价，免费填 0。试听不计入预算。"
                else if (usesHub) "AudioCppHub 本地计数，预算仅用于 DeepSeek。"
                else "按最高费率预留，按请求时段结算。含批内设计样音，不含手工试听和其他引擎。"
            )
            Heading("自动预制", size = 16)
            Chips(listOf("关闭", "1 章", "2 章", "3 章", "4 章", "5 章"), ahead) { ahead = it }
            Hint("需设费用上限。制作单章时一并确认后续未完成章节，阅读和播放缓存不触发预制。")
            val price = if (cap.isBlank()) 0.0 else cap.toDoubleOrNull()
            val ok =
                price != null &&
                    price in 0.0..10000.0 &&
                    (ahead == 0 || price > 0) &&
                    (!solo || usesHub || voice.isNotBlank())
            MainButton("保存制作设置", Modifier.fillMaxWidth(), ok && !vm.working) {
                vm.production =
                    Production(ahead, price!!, if (solo) voice.ifBlank { "@hub" } else "").also {
                        it.save(vm.app)
                    }
                setup = false
            }
        }
}

internal val Chapter.jobFailure: String?
    get() =
        error
            .takeIf {
                it.isNotBlank() &&
                    it != "用户暂停" &&
                    !it.startsWith("队列暂停") &&
                    !it.startsWith("上次任务中断")
            }
            ?.removePrefix("第 $no 章 · ")

@Composable
internal fun JobsDialog(vm: Reader) {
    val revision by vm.db.changes.collectAsState()
    val progress by vm.app.active.collectAsState()
    val groups by
        produceState<List<Waiting>?>(null, revision) {
            value = vm.io { vm.db.jobGroups() }
        }
    var chosen by remember { mutableStateOf<Waiting?>(null) }
    val queues = groups.orEmpty()
    val wait =
        queues.firstOrNull { progress?.ch in it.ids && progress?.queueMode == it.mode }
            ?: queues.firstOrNull {
                it.book == chosen?.book && it.mode == chosen?.mode && it.cue == chosen?.cue
            }
            ?: queues.firstOrNull { it.book == vm.route.book }
            ?: queues.firstOrNull()
    Modal("制作队列", { vm.showJobs = false }) {
        progress?.let { p ->
            Hint(p.name + " · " + p.label)
            MainButton("暂停并保留进度", Modifier.fillMaxWidth()) { vm.pause() }
        }
        ProductionGuide(vm)
        if (progress?.let { it.revoiceBook > 0 || it.pageFirst > 0 || it.onlyCue > 0 } == true)
            return@Modal
        if (groups == null) return@Modal
        if (wait == null) {
            Hint("没有待制作章节")
            return@Modal
        }
        fun title(group: Waiting): String {
            val book = vm.data.books.firstOrNull { it.id == group.book }?.name ?: "书籍"
            val mode =
                when {
                    group.cue > 0 -> "第 ${group.cue} 句"
                    group.mode == 1 -> "台本与译稿"
                    group.mode == REVIEWED_AUDIO -> "按校对稿配音"
                    group.mode == DIRECT_TEXT -> "原文直读"
                    else -> "合成音频"
                }
            return "$book · $mode · ${group.ids.size} 章"
        }
        Heading(title(wait), size = 16)
        if (queues.size > 1 && progress == null) {
            var open by remember { mutableStateOf(false) }
            Box {
                TextButton({ open = true }) { Text("切换待办（${queues.size} 组）") }
                DropdownMenu(open, { open = false }) {
                    queues.forEach { group ->
                        DropdownMenuItem(
                            { Text(title(group)) },
                            {
                                chosen = group
                                open = false
                            },
                        )
                    }
                }
            }
        }
        val items by
            key(wait) {
                produceState<List<Chapter>?>(null, revision) {
                    value = vm.io {
                        val all = vm.db.chapters(wait.book).associateBy(Chapter::id)
                        wait.ids.mapNotNull { all[it] }
                    }
                }
            }
        val ordered = items ?: return@Modal
        val failed = ordered.filter { it.jobFailure != null }
        if (failed.isNotEmpty()) {
            val status = if (wait.mode == 1) "分析失败" else "制作失败"
            Hint("${failed.size} 章$status · 已保留进度", tint = colors.error)
        }
        fun change(ids: List<Long>) {
            vm.run("更新队列") { vm.io { vm.db.reorderJobs(ids, wait) } }
        }
        OrderList(ordered, progress == null, ::change)
        if (progress == null) {
            fun resume(targets: List<Chapter>) {
                vm.showJobs = false
                vm.prepare(targets, wait.mode, only = wait.cue, expand = false)
            }
            val retryOnly = wait.mode == 1 && failed.isNotEmpty() && failed.size == ordered.size
            val retry = "重试失败的 ${failed.size} 章"
            MainButton(if (retryOnly) retry else "继续制作", Modifier.fillMaxWidth(), !vm.working) {
                resume(ordered)
            }
            if (wait.mode == 1 && failed.isNotEmpty() && !retryOnly) {
                TextButton({ resume(failed) }, enabled = !vm.working) { Text("只$retry") }
            }
            TextButton({ change(emptyList()) }, enabled = !vm.working) { Text("清空本组待办，保留已完成内容") }
        } else Hint("暂停后可调整顺序或移出章节。")
    }
}

@Composable
private fun OrderList(
    chapters: List<Chapter>,
    enabled: Boolean,
    onChange: (List<Long>) -> Unit,
    play: ((Chapter) -> Unit)? = null,
) {
    val ids = chapters.map { it.id }
    LazyColumn(Modifier.heightIn(max = 300.dp)) {
        itemsIndexed(chapters, key = { _, it -> it.id }) { i, ch ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (play == null && ch.jobFailure != null) "第 ${ch.no} 章 · ${ch.title}"
                    else ch.title,
                    Modifier.weight(1f).clickable(enabled = play != null) { play?.invoke(ch) },
                    maxLines = 2,
                )
                if (enabled) {
                    fun shift(to: Int) {
                        onChange(ids.toMutableList().apply { add(to, removeAt(i)) })
                    }
                    TextButton(
                        { shift(i - 1) },
                        enabled = i > 0,
                        contentPadding = PaddingValues(2.dp),
                    ) {
                        Text("上移")
                    }
                    TextButton(
                        { shift(i + 1) },
                        enabled = i < ids.lastIndex,
                        contentPadding = PaddingValues(2.dp),
                    ) {
                        Text("下移")
                    }
                    TextButton({ onChange(ids - ch.id) }, contentPadding = PaddingValues(2.dp)) {
                        Text("移出")
                    }
                }
            }
            if (play == null)
                ch.jobFailure?.let { detail ->
                    Hint(detail, Modifier.padding(bottom = 6.dp), tint = colors.error)
                    if (ch.ready > 0) Hint("已保存 ${ch.ready}/${ch.total} 句，继续时复用有效缓存。")
                }
        }
    }
}

@Composable
internal fun PlayQueue(vm: Reader, book: Long, close: () -> Unit) {
    val version by vm.db.changes.collectAsState()
    val data by
        produceState<Pair<List<Chapter>, List<Long>>?>(null, version, book) {
            value = vm.io { vm.db.chapters(book).filter { it.done } to vm.db.playlist(book) }
        }
    Modal("播放队列", close) {
        val (ready, ids) = data ?: return@Modal
        val all = ready.associateBy { it.id }
        val ordered = ids.mapNotNull { all[it] }
        fun save(q: List<Long>) {
            vm.run("更新播放队列") { vm.io { vm.db.playlist(book, q) } }
        }
        Hint("每本书独立保存。点队列中的章节开始播放，最后一章播完停止。清空后恢复按目录连播。")
        if (ordered.isNotEmpty()) {
            OrderList(ordered, !vm.working, ::save) {
                close()
                vm.play(it.id, 1)
            }
            TextButton({ save(emptyList()) }) { Text("清空队列") }
        }
        if (ready.isEmpty()) Hint("还没有完整音频。")
        else {
            TextButton({ save(ready.map { it.id }) }) { Text("按目录加入全部已完成章节") }
            val added = ids.toSet()
            LazyColumn(Modifier.heightIn(max = 205.dp)) {
                items(ready.filterNot { it.id in added }) { c ->
                    TextButton({ save(ordered.map { it.id } + c.id) }, enabled = !vm.working) {
                        Text("＋  " + c.title)
                    }
                }
            }
        }
    }
}
