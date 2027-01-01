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
        if (skip && extras.isNotEmpty()) {
            TextButton(onClick = { details = true }) { Text("$scope · 本卷跳过 ${extras.size} 章 · 查看") }
        } else if (series) Hint("本系列制作与连播共用")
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
    val readers: Map<String, RoleReader>,
)

/** Stop speculative requests before changing the chapter set, even from another volume. */
internal suspend fun Reader.saveListeningScope(book: Long, skip: Boolean?, update: () -> Unit = {}) {
    // Before the first generated cue is available there is no player snapshot
    // yet, but its synthesis worker may already have reserved the series budget.
    val playing = app.listening.value?.book?.id ?: app.deck?.startingChapter?.let { id ->
        io { db.chapter(id)?.book }
    }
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
                vm.db.skipExtras(book), vm.db.chapters(book), vm.db.roleReaders(book))
        }
    }
    val (saved, series, originalSkip, chapters, readers) = initial ?: return
    var skip by remember(book) { mutableStateOf(originalSkip) }
    var plan by remember(book) { mutableStateOf(saved) }
    var editing by remember(book) { mutableStateOf(false) }
    var unlimited by remember(book) { mutableStateOf(saved.enabled && saved.cap == 0.0) }
    var amount by remember(book) { mutableStateOf(saved.cap.takeIf { it > 0 }?.amountLabel().orEmpty()) }
    var reset by remember(book) { mutableStateOf(false) }
    val cap = if (editing) listeningCap(amount, unlimited) else saved.cap
    val updated = if (editing) plan.copy(advance = true, generate = true, cap = cap ?: saved.cap) else plan
    val scope = if (updated.across) "全系列" else "仅本书"
    val startNow = start != null && updated.enabled
    val changed = reset || updated != saved
    val listening by vm.app.listening.collectAsStateWithLifecycle()
    val buffering by vm.app.buffering.collectAsStateWithLifecycle()
    val active by vm.app.active.collectAsStateWithLifecycle()
    val resume = updated.enabled && listening?.book?.id == book &&
        buffering.startsWith("自动合成") && active?.automatic != true
    fun save() {
        if (editing && cap == null) return
        vm.run("保存连续收听设置") {
            if (changed || skip != originalSkip || resume) {
                vm.saveListeningScope(book, skip.takeIf { it != originalSkip }) {
                    if (changed) vm.app.plans.save(book, updated, reset)
                }
            }
            close()
            if (startNow) start?.invoke(skip)
        }
    }
    SeriesForm(if (editing) "自动合成" else "连续收听", close, save = {
        val action = when {
            startNow -> if (saved.enabled) "保存并收听" else "确认开启并收听"
            resume && !changed -> "继续自动合成"
            saved.enabled && !updated.enabled -> "保存并关闭自动合成"
            !editing -> "保存"
            !saved.enabled -> "确认开启自动合成"
            else -> "保存更改"
        }
        if (editing) {
            val summary = if (cap == null) "请输入上限或明确选择不限额"
                else "$scope · 提前 ${updated.aheadLabel()} · ${updated.budgetLabel()}"
            Hint(summary, Modifier.fillMaxWidth(), tint = colors.primary)
        }
        MainButton(action, Modifier.fillMaxWidth(), cap != null && vm.busy.isEmpty(), click = ::save)
    }) {
        if (!editing) {
            ListenSwitch("自动播放下一章", plan.advance) {
                plan = plan.copy(advance = it, generate = it && plan.generate, series = it && plan.series)
            }
            if (series != null && plan.advance) {
                ListenSwitch("跨卷连续播放", plan.volumes) {
                    plan = plan.copy(volumes = it, series = it && plan.series)
                }
            }
            ChapterScopeSwitch(chapters, series != null, skip) { skip = it }
            HorizontalDivider()
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button) { editing = true }
                    .heightIn(min = 58.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Heading("自动合成", size = 16)
                    Hint(if (plan.enabled) plan.authorizationLabel()
                        else "未开启 · 仅播放已有或正在制作的录音")
                }
                Text(if (plan.enabled) "修改" else "设置", color = colors.primary)
                Icon(Icons.Rounded.ChevronRight, null, tint = colors.primary)
            }
            if (plan.enabled) {
                Hint("提前 ${plan.aheadLabel()} · 自动合成按用量计费")
                TextButton({
                    plan = plan.copy(generate = false, series = false)
                    unlimited = false
                }) { Text("关闭自动合成") }
            }
        } else {
            if (series != null && plan.volumes) {
                Heading("授权范围", size = 15)
                Sections(listOf("仅本书", "全系列"), if (updated.across) 1 else 0, compact = true) {
                    if (it == 1 && !updated.across) unlimited = false
                    plan = plan.copy(series = it == 1)
                }
                if (updated.across) Hint("覆盖《$series》全部卷册")
            } else if (series != null) {
                Hint("仅本书 · 开启跨卷连续播放后可选全系列")
            }
            AheadChoice(plan.ahead) { plan = plan.copy(ahead = it) }
            Heading("累计费用上限", size = 15)
            Sections(listOf("设置限额", "不限额"), if (unlimited) 1 else 0, compact = true) {
                unlimited = it == 1
            }
            if (!unlimited) {
                OutlinedTextField(
                    amount, { amount = it }, Modifier.fillMaxWidth(),
                    label = { Text("限额（元）") },
                    placeholder = { Text("大于 0，不超过 10000") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    isError = amount.isNotBlank() && cap == null,
                )
                if (amount.isNotBlank() && cap == null)
                    Hint("限额须大于 0 且不超过 10000 元", tint = colors.error)
            }
            if (saved.spent > 0.0)
                ListenSwitch("重置已计入的 ${saved.spent.yuan()}", reset) { reset = it }
            HorizontalDivider()
            val cfg = vm.options
            val solo = vm.production.solo
            val needsTextModel = !solo || updated.across || chapters.any { it.listeningLanguage.enabled }
            val target = if (needsTextModel) "${cfg.llmName}、${cfg.engineName}" else cfg.engineName
            Hint("正文按需发给$target。按用量计费，不逐章确认。")
            val sound by vm.app.immersion.settings.collectAsStateWithLifecycle()
            if (!solo && sound.arrange && cfg.llmReady)
                Hint("AI 音效编排按需发送整章台本和候选目录，另计用量。", tint = colors.primary)
            if (!solo && readers.isNotEmpty()) Hint(readers.readerSummary(cfg), tint = colors.primary)
            if (!plan.advance) Hint("同时开启自动播放下一章。")
            if (!solo || !cfg.importsSamples || cfg.autoFishSolo)
                cfg.sampleNotice().takeIf { it.isNotBlank() }?.let { Hint(it) }
            if (cfg.usesFish && !cfg.importsSamples && cfg.fish.design && !solo) {
                Hint("Fish 新增私有音色另计 ${cfg.fish.designUsd.decimal()} 美元 / 个。", tint = colors.primary)
                if (cap != null && cap > 0 && cfg.fish.designCharge().incomplete)
                    Hint("请在「设置 → 服务」填美元汇率，否则预算无法折算时会暂停。", tint = colors.error)
            }
            var details by remember { mutableStateOf(false) }
            TextButton({ details = !details }) { Text(if (details) "收起说明" else "查看合成规则") }
            if (details) Hint("沿用校对稿和选声，自动补齐台本、音色与录音。暂停或达到限额后停止追加。")
        }
    }
}

