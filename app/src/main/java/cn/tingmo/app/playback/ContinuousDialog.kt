package cn.tingmo.app

import android.content.Intent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ListenSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleableSwitch(checked, onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f).padding(end = 8.dp))
        Switch(checked, null)
    }
}

private fun Modifier.toggleableSwitch(checked: Boolean, change: (Boolean) -> Unit) =
    this.then(Modifier.toggleable(checked, role = Role.Switch, onValueChange = change))
        .heightIn(min = 48.dp)

@Composable
internal fun ChapterScopeSwitch(
    chapters: List<Chapter>,
    series: Boolean,
    skip: Boolean,
    change: (Boolean) -> Unit,
) {
    val extras = chapters.filter { it.extraReason.isNotEmpty() }
    var details by remember { mutableStateOf(false) }
    Column {
        ListenSwitch("自动跳过非正文", skip, change)
        val scope = if (series) "本系列" else "本书"
        val note = when {
            !skip -> "按完整目录制作与连播"
            extras.isEmpty() -> "本地识别，本卷未跳过章节"
            else -> "本卷跳过 ${extras.size} 章 · 查看"
        }
        if (skip && extras.isNotEmpty()) {
            TextButton(onClick = { details = true }) { Text("$scope · $note") }
        } else Hint("$scope · $note")
    }
    if (details) Modal("跳过的章节", { details = false }) {
        Hint("仅根据本地书籍信息判断。原文和录音保留，手动选章与自选队列照常生效。")
        extras.forEach { ch ->
            Text("第 ${ch.no} 章 · ${ch.title}")
            if (ch.extraReason != ch.title) Hint(ch.extraReason)
        }
    }
}

private data class ListenSetup(
    val plan: ListeningPlan,
    val series: String?,
    val skip: Boolean,
    val chapters: List<Chapter>,
)

/** Stop speculative requests before changing the chapter set, even from another volume. */
internal suspend fun Reader.saveListeningScope(book: Long, skip: Boolean?, update: () -> Unit = {}) {
    val playing = app.listening.value?.book?.id
    val affected = playing == book || (playing != null && io {
        db.seriesId(book)?.let { it == db.seriesId(playing) } == true
    })
    val deck = app.deck?.takeIf { affected }
    deck?.stopForSettings()
    try {
        io {
            if (skip != null) db.setSkipExtras(book, skip)
            update()
        }
    } finally {
        deck?.settingsChanged()
    }
}

