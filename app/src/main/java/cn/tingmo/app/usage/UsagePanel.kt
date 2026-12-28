package cn.tingmo.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.LocalDate
import java.util.Locale

private data class Records(
    val book: Long,
    val time: List<JournalDay>,
    val cost: List<DailyCharge>,
    val bytes: Long,
    val allAudio: Long,
    val free: Long,
)

private data class ScopeOption(val key: String, val title: String, val matches: (Meter) -> Boolean)

private fun options(data: List<DailyCharge>) = buildList {
    add(ScopeOption("", "全部服务") { true })
    ServiceKind.entries.forEach { kind ->
        add(ScopeOption(kind.name, kind.title) { it.kind == kind })
    }
    val meters = data.map { it.charge.meter }.distinct()
    meters
        .map { it.provider }
        .distinct()
        .sorted()
        .forEach { provider ->
            add(ScopeOption("p:$provider", provider) { it.provider == provider })
            meters
                .filter { it.provider == provider }
                .map { it.model }
                .distinct()
                .sorted()
                .forEach { model ->
                    add(
                        ScopeOption("m:${provider.length}:$provider$model", model) {
                            it.provider == provider && it.model == model
                        }
                    )
                }
        }
}

@Composable
private fun ServicePicker(
    choices: List<ScopeOption>,
    option: ScopeOption,
    select: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(
            { open = true },
            Modifier.widthIn(max = 172.dp),
            contentPadding = PaddingValues(horizontal = 6.dp),
        ) {
            Text(
                option.title,
                Modifier.weight(1f, false),
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
            Icon(Icons.Rounded.ArrowDropDown, "筛选服务", Modifier.size(20.dp))
        }
        DropdownMenu(
            open,
            { open = false },
            modifier = Modifier.heightIn(max = 390.dp).widthIn(max = 290.dp),
        ) {
            choices.forEach { item ->
                if (item.key.startsWith("p:")) HorizontalDivider(color = colors.outlineVariant)
                DropdownMenuItem(
                    text = {
                        if (item.key.startsWith("m:"))
                            Hint(item.title, Modifier.padding(start = 12.dp))
                        else Text(item.title)
                    },
                    onClick = {
                        select(item.key)
                        open = false
                    },
                    trailingIcon = {
                        if (option.key == item.key)
                            Icon(Icons.Rounded.Check, "已选中", tint = colors.primary)
                    },
                )
            }
        }
    }
}

@Composable
private fun PeriodBar(
    mode: Int,
    delta: Int,
    summary: JournalSummary,
    focus: JournalBucket?,
    change: (Int, Int) -> Unit,
) {
    Row(Modifier.fillMaxWidth().clip(regular).background(colors.surfaceContainer).padding(4.dp)) {
        for ((label, index) in listOf("周" to 0, "月" to 1, "年" to 3, "累计" to 2)) {
            val active = index == mode
            Box(
                Modifier.weight(1f)
                    .heightIn(min = 39.dp)
                    .clip(small)
                    .background(if (active) colors.surface else Color.Transparent)
                    .semantics { selected = active }
                    .clickable { change(index, 0) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    color = if (active) colors.primary else colors.onSurfaceVariant,
                    fontSize = 15.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                )
            }
        }
    }
    if (focus != null)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Hint(focus.label, Modifier.weight(1f), colors.primary)
            TextButton({ change(mode, delta) }) { Text("取消选中") }
        }
    else
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (mode != 2)
                Act(
                    Icons.Rounded.ChevronLeft,
                    when (mode) {
                        0 -> "上一周"
                        1 -> "上个月"
                        else -> "上一年"
                    },
                    delta > -(if (mode == 3) 100 else 5200),
                ) {
                    change(mode, delta - 1)
                }
            Box(
                Modifier.weight(1f).clickable(enabled = delta != 0, onClickLabel = "回到本期") {
                    change(mode, 0)
                },
                contentAlignment = Alignment.Center,
            ) {
                Hint(summary.period, limit = 2)
            }
            if (mode != 2)
                Act(
                    Icons.Rounded.ChevronRight,
                    when (mode) {
                        0 -> "下一周"
                        1 -> "下个月"
                        else -> "下一年"
                    },
                    delta < 0,
                ) {
                    change(mode, delta + 1)
                }
        }
}