internal fun listeningCap(amount: String, unlimited: Boolean): Double? {
    if (unlimited) return 0.0
    val input = amount.trim()
    if (input.isEmpty() || input.any { it !in '0'..'9' && it != '.' }) return null
    return input.toDoubleOrNull()?.takeIf { it > 0.0 && it <= 10000.0 }
}

private fun Double.amountLabel() = java.math.BigDecimal.valueOf(this).stripTrailingZeros().toPlainString()

private fun ListeningPlan.budgetLabel() = if (cap == 0.0) "不限额" else "上限 ¥${cap.amountLabel()}"

internal fun ListeningPlan.authorizationLabel() =
    (if (across) "全系列" else "仅本书") + " · " + budgetLabel()

private fun ListeningPlan.aheadLabel() = if (ahead == ALL_AHEAD) "全部剩余" else "$ahead 章"

@Composable
private fun AheadChoice(ahead: Int, select: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun label(value: Int) = if (value == ALL_AHEAD) "全部剩余" else "$value 章"
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) { open = true }.heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Heading("提前合成", Modifier.weight(1f), size = 15)
        Box {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label(ahead), color = colors.primary)
                Icon(Icons.Rounded.ArrowDropDown, null, tint = colors.primary)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (value in 1..ALL_AHEAD)
                    DropdownMenuItem(
                        text = { Text(label(value)) },
                        onClick = { select(value); open = false },
                        trailingIcon = { if (ahead == value) Icon(Icons.Rounded.Check, "已选") },
                    )
            }
        }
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
    val info by produceState("", s.ch.id, revision, s.speed, s.canPrefetch) {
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
                plan.enabled && s.canPrefetch ->
                    if (plan.ahead == ALL_AHEAD) "预合成全部" else "预合成 ${plan.ahead} 章"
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
        Hint("连播", tint = colors.primary, limit = 1)
        if (status.isNotBlank()) Hint(" · $status", Modifier.weight(1f, fill = false), limit = 1)
        Icon(Icons.Rounded.ChevronRight, "连续收听", Modifier.size(17.dp), tint = colors.primary)
    }
}