@Composable
internal fun ContinuousDialog(
    vm: Reader,
    book: Long,
    start: ((Boolean) -> Unit)? = null,
    close: () -> Unit,
) {
    val initial by produceState<ListenSetup?>(null, book) {
        value = vm.io {
            ListenSetup(vm.app.plans.read(book), vm.db.seriesFor(book)?.title,
                vm.db.skipExtras(book), vm.db.chapters(book))
        }
    }
    val (saved, series, originalSkip, chapters) = initial ?: return
    var skip by remember(book) { mutableStateOf(originalSkip) }
    var plan by remember(book) { mutableStateOf(saved) }
    var amount by remember(book) { mutableStateOf(saved.cap.takeIf { it > 0 }?.toString().orEmpty()) }
    var reset by remember { mutableStateOf(false) }
    val cap = if (amount.isBlank()) 0.0 else amount.toDoubleOrNull()
    SeriesForm("连续收听", close, save = {
        val startNow = start != null && plan.enabled
        val updated = plan.copy(cap = cap ?: saved.cap)
        val changed = reset || updated != saved
        MainButton(
            when {
                !plan.enabled || !changed && !startNow -> "保存"
                else -> {
                    val scope = if (plan.across) "全系列" else "本书"
                    val budget = if (cap == 0.0) "不限额" else "限额"
                    val action = if (startNow) "开启并收听" else "开启自动合成"
                    "$scope$budget · $action"
                }
            },
            Modifier.fillMaxWidth(),
            !plan.enabled || cap != null && cap in 0.0..10000.0,
        ) {
            vm.run("保存连续收听设置") {
                if (changed || skip != originalSkip) {
                    vm.saveListeningScope(book, skip.takeIf { it != originalSkip }) {
                        if (changed) vm.app.plans.save(book, updated, reset)
                    }
                }
                close()
                if (startNow) start?.invoke(skip)
            }
        }
    }) {
        ListenSwitch("自动播放下一章", plan.advance) {
            plan = plan.copy(advance = it, generate = it && plan.generate)
        }
        if (series != null && plan.advance) {
            ListenSwitch("系列连续播放", plan.volumes) {
                plan = plan.copy(volumes = it, series = it && plan.series)
            }
        }
        ChapterScopeSwitch(chapters, series != null, skip) { skip = it }
        HorizontalDivider()
        ListenSwitch("自动合成后续章节", plan.generate) {
            plan = plan.copy(generate = it, advance = plan.advance || it, series = it && plan.series)
        }
        if (plan.enabled) {
            if (series != null && plan.volumes) {
                ListenSwitch("允许全系列自动合成", plan.series) { plan = plan.copy(series = it) }
            }
            Hint(if (plan.across) "授权范围 · $series" else "授权范围 · 仅本书", tint = colors.primary)
            Heading("提前合成", size = 15)
            WrappedChips(listOf("1 章", "2 章", "3 章", "4 章", "5 章", "全部剩余"), plan.ahead - 1) {
                plan = plan.copy(ahead = it + 1)
            }
            OutlinedTextField(
                amount, { amount = it.take(10) }, Modifier.fillMaxWidth(),
                label = { Text("累计上限（元，留空不限）") },
                placeholder = { Text("留空不限制") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                isError = cap == null || cap !in 0.0..10000.0,
            )
            if (saved.spent > 0.0)
                ListenSwitch("重置已计入的 ${saved.spent.yuan()}", reset) { reset = it }
            Hint("沿用校对和选声，自动补齐台本、音色与录音。正文发给所选服务，按用量计费，无需逐章确认。暂停或达到上限后停止追加。")
        } else Hint("只播放已有或正在制作的录音。开启自动合成后，可在没有缓存时继续听。")
    }
}

internal fun Reader.resumeListening(book: Book) {
    if (app.listening.value?.let { it.ch.id == book.chapter && it.sampleEnd == 0 } == true) {
        play(book.chapter)
        return
    }
    run("读取收听进度") {
        val (ch, cached, enabled) = io {
            val chapter = db.chapter(book.chapter)?.takeIf { it.book == book.id }
                ?: error("收听章节已移除")
            Triple(chapter, db.playableCue(book.chapter, book.line), app.plans.read(book.id).enabled)
        }
        when {
            cached -> play(ch.id)
            enabled -> autoListen(ch, book.line, book.offset)
            else -> {
                if (route.page != Screen.Book) go(Screen.Book, book.id)
                say("第 ${ch.no} 章第 ${book.line} 句尚未缓存，进度已保留。可在制作有声书中补配。")
            }
        }
    }
}

internal fun Reader.autoListen(ch: Chapter, first: Int = 1, offset: Long = 0) {
    speech.pause()
    follow = true
    app.startService(
        Intent(app, ListenService::class.java).setAction("listen")
            .putExtra("ch", ch.id).putExtra("line", first).putExtra("autoStart", true)
            .putExtra("offset", offset)
    )
    go(Screen.Play)
}

@Composable
internal fun NextAudio(vm: Reader, s: Listening, open: () -> Unit) {
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val active by vm.app.active.collectAsStateWithLifecycle()
    val message by vm.app.buffering.collectAsStateWithLifecycle()
    val info by produceState("连续收听", s.ch.id, revision, s.speed) {
        value = vm.io {
            val plan = vm.app.plans.read(s.book.id)
            val path = vm.db.following(s.ch, plan)
            val ready = path.list.takeWhile { it.done }
            when {
                !plan.advance -> "播完本章停"
                path.custom -> if (ready.isEmpty()) "队列末章" else "队列后续 ${ready.size} 章"
                ready.isNotEmpty() -> {
                    val minutes = (ready.sumOf { it.duration } / 60000.0 / s.speed).toLong()
                    val prefix = if (path.nextVolume) "下卷" else "已存"
                    val duration = if (minutes == 0L) "<1" else "$minutes"
                    "$prefix ${ready.size} 章 · $duration 分钟"
                }
                path.list.isEmpty() -> "最后一章"
                path.list.first().makingAudio -> "下章制作中"
                path.nextVolume -> "下一卷首章未缓存"
                plan.enabled -> if (plan.ahead == ALL_AHEAD) "预合成全部" else "预合成 ${plan.ahead} 章"
                else -> "下章未缓存"
            }
        }
    }
    val task = active?.takeIf { it.automatic }
    val status = when {
        message.isNotEmpty() -> message
        task != null -> task.label
        else -> info
    }
    Row(Modifier.clickable(role = Role.Button, onClickLabel = "连续收听", onClick = open)
        .heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
        Hint(status, Modifier.weight(1f, fill = false), limit = 2)
        Hint(" · 连播设置", tint = colors.primary, limit = 1)
        Icon(Icons.Rounded.ChevronRight, "连续收听", Modifier.size(17.dp), tint = colors.primary)
    }
}