@Composable
private fun TimePanel(summary: JournalSummary, index: Int, choose: (Int) -> Unit) {
    val focus = summary.buckets.getOrNull(index)
    Panel {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Heading("阅读统计", Modifier.weight(1f), 17)
            if (summary.active > 0 && focus == null) Hint("活跃 ${summary.active} 天")
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Legend("阅读", colors.primary)
                Heading(journalTime(focus?.reading ?: summary.reading), size = 17)
            }
            Column(Modifier.weight(1f)) {
                Legend("听书", colors.secondary)
                Heading(journalTime(focus?.listening ?: summary.listening), size = 17)
            }
        }
        if (summary.active > 0)
            UsageChart(summary.buckets, false, colors.primary, colors.secondary, index, choose)
        else Hint("暂无读听记录")
    }
}

@Composable
private fun CostPanel(
    summary: JournalSummary,
    index: Int,
    choices: List<ScopeOption>,
    option: ScopeOption,
    filter: (String) -> Unit,
    choose: (Int) -> Unit,
) {
    val night = colors.surface.luminance() < .5f
    val speech = if (night) Color(0xFF8BCFC5) else Color(0xFF26796D)
    val model = if (night) Color(0xFFFFBE7E) else Color(0xFFC76F29)
    val charges = summary.buckets.getOrNull(index)?.charges ?: summary.charges
    Panel {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Heading("费用估算", Modifier.align(Alignment.CenterVertically), 17)
            ServicePicker(choices, option, filter)
        }
        val partial = charges.any { it.incomplete }
        val known = charges.any {
            it.breakdown.any { p ->
                p.origin != UsageOrigin.UNKNOWN && p.origin != UsageOrigin.UNPRICED
            }
        }
        Heading(
            when {
                partial &&
                    !known &&
                    charges.all { row ->
                        row.breakdown.all { it.origin == UsageOrigin.UNPRICED }
                    } -> "未设单价"
                partial && !known -> "待核对"
                index < 0 -> summary.range
                else -> priceRange(charges.sumOf { it.low }, charges.sumOf { it.high })
            },
            size = 21,
        )
        if (partial) Hint("部分请求缺少用量或单价，仅汇总已知费用。")
        if (summary.charges.any { it.high > 0 }) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Legend("语音服务", speech)
                Legend("语言模型", model)
                if (summary.charges.any { it.low != it.high }) Hint("按上限绘制", Modifier.weight(1f))
            }
            UsageChart(summary.buckets, true, speech, model, index, choose)
        } else if (!partial) Hint(if (summary.charges.isEmpty()) "暂无用量记录" else "本期无费用")
    }
}

@Composable
private fun ChargeRow(row: Charge) {
    val m = row.meter
    val unit = if (m.unit == "毫秒") "秒" else m.unit
    fun number(n: Long) =
        if (m.unit == "毫秒") (n / 1000.0).decimal() else String.format(Locale.ROOT, "%,d", n)
    var expanded by remember(row.meter) { mutableStateOf(false) }
    val min = row.low.yuan()
    val max = row.high.yuan()
    val unpriced =
        row.breakdown.all { it.origin == UsageOrigin.UNKNOWN || it.origin == UsageOrigin.UNPRICED }
    val missing = row.breakdown.all { it.origin == UsageOrigin.UNKNOWN }
    Column(
        Modifier.fillMaxWidth()
            .clickable(onClickLabel = if (expanded) "收起" else "展开明细") { expanded = !expanded }
            .padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1.25f).padding(end = 5.dp)) {
                Text(
                    m.provider,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    maxLines = if (expanded) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    m.model,
                    color = colors.onSurfaceVariant,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    letterSpacing = 0.sp,
                    maxLines = if (expanded) Int.MAX_VALUE else 1,
                    overflow = if (expanded) TextOverflow.Clip else TextOverflow.MiddleEllipsis,
                )
            }
            Column(Modifier.weight(.8f), horizontalAlignment = Alignment.End) {
                Text(
                    if (missing) "—" else number(row.quantity),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                Hint(unit)
            }
            Column(Modifier.weight(1.08f), horizontalAlignment = Alignment.End) {
                Text(
                    if (missing) "待核对" else if (unpriced) "未设单价" else min,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (min != max) Hint("至 $max")
            }
            Icon(
                if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                if (expanded) "收起 ${m.model}" else "展开 ${m.model}",
                Modifier.size(19.dp),
                tint = colors.onSurfaceVariant,
            )
        }
        if (expanded) {
            Column(
                Modifier.fillMaxWidth().background(colors.surfaceContainer, small).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for (part in row.breakdown) {
                    val band =
                        part.band.title.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
                    val info =
                        if (part.origin == UsageOrigin.UNKNOWN) "待核对"
                        else if (part.origin == UsageOrigin.UNPRICED)
                            "${number(part.quantity)} $unit"
                        else "${number(part.quantity)} $unit · ${priceRange(part.low,part.high)}"
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Hint(part.origin.title + band, Modifier.padding(end = 6.dp), colors.onSurface)
                        Hint(info, tint = colors.onSurface)
                    }
                }
                if (!missing && row.hit + row.miss + row.output > 0) {
                    Hint("输入 ${row.hit+row.miss}  ·  输出 ${row.output} Token")
                    Hint("缓存命中 ${row.hit}  ·  未命中 ${row.miss}")
                }
            }
        }
    }
}

