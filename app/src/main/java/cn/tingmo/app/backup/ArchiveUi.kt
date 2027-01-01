package cn.tingmo.app

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

internal class ArchiveTask {
    var info by mutableStateOf("")
    val cancel = AtomicBoolean()

    fun start() {
        cancel.set(false)
        info = ""
    }

    fun update(message: String) {
        if (cancel.get()) error("操作已取消，未完成的导出文件不可用")
        info = message
    }
}

@Composable
internal fun ArchiveTask.Status(label: String) {
    var pending by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = {},
        title = { Heading(label) },
        text = {
            Column(verticalArrangement = gap) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Hint(info.ifBlank { "请稍候…" })
            }
        },
        confirmButton = {
            if (label != "恢复本地备份" || info != "正在应用已验证的备份")
                TextButton(
                    {
                        cancel.set(true)
                        pending = true
                    },
                    enabled = !pending,
                ) {
                    Text(if (pending) "正在取消…" else "取消")
                }
        },
    )
}

@Composable
fun ArchivePanel(vm: Reader) {
    var settings by rememberSaveable { mutableStateOf(true) }
    var keys by rememberSaveable { mutableStateOf(true) }
    var library by rememberSaveable { mutableStateOf(true) }
    var audio by rememberSaveable { mutableStateOf(false) }
    var personal by rememberSaveable { mutableStateOf(false) }
    var source by rememberSaveable { mutableStateOf("") }
    var preview by rememberSaveable { mutableStateOf("") }
    val task = remember { ArchiveTask() }
    val resolver = vm.app.contentResolver
    val active by vm.app.active.collectAsStateWithLifecycle()
    val idle = active == null && vm.busy.isBlank()
    if (vm.busy == "创建本地备份" || vm.busy == "恢复本地备份") task.Status(vm.busy)
    var confirmBackup by rememberSaveable { mutableStateOf(false) }
    val create =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/zip")
        ) { uri ->
            if (uri != null) {
                if (vm.working) vm.say("请等当前任务结束后再备份")
                else
                    vm.run("创建本地备份") {
                        task.start()
                        val spec =
                            ArchiveSpec(settings, library, library && audio, settings && keys, personal = library && personal)
                        val secrets = vm.apiSecrets
                        vm.io {
                            resolver.openOutputStream(uri, "wt")?.use { out ->
                                LocalArchive.write(
                                    vm.app,
                                    vm.db,
                                    spec,
                                    out,
                                    secrets,
                                    report = task::update,
                                )
                            } ?: error("无法写入备份文件")
                        }
                        vm.say("已保存本地备份")
                    }
            }
        }
    val open =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                vm.run("查看备份内容") {
                    val header = vm.io {
                        resolver.openInputStream(uri)?.use { LocalArchive.inspect(it) }
                            ?: error("无法打开备份文件")
                    }
                    source = uri.toString()
                    preview = header.encode().toString()
                }
        }
    if (preview.isNotBlank()) {
        val h = ArchiveHeader.parse(JSONObject(preview))
        val whenMade = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(h.stamp))
        val details = buildString {
            append("创建时间  $whenMade\n")
            if (h.spec.library) {
                append("将用备份中的 ${h.books} 本书覆盖整个书架、进度、笔记、角色、台本、文本规则和用量记录。")
                append(if (h.spec.audio) "现有音频会被备份中的音频替换。" else "此备份不含音频。恢复会清空本机所有书籍的音频，之后需要重新合成。")
            }
            if (h.spec.plans) append("\n章节音效编排将被替换。官方资源包需单独安装。")
            if (h.spec.personal) append("\n备份中的个人配乐与音效会替换本机的个人素材库。")
            if (h.spec.settings) append("\n阅读、播放、混音、语音和模型设置会被替换。")
            if (h.spec.keys) append("\n备份中的 API 密钥和对应接口将覆盖本机同项，其他服务保留。")
            else append("\n此备份不含密钥，本机密钥保留。")
            append("\n\n将停止播放。请先备份当前数据，仅恢复本人信任的文件。")
        }
        Confirm("确认覆盖本机数据？", details, "确认恢复", { preview = "" }) {
            preview = ""
            if (vm.working) vm.say("请等当前任务结束后再恢复")
            else
                vm.run("恢复本地备份") {
                    task.start()
                    vm.app.deck?.close()
                    vm.speech.stop()
                    vm.io {
                        resolver.openInputStream(Uri.parse(source))?.use { stream ->
                            LocalArchive.restore(vm.app, vm.db, stream, h, report = task::update)
                        } ?: error("无法打开备份文件")
                    }
                    vm.preferences = ReadingSettings(vm.app)
                    vm.textRevision++
                    if (h.spec.settings) {
                        vm.options = vm.io { vm.app.vault.activeOptions() }
                        vm.draft = vm.options
                    }
                    vm.go(Screen.Home)
                    vm.say("本地备份已恢复")
                }
        }
    }
    fun saveBackup() {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(Date())
        create.launch("听墨备份-$stamp.zip")
    }
    if (confirmBackup) ExportConsent("备份", cancel = { confirmBackup = false }) {
        confirmBackup = false
        saveBackup()
    }
    Panel {
        Heading("本地备份与恢复")
        Toggle("书架、正文、插图和听读数据", library) { library = it }
        if (library) {
            Toggle("包含已合成的音频", audio) { audio = it }
            Toggle("包含我的配乐与音效", personal) { personal = it }
            Hint("保留章节编排。官方资源包需重新安装，个人素材未勾选时可另行导入。")
        }
        Toggle("阅读样式、字体、背景和应用设置", settings) { settings = it }
        if (settings) Toggle("包含已保存的 API 密钥和对应接口", keys) { keys = it }
        if (settings && keys) Hint("换机恢复后无需重填。ZIP 内的密钥为明文，请勿分享。", tint = colors.error)
        else Hint("保存为未加密 ZIP，不含 API 密钥。请妥善保管。")
        if (vm.options != vm.draft) Hint("当前还有未保存的设置，请先保存或撤销。")
        if (active != null) Hint("请等制作任务结束后再备份或恢复。")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MainButton(
                "创建备份",
                Modifier.weight(1f),
                idle && (settings || library) && vm.options == vm.draft,
            ) {
                if (library && (audio || personal)) confirmBackup = true else saveBackup()
            }
            OutlinedButton(
                {
                    open.launch(
                        arrayOf(
                            "application/zip",
                            "application/octet-stream",
                            "application/x-zip-compressed",
                        )
                    )
                },
                Modifier.weight(1f),
                enabled = idle && vm.options == vm.draft,
            ) {
                Text("从文件恢复")
            }
        }
    }
}

