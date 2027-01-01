package cn.tingmo.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun AudioEditionDialog(vm: Reader, book: Book) {
    var show by rememberSaveable(book.id) { mutableStateOf(false) }
    var whole by rememberSaveable(book.id) { mutableStateOf(false) }
    var skip by rememberSaveable(book.id) { mutableStateOf(vm.data.skipExtras) }
    var format by rememberSaveable(book.id) { mutableStateOf(EditionFormat.M4B) }
    val task = remember { ArchiveTask() }
    val active by vm.app.active.collectAsStateWithLifecycle()
    val label = "导出有声书"
    var signature by rememberSaveable(book.id) { mutableStateOf("") }
    var confirming by rememberSaveable(book.id) { mutableStateOf(false) }
    var exportMask by rememberSaveable(book.id) { mutableIntStateOf(0) }
    val launcher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/zip")
        ) { uri ->
            val selected = signature
            val mask = exportMask
            exportMask = 0
            signature = ""
            if (uri != null && !vm.working && selected.isNotBlank()) {
                show = false
                val series = whole
                val target = format
                vm.run(label) {
                    task.start()
                    val message = vm.io {
                        val mix = vm.app.immersion.exportMix(mask)
                        val live = vm.db.editionVolumes(book.id, series, skip)
                        check(live.signature() == selected) { "卷序或录音已变化，请重新选择" }
                        val prefs = vm.app.getSharedPreferences("listen", 0)
                        vm.app.contentResolver.openOutputStream(uri, "wt")?.use {
                            AudioEdition.export(
                                vm.app,
                                vm.db,
                                live,
                                target,
                                it,
                                prefs.getInt("pacing", Pacing.NORMAL),
                                prefs.getBoolean("align", true),
                                mix,
                                task::update,
                            )
                        } ?: error("无法写入所选文件")
                        mix.result("有声书和字幕已导出")
                    }
                    vm.say(message)
                }
            }
        }
    if (vm.busy == label) task.Status(label)
    OutlinedButton(
        { skip = vm.data.skipExtras; show = true },
        Modifier.fillMaxWidth(),
        enabled = active == null && vm.busy.isBlank(),
    ) {
        Text("导出有声书与字幕")
    }
    if (!show) return
    val series = vm.data.series
    val volumes by
        key(whole, series, vm.data.chapters) {
            produceState<List<EditionVolume>?>(null) {
                value = vm.io { vm.db.editionVolumes(book.id, whole && series != null, skip = false) }
            }
        }
    Modal(label, { show = false }) {
        if (series != null) {
            Chips(listOf("本书", "整个系列"), if (whole) 1 else 0) { whole = it == 1 }
            if (whole) Hint(series.title + " · 按系列顺序分卷保存")
        }
        val raw = volumes.orEmpty()
        val excluded = raw.sumOf { v -> v.chapters.count { it.extraReason.isNotEmpty() } }
        if (excluded > 0) {
            Toggle("跳过非正文（$excluded 章）", skip) { skip = it }
            Hint("仅影响本次导出。默认沿用整书制作范围。")
        }
        val all = remember(raw, skip) {
            raw.map { v -> v.copy(chapters = v.chapters.automaticScope(skip)) }
        }
        val total = all.sumOf { it.chapters.size }
        val ready = all.sumOf { it.chapters.count(Chapter::done) }
        Heading("已配音 $ready / $total 章", size = 16)
        Chips(EditionFormat.entries.map { it.name }, format.ordinal) {
            format = EditionFormat.entries[it]
        }
        Hint(
            when (format) {
                EditionFormat.M4B -> "带章节、作者与封面的有声书。按卷导出，超过 255 章或约 12 小时自动分册。"
                EditionFormat.AAC -> "逐章输出 AAC，使用手机编码器，48 kHz 单声道。"
                EditionFormat.MP3 -> "每章一个 MP3。纯人声优先复用原录音，混音在本机转码。"
            }
        )
        Hint("含逐句 SRT 字幕、章节时间表和书籍资料。")
        if (format != EditionFormat.MP3) {
            val chapters = all.flatMap { it.chapters }
            val wav = (chapters.maxOfOrNull { it.duration } ?: 0L) * 96L
            val temp =
                all.flatMap { it.chapters.audioParts(format) }
                    .maxOfOrNull { part -> part.sumOf { it.duration } } ?: 0L
            Hint("沿用收听时的停顿与响度设置。临时空间约 ${(wav+temp*9)/1048576+1} MB。")
        }
        val allowed = total > 0 && ready == total && all.none { it.chapters.isEmpty() }
        if (!allowed && volumes != null) {
            val empty = all.firstOrNull { it.chapters.isEmpty() }
            val first = all.firstOrNull { v -> v.chapters.any { !it.done } }
            if (empty != null) Hint("《${empty.book.name}》没有可导出的章节，请核对范围。", tint = colors.primary)
            else if (first != null) Hint("尚未配完《${first.book.name}》第 ${first.chapters.first { !it.done }.no} 章等 ${total-ready} 章。", tint = colors.primary)
        }
        MainButton("保存 ZIP", Modifier.fillMaxWidth(), allowed && !vm.working) { confirming = true }
        if (confirming) ExportConsent("导出", vm.app.immersion, cancel = { confirming = false }) { mask ->
            confirming = false
            if (allowed && !vm.working) {
                signature = all.signature()
                exportMask = mask
                val title = if (whole && series != null) series.title else book.name
                launcher.launch(ArchiveAudio.title(title) + " - " + format.name + ".zip")
            } else vm.say("请重新选择导出范围")
        }
    }
}