@Composable
private fun Details(charges: List<Charge>) {
    Panel {
        Heading("用量明细", size = 17)
        Row(Modifier.fillMaxWidth().padding(end = 19.dp)) {
            Hint("服务 / 模型", Modifier.weight(1.25f))
            Box(Modifier.weight(.8f), contentAlignment = Alignment.CenterEnd) { Hint("用量") }
            Box(Modifier.weight(1.08f), contentAlignment = Alignment.CenterEnd) { Hint("预估费用") }
        }
        Column {
            charges.forEach { row ->
                HorizontalDivider(color = colors.outlineVariant)
                ChargeRow(row)
            }
        }
        Hint("实际扣费以服务商账单为准。")
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Stats(vm: Reader) {
    var book by rememberSaveable { mutableLongStateOf(0L) }
    var mode by rememberSaveable { mutableIntStateOf(0) }
    var delta by rememberSaveable { mutableIntStateOf(0) }
    var service by rememberSaveable { mutableStateOf("") }
    val version by vm.db.changes.collectAsStateWithLifecycle()
    val update by journalRefresh.collectAsStateWithLifecycle()
    val records by
        produceState<Records?>(null, book, version, update) {
            val id = book
            value = vm.io {
                val all = vm.db.audioBytes()
                Records(id, vm.db.days(id), vm.db.charges(id),
                    if (id == 0L) all else vm.db.audioBytes(id), all, vm.app.filesDir.usableSpace)
            }
        }
    Bar("阅读与用量") {
        ThemeButton(vm)
        Box(Modifier.fillMaxWidth(.39f), contentAlignment = Alignment.CenterEnd) {
            JournalFilter(vm.data.books, book) {
                book = it
                service = ""
            }
        }
    }
    val data = records?.takeIf { it.book == book }
    if (data == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val choices = remember(data.cost) { options(data.cost) }
    val option = choices.firstOrNull { it.key == service } ?: choices.first()
    val today = LocalDate.now()
    val summary =
        remember(data, mode, delta, today, option) {
            journalSummary(data.time, mode, delta, today, data.cost, option.matches)
        }
    var index by rememberSaveable(summary.period, book, mode) { mutableIntStateOf(-1) }
    val focus = summary.buckets.getOrNull(index)
    val rows = focus?.charges ?: summary.charges
    var compress by rememberSaveable { mutableStateOf(false) }
    if (compress) StorageDialog(vm, book) { compress = false }
    LazyColumn(contentPadding = pagePadding, verticalArrangement = gap) {
        item {
            Surface(shape = regular, color = colors.surface) {
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Column(Modifier.align(Alignment.CenterVertically).padding(end = 6.dp)) {
                        val label = if (book == 0L) "音频占用" else "本书音频"
                        Heading("$label ${data.bytes.storageLabel()}", size = 16)
                        if (book != 0L) Hint("全部音频 ${data.allAudio.storageLabel()}")
                        Hint("手机可用 " + data.free.storageLabel())
                    }
                    FilledTonalButton(
                        onClick = { compress = true },
                        modifier = Modifier.align(Alignment.CenterVertically),
                        enabled = data.allAudio > 0,
                        contentPadding = PaddingValues(horizontal = 12.dp),
                    ) { Text("选书转 MP3") }
                }
            }
        }
        stickyHeader {
            Column(Modifier.background(colors.background)) {
                PeriodBar(mode, delta, summary, focus) { m, d ->
                    mode = m
                    delta = d
                    index = -1
                }
            }
        }
        item { TimePanel(summary, index) { index = it } }
        item { CostPanel(summary, index, choices, option, { service = it }) { index = it } }
        if (rows.isNotEmpty()) item { Details(rows) }
    }
}