@Composable
fun ChapterExport(vm: Reader, book: Book) {
    if (vm.data.chapters.any { it.done }) AudioEditionDialog(vm, book)
    var show by rememberSaveable { mutableStateOf(false) }
    val chapters = remember(vm.data.chapters) { vm.data.chapters.filter { it.done } }
    val active by vm.app.active.collectAsStateWithLifecycle()
    val idle = active == null && vm.busy.isBlank()
    OutlinedButton(
        { show = true },
        Modifier.fillMaxWidth(),
        enabled = idle && chapters.isNotEmpty(),
    ) {
        Text(if (chapters.isEmpty()) "合成完整章节后可导出音频" else "按章导出与分享 · ${chapters.size} 章可选")
    }
    val task = remember { ArchiveTask() }
    var selected by rememberSaveable(book.id) {
        val first = chapters.firstOrNull { it.id == book.chapter } ?: chapters.firstOrNull()
        mutableStateOf(first?.let { longArrayOf(it.id) } ?: longArrayOf())
    }
    var mode by rememberSaveable(book.id) { mutableIntStateOf(0) }
    var mp3 by rememberSaveable(book.id) { mutableStateOf(true) }
    var exportMask by rememberSaveable(book.id) { mutableIntStateOf(0) }
    var confirming by rememberSaveable(book.id) { mutableStateOf("") }
    var exportMp3 by rememberSaveable(book.id) { mutableStateOf(true) }
    var exportAlign by rememberSaveable(book.id) { mutableStateOf(false) }
    val selection = remember(selected) { selected.toSet() }
    val picked = remember(chapters, selection) { chapters.filter { it.id in selection } }
    // Activity results can arrive after recomposition or recreation. Keep only the exact
    // request in saved state and resolve it against the live database on return.
    var exportIds by rememberSaveable(book.id) { mutableStateOf(longArrayOf()) }
    var exportMode by rememberSaveable(book.id) { mutableIntStateOf(Pacing.NORMAL) }
    var align by rememberSaveable(book.id) { mutableStateOf(false) }
    var status by rememberSaveable(book.id) { mutableStateOf("") }
    if (status.isNotEmpty()) Hint(status)
    if (vm.busy == "导出章节音频" || vm.busy == "准备分享") task.Status(vm.busy)
    fun save(uri: Uri?) {
        val ids = exportIds.toList()
        val pacing = exportMode
        val mask = exportMask
        exportMask = 0
        exportIds = longArrayOf()
        if (uri == null) return
        if (vm.working || ids.isEmpty()) {
            status = "导出选择已失效，请重新选择"
            return
        }
        show = false
        vm.run("导出章节音频") {
            task.start()
            status = ""
            try {
                status = vm.io {
                    val mix = vm.app.immersion.exportMix(mask)
                    val live = vm.db.chapters(book.id).associateBy { it.id }
                    val requested = ids.map { id ->
                        checkNotNull(live[id]?.takeIf { it.done }) { "章节状态有变化，请重新选择" }
                    }
                    vm.app.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        ArchiveAudio.export(
                            vm.app,
                            vm.db,
                            requested,
                            pacing,
                            out,
                            exportAlign,
                            exportMp3,
                            mix,
                            task::update,
                        )
                    } ?: error("无法写入目标文件")
                    mix.result("已导出 ${ids.size} 章")
                }
                vm.say(status)
            } catch (e: Exception) {
                status = e.userMessage()
                throw e
            }
        }
    }
    val wav =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) {
            save(it)
        }
    val zip =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/zip")
        ) {
            save(it)
        }
    val music = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/mpeg")) {
        save(it)
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    if (show)
        Modal("导出与分享", { show = false }) {
            Chips(listOf("MP3 · 96 kbps", "WAV · 48 kHz"), if (mp3) 0 else 1) { mp3 = it == 0 }
            ChapterPicker(chapters, selection) { selected = it.toLongArray() }
            var advanced by rememberSaveable { mutableStateOf(false) }
            TextButton({ advanced = !advanced }) {
                Text("声音设置 · " + Pacing.labels[mode] + if (align) " · 响度对齐" else "")
            }
            if (advanced) {
                Toggle("响度对齐", align) { align = it }
                WrappedChips(Pacing.labels, mode) { mode = it }
            }
            val sizes by produceState(emptyMap<Long, CompressionChoice>(), book.id, chapters) {
                value = vm.io { vm.db.compressionChoices(book.id).associateBy { it.chapter.id } }
            }
            val estimate = picked.sumOf { chapter ->
                val choice = sizes[chapter.id]
                when {
                    !mp3 -> chapter.duration * 96L
                    choice == null || align || mode != 0 -> chapter.duration * 12L
                    else -> choice.mp3 + (chapter.duration - choice.wavMs) * 12L
                }
            }
            val type = if (mp3) "MP3" else "WAV"
            val one = picked.singleOrNull()
            if (!mp3) Hint("将现有录音转为 WAV。已删除的原始音质无法还原。")
            if (one != null) Heading("第 ${one.no} 章 · ${one.title}", size = 16)
            Hint(when {
                picked.isEmpty() -> "选择一章可直接分享，多章将打包为 ZIP。"
                one != null -> "约 ${estimate.storageLabel()} · 保留本机录音"
                else -> "已选 ${picked.size} 章 · 约 ${estimate.storageLabel()}\n单章可分享，多章将导出 ZIP。"
            })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (one != null)
                    OutlinedButton({ confirming = "分享" },
                        Modifier.weight(1f).heightIn(min = 48.dp), idle) { Text("分享所选章") }
                MainButton(
                    if (picked.size <= 1) "导出 $type" else "导出 ZIP",
                    Modifier.weight(1f),
                    idle && picked.isNotEmpty(),
                ) { confirming = "导出" }
            }
            if (confirming.isNotEmpty()) {
                ExportConsent(confirming, vm.app.immersion, cancel = { confirming = "" }) { mask ->
                    val share = confirming == "分享"
                    confirming = ""
                    if (!idle || picked.isEmpty() || (share && one == null)) {
                        vm.say("章节状态有变化，请重新选择")
                    } else if (share && one != null) {
                        val format = mp3
                        val pacing = mode
                        val level = align
                        show = false
                        vm.run("准备分享") {
                            task.start()
                            val chooser = vm.io {
                                val live = checkNotNull(vm.db.chapter(one.id)?.takeIf {
                                    it.done && it.book == book.id
                                }) { "章节已变化，请重新选择" }
                                val mix = vm.app.immersion.exportMix(mask)
                                shareChapter(vm.app, vm.db, live, format, pacing, level, mix, task::update)
                            }
                            context.startActivity(chooser)
                        }
                    } else {
                        val title = ArchiveAudio.title(book.name).take(20)
                        exportIds = picked.map { it.id }.toLongArray()
                        exportMode = mode
                        exportMp3 = mp3
                        exportAlign = align
                        exportMask = mask
                        if (one != null)
                            (if (mp3) music else wav).launch("$title - ${ArchiveAudio.filename(one, mp3)}")
                        else zip.launch("$title - ${picked.size} 章.zip")
                    }
                }
            }
        }
}

