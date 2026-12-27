package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Segment
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import java.io.File

data class ReadingSelection(
    val ch: Long,
    val offset: Int,
    val text: String,
    val source: IntArray? = null,
)

internal fun selectedCue(body: String, lines: List<Cue>, at: Int, count: Int): Cue? {
    val starts = cuePositions(body, lines)
    return lines.indices
        .firstOrNull { i ->
            val from = starts[i]
            from < at + count &&
                from + lines[i].text.length > at &&
                body.startsWith(lines[i].text, from)
        }
        ?.let { lines[it] }
}

@Composable
internal fun SelectionTools(vm: Reader, selection: ReadingSelection) {
    fun close() {
        vm.selectedPassage = null
    }
    var edit by remember(selection) { mutableStateOf(false) }
    var rules by remember(selection) { mutableStateOf(false) }
    val result by
        produceState<Pair<Chapter, Cue?>?>(null, selection, vm.textRevision) {
            value = vm.io {
                val ch = vm.db.chapter(selection.ch) ?: return@io null
                ch to
                    selectedCue(
                        vm.db.body(ch.id),
                        vm.db.lines(ch.id),
                        selection.offset,
                        selection.text.length,
                    )
            }
        }
    Modal("选中文字", ::close) {
        Hint(selection.text, limit = 4)
        var speaking by remember { mutableStateOf(false) }
        MainButton("朗读选中文字", Modifier.fillMaxWidth()) { speaking = true }
        if (speaking) {
            val words =
                remember(selection) {
                    Filtered(
                        selection.text,
                        selection.source
                            ?: IntArray(selection.text.length + 1) { selection.offset + it },
                    )
                }
            EngineDialog(vm, words, selection.ch, "朗读选区", onStart = ::close) { speaking = false }
        }
        val c = result?.first ?: return@Modal
        val l = result?.second
        if (l != null) {
            Heading("第 ${l.id} 句  ·  ${l.role}", size = 16)
            Hint(l.text, limit = 4)
            if (l.clip.isNotEmpty())
                MainButton("从这句开始播放", Modifier.fillMaxWidth()) {
                    close()
                    vm.play(c.id, l.id)
                }
            MainButton("修改说话人、读音与停顿", Modifier.fillMaxWidth()) { edit = true }
            if (c.total == c.marked)
                TextButton({
                    close()
                    vm.prepare(listOf(c), only = l.id)
                }) {
                    Text(if (l.clip.isBlank()) "只合成这一句" else "只重新合成这一句")
                }
        }
        if (c.total == 0 || c.marked < c.total) {
            Hint("完成本章台本后可以逐句配音和修订。")
            MainButton("拆分本章台本", Modifier.fillMaxWidth()) {
                close()
                vm.prepare(listOf(c), 1)
            }
        }
        TextButton({ rules = true }) { Text("用选文创建净化规则") }
        if (edit && l != null) CueEditor(vm, c, l, close = ::close)
        if (rules)
            RuleEditor(
                vm,
                c.book,
                TextRule(c.book, selection.text.take(160), "", DISPLAY + VOICE + ANALYSIS),
                selection.text.take(500),
            ) {
                rules = false
            }
    }
}

@Composable
internal fun ExtraShelfActions(vm: Reader) {
    var rules by remember { mutableStateOf(false) }
    TextButton({ rules = true }) { Text("全局净化规则") }
    if (rules) RuleList(vm, 0) { rules = false }
}

@Composable
internal fun BookTools(vm: Reader, book: Book) {
    var opened by remember { mutableStateOf("") }
    BookOption("本书与全局净化规则", Icons.Rounded.AutoFixHigh) { opened = "rules" }
    if (book.format.startsWith("TXT") || book.format.startsWith("粘贴"))
        BookOption("重新分章与编码纠正", Icons.AutoMirrored.Rounded.Segment) { opened = "chapters" }
    if (opened == "rules") RuleList(vm, book.id) { opened = "" }
    if (opened == "chapters") Rechapter(vm, book) { opened = "" }
}

@Composable
private fun Rechapter(vm: Reader, book: Book, close: () -> Unit) {
    var pattern by remember { mutableStateOf("") }
    val encodings = listOf("自动", "UTF-8", "GB18030", "Big5", "UTF-16LE", "UTF-16BE", "Shift_JIS")
    var encoding by remember { mutableIntStateOf(0) }
    var preview by remember(pattern, encoding) { mutableStateOf("") }
    var error by remember(pattern, encoding) { mutableStateOf("") }
    fun parse(save: Boolean) {
        val p = pattern
        val enc = encoding
        vm.run("正在分章") {
            try {
                val result = vm.io {
                    val tmp = File.createTempFile("refine", ".txt", vm.app.cacheDir)
                    try {
                        val m = vm.db.refine(book, tmp, encodings[enc], p)
                        if (save) vm.db.add(m) to ""
                        else {
                            var count = 0
                            val titles = mutableListOf<String>()
                            var start = ""
                            m.forEachPart {
                                if (count == 0) start = it.body.take(140)
                                if (count < 6) titles.add("${it.name}  ·  ${it.body.length} 字")
                                count++
                            }
                            0L to ("共 $count 章\n" + titles.joinToString("\n") + "\n\n" + start)
                        }
                    } finally {
                        tmp.delete()
                    }
                }
                if (save) {
                    close()
                    if (result.first == book.id) vm.say("目录和正文未改变，已保留原书")
                    else vm.go(Screen.Book, result.first)
                } else if (p == pattern && enc == encoding) preview = result.second
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.userMessage()
            }
        }
    }
    Modal("重新分章", close) {
        Hint("保留原书、台本和音频。分章结果不同会另存一份，已有相同版本时直接打开。")
        if (book.format.startsWith("TXT")) Chips(encodings, encoding) { encoding = it }
        OutlinedTextField(
            pattern,
            { pattern = it.take(160) },
            Modifier.fillMaxWidth(),
            label = { Text("章节标题正则 · 留空自动识别") },
        )
        Hint("按整行匹配，忽略行首尾空白。")
        val presets =
            listOf(
                "",
                """第[零一二三四五六七八九十百千万两〇0-9]+[章回卷节].*""",
                """\d{1,6}[.、\s].*""",
                """#{1,6}\s+.+""",
            )
        Chips(listOf("自动", "第几章", "数字标题", "Markdown"), presets.indexOf(pattern)) {
            pattern = presets[it]
        }
        MainButton(if (vm.working) "处理中" else "预览目录", Modifier.fillMaxWidth(), !vm.working) {
            parse(false)
        }
        if (error.isNotBlank()) Hint(error, tint = colors.error)
        if (preview.isNotEmpty()) {
            Text(preview)
            MainButton("保存并打开", Modifier.fillMaxWidth(), !vm.working) { parse(true) }
        }
    }
}

