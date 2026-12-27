package cn.tingmo.app

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
    var source by rememberSaveable { mutableStateOf("") }
    var preview by rememberSaveable { mutableStateOf("") }
    val task = remember { ArchiveTask() }
    val resolver = vm.app.contentResolver
    val active by vm.app.active.collectAsStateWithLifecycle()
    val idle = active == null && vm.busy.isBlank()
    if (vm.busy == "创建本地备份" || vm.busy == "恢复本地备份") task.Status(vm.busy)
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
                            ArchiveSpec(settings, library, library && audio, settings && keys)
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
            if (h.spec.settings) append("\n阅读、播放、语音和模型设置会被替换。")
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
                        vm.options = vm.io { vm.app.vault.read() }
                        vm.draft = vm.options
                    }
                    vm.go(Screen.Home)
                    vm.say("本地备份已恢复")
                }
        }
    }
    Panel {
        Heading("本地备份与恢复")
        Toggle("书架、正文、插图和听读数据", library) { library = it }
        if (library) Toggle("包含已合成的音频", audio) { audio = it }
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
                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(Date())
                create.launch("听墨备份-$stamp.zip")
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
        Text(if (chapters.isEmpty()) "合成完整章节后可导出音频" else "按章导出音频 · ${chapters.size} 章可选")
    }
    val task = remember { ArchiveTask() }
    var selected by rememberSaveable(book.id) { mutableStateOf(longArrayOf()) }
    var mode by rememberSaveable {
        mutableIntStateOf(vm.app.getSharedPreferences("listen", 0).getInt("pacing", Pacing.NORMAL))
    }
    val selection = remember(selected) { selected.toSet() }
    val picked = remember(chapters, selection) { chapters.filter { it.id in selection } }
    // Activity results can arrive after recomposition or recreation. Keep only the exact
    // request in saved state and resolve it against the live database on return.
    var exportIds by rememberSaveable(book.id) { mutableStateOf(longArrayOf()) }
    var exportMode by rememberSaveable(book.id) { mutableIntStateOf(Pacing.NORMAL) }
    var align by
        rememberSaveable(book.id) {
            mutableStateOf(vm.app.getSharedPreferences("listen", 0).getBoolean("align", true))
        }
    var status by rememberSaveable(book.id) { mutableStateOf("") }
    if (status.isNotEmpty()) Hint(status)
    if (vm.busy == "导出章节音频") task.Status(vm.busy)
    fun save(uri: Uri?) {
        val ids = exportIds.toList()
        val pacing = exportMode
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
                vm.io {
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
                            align,
                            task::update,
                        )
                    } ?: error("无法写入目标文件")
                }
                status = "已导出 ${ids.size} 章"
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
    if (show)
        Modal("按章导出音频", { show = false }) {
            Hint("单章 WAV，多章 ZIP · 48 kHz 单声道")
            Toggle("响度对齐", align) { align = it }
            Heading("句间停顿", size = 15)
            Chips(Pacing.labels, mode) { mode = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Heading("选择章节", Modifier.weight(1f), 16)
                TextButton({ selected = chapters.map { it.id }.toLongArray() }) { Text("全选") }
                TextButton({ selected = longArrayOf() }) { Text("清空") }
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
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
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
                                selected =
                                    (if (it) selection + ch.id else selection - ch.id).toLongArray()
                            }
                            .heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked, null)
                        Text(ch.title, Modifier.weight(1f).padding(horizontal = 8.dp), maxLines = 2)
                        Hint(ch.duration.clock())
                    }
                }
            }
            val mb = picked.sumOf { it.duration } * 96L / (1024 * 1024)
            Hint(
                "已选 ${picked.size} 章 · WAV 约 ${mb.coerceAtLeast(if(picked.isEmpty()) 0 else 1)} MB，不含额外停顿。需要单章大小的临时空间。"
            )
            MainButton(
                if (picked.size <= 1) "导出 WAV" else "导出 ZIP",
                Modifier.fillMaxWidth(),
                idle && picked.isNotEmpty(),
            ) {
                val title = ArchiveAudio.title(book.name)
                exportIds = picked.map { it.id }.toLongArray()
                exportMode = mode
                if (picked.size == 1)
                    wav.launch("$title - ${ArchiveAudio.filename(picked.single())}")
                else zip.launch("$title - ${picked.size} 章.zip")
            }
        }
}