@Composable
internal fun ChapterPicker(chapters: List<Chapter>, selection: Set<Long>, choose: (Set<Long>) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Heading("选择章节", Modifier.weight(1f), 16)
        TextButton({ choose(chapters.map { it.id }.toSet()) }) { Text("全选") }
        TextButton({ choose(emptySet()) }) { Text("取消全选") }
    }
    var query by rememberSaveable { mutableStateOf("") }
    if (chapters.size > 8)
        OutlinedTextField(
            query,
            { query = it },
            Modifier.fillMaxWidth(),
            label = { Text("查找章名或章号") },
            singleLine = true,
        )
    val state = rememberLazyListState(chapters.indexOfFirst { it.id in selection }.coerceAtLeast(0))
    LaunchedEffect(query) { if (query.isNotBlank()) state.scrollToItem(0) }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 192.dp), state = state) {
        items(
            chapters.filter {
                query.isBlank() ||
                    it.title.contains(query, true) ||
                    it.no.toString() == query
            },
            key = { it.id },
        ) { ch ->
            val checked = ch.id in selection
            Row(
                Modifier.fillMaxWidth()
                    .toggleable(checked, role = Role.Checkbox) {
                        choose(if (it) selection + ch.id else selection - ch.id)
                    }
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked, null)
                Text("${ch.no} · ${ch.title}", Modifier.weight(1f).padding(horizontal = 8.dp),
                    maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Hint(ch.duration.clock())
            }
        }
    }
}