@Composable
private fun RuleList(vm: Reader, book: Long, close: () -> Unit) {
    val rules by
        produceState(emptyList<TextRule>(), book, vm.textRevision) {
            value = vm.io { vm.db.filters(book) }
        }
    var editing by remember { mutableStateOf<TextRule?>(null) }
    var sample by remember { mutableStateOf("") }
    LaunchedEffect(book) {
        if (book != 0L)
            sample = vm.io {
                vm.db.chapters(book).firstOrNull()?.let { vm.db.body(it.id).take(500) }.orEmpty()
            }
    }
    Modal("文本净化", close) {
        Hint("按列表顺序先全局、再本书。显示即时更新。已有台本和音频保留，重做或新制作时才会应用对应规则。")
        MainButton("新建规则", Modifier.fillMaxWidth()) {
            editing = TextRule(book, "", "", DISPLAY + ANALYSIS + VOICE)
        }
        rules.forEach { r ->
            TextButton({ editing = r }) {
                Text(
                    (if (r.flags and DISABLED != 0) "停用  " else "") +
                        (if (r.book == 0L) "全局" else "本书") +
                        "  ·  " +
                        r.pattern +
                        " → " +
                        r.replacement.ifEmpty { "移除" }
                )
            }
        }
    }
    editing?.let { RuleEditor(vm, book, it, sample) { editing = null } }
}

@Composable
private fun RuleEditor(
    vm: Reader,
    book: Long,
    initial: TextRule,
    example: String,
    close: () -> Unit,
) {
    var rule by remember { mutableStateOf(initial) }
    var sample by remember { mutableStateOf(example) }
    var remove by remember { mutableStateOf(false) }
    val preview by
        produceState<Result<String>?>(null, rule, sample) {
            val r = rule
            val t = sample
            value = null
            if (r.pattern.isNotEmpty()) {
                kotlinx.coroutines.delay(160)
                value = vm.io {
                    runCatching {
                        r.matcher
                        listOf(r.copy(flags = r.flags or DISPLAY and DISABLED.inv()))
                            .clean(t, DISPLAY)
                    }
                }
            }
        }
    Modal("编辑规则", close) {
        if (book != 0L)
            Chips(listOf("仅本书", "全局"), if (rule.book == 0L) 1 else 0) {
                rule = rule.copy(book = if (it == 1) 0 else book)
            }
        OutlinedTextField(
            rule.pattern,
            { rule = rule.copy(pattern = it.take(160)) },
            Modifier.fillMaxWidth(),
            label = { Text("匹配内容") },
        )
        OutlinedTextField(
            rule.replacement,
            { rule = rule.copy(replacement = it.take(160)) },
            Modifier.fillMaxWidth(),
            label = { Text("替换为 · 留空删除") },
        )
        fun toggle(bit: Int) {
            rule = rule.copy(flags = rule.flags xor bit)
        }
        Toggle("正则表达式", rule.flags and REGEX != 0) { toggle(REGEX) }
        if (rule.flags and REGEX != 0) Hint("可使用 $1 至 $9 引用捕获组。语音净化按句处理，手工朗读稿优先。")
        Row {
            listOf(TITLE to "标题", DISPLAY to "显示", ANALYSIS to "台本", VOICE to "语音").forEach {
                (bit, name) ->
                FilterChip(
                    rule.flags and bit != 0,
                    { toggle(bit) },
                    { Text(name) },
                    Modifier.weight(1f),
                )
            }
        }
        Toggle("启用", rule.flags and DISABLED == 0) { toggle(DISABLED) }
        OutlinedTextField(
            sample,
            { sample = it.take(500) },
            Modifier.fillMaxWidth(),
            maxLines = 3,
            label = { Text("试验文本") },
        )
        preview?.let { result ->
            if (result.isSuccess) Hint("预览  " + result.getOrThrow().ifEmpty { "（空）" }, limit = 6)
            else Hint(result.exceptionOrNull()?.message.orEmpty(), tint = colors.error)
        }
        MainButton("保存规则", Modifier.fillMaxWidth(), preview?.isSuccess == true && !vm.working) {
            val r = rule
            vm.change(book, { vm.db.saveRule(r) }, close)
        }
        if (initial.id > 0) TextButton({ remove = true }) { Text("删除规则") }
    }
    if (remove)
        Confirm("删除规则", initial.pattern, "删除", { remove = false }) {
            vm.change(
                book,
                {
                    vm.db.writableDatabase.delete(
                        "text_rules",
                        "id=?",
                        arrayOf(initial.id.toString()),
                    )
                    vm.db.changed()
                },
                close,
            )
        }
}
