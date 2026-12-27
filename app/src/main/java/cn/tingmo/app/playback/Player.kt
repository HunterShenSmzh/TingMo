package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

@Composable
private fun AudioCatalog(vm: Reader, state: Listening, close: () -> Unit) {
    val work by vm.app.active.collectAsStateWithLifecycle()
    val version by vm.db.changes.collectAsStateWithLifecycle()
    val chapters by
        produceState<List<Chapter>?>(null, state.book.id, version) {
            value = vm.io {
                val filters = vm.db.filters(state.book.id)
                vm.db.chapters(state.book.id).map { ch ->
                    val title = runCatching {
                        filters.clean(ch.title, TITLE)
                    }
                        .getOrDefault(ch.title)
                    ch.copy(title = title.ifBlank { ch.title })
                }
            }
        }
    Modal("播放目录", close) {
        val all = chapters
        if (all == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            val list =
                rememberLazyListState(all.indexOfFirst { it.id == state.ch.id }.coerceAtLeast(0))
            LazyColumn(Modifier.heightIn(max = 360.dp), state = list) {
                items(all, key = { it.id }) { chapter ->
                    val current = chapter.id == state.ch.id
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(small)
                            .background(if (current) colors.primaryContainer else Color.Transparent)
                            .clickable {
                                close()
                                if (!current) {
                                    if (chapter.done) vm.play(chapter.id, 1)
                                    else if (chapter.chars > 0)
                                        vm.go(Screen.Chapter, chapter.book, chapter.id)
                                    else vm.read(state.book, chapter.id)
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 15.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Heading(chapter.title, Modifier.weight(1f), 15)
                        Hint(if (current) "当前" else chapter.displayStatus(work, inPlayer = true))
                    }
                }
            }
        }
        TextButton(
            {
                close()
                vm.go(Screen.Book, state.book.id)
            },
            Modifier.fillMaxWidth(),
        ) {
            Text("查看书籍详情")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ColumnScope.Player(vm: Reader, s: Listening?) {
    val deck = vm.app.deck
    var popup by remember { mutableIntStateOf(0) }
    val largeFont = LocalDensity.current.fontScale > 1.3f
    val short =
        LocalWindowInfo.current.containerSize.height <
            with(LocalDensity.current) { 540.dp.roundToPx() }
    val compact = short || largeFont
    Bar("正在收听", vm::back) {
        if (short && s != null) Act(Icons.Rounded.AutoStories, "读原文", click = vm::readAlong)
        if (!compact) ThemeButton(vm)
        if (s != null) Act(Icons.Rounded.History, "收听记录") { popup = 5 }
        if (s != null) TextButton({ popup = 3 }) { Text("队列") }
        Act(Icons.Rounded.Tune, "播放设置") { popup = 1 }
    }
    if (popup == 3 && s != null) PlayQueue(vm, s.book.id) { popup = 0 }
    if (s == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val active by vm.app.active.collectAsState()
            if (active != null && vm.follow)
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = gap,
                ) {
                    CircularProgressIndicator()
                    Text("等待第一句 · " + active?.label.orEmpty())
                    TextButton({
                        vm.app.deck?.close()
                        vm.back()
                    }) {
                        Text("取消自动播放，继续制作")
                    }
                }
            else TextButton(vm::back) { Text("暂无播放内容，返回书架") }
        }
        return
    }
    if (popup == 4) AudioCatalog(vm, s) { popup = 0 }
    if (popup == 5) ListeningLog(vm, s.book.id) { popup = 0 }
    var following by remember(s.ch.id) { mutableStateOf(true) }
    val changes by vm.db.changes.collectAsStateWithLifecycle()
    val flagged by
        key(s.ch.id) {
            produceState(emptySet<Int>(), changes) { value = vm.io { vm.db.flaggedLines(s.ch.id) } }
        }
    val marked = s.current.id in flagged

    val prefs = vm.app.getSharedPreferences("listen", 0)
    var back by remember { mutableIntStateOf(prefs.jumpSeconds(false)) }
    var forward by remember { mutableIntStateOf(prefs.jumpSeconds(true)) }
    if (popup == 1)
        PlaybackSettings(vm, s, deck, back, forward, { back = it }, { forward = it }) { popup = 0 }
    if (popup == 2) SleepTimer(deck) { popup = 0 }
    var seek by remember(s.ch.id) { mutableStateOf<Float?>(null) }
    val time = seek?.toLong() ?: s.time
    val controls: @Composable () -> Unit = {
        Surface(
            color = colors.surface,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                val end = s.total.coerceAtLeast(1L).toFloat()
                val value = time.toFloat().coerceIn(0f, end)
                InkSlider(
                    value = value,
                    onValueChange = { seek = it },
                    enabled = s.total > 0,
                    valueRange = 0f..end,
                    onValueChangeFinished = {
                        seek?.let {
                            following = true
                            deck?.seek(it.toLong())
                        }
                        seek = null
                    },
                )
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Hint(time.clock())
                    Hint("第 ${s.index+1} / ${s.lines.size} 句")
                    Hint(if (s.total > 0) "余 " + s.remaining.clock() else "--:--")
                }
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Act(Icons.Rounded.SkipPrevious, "上一句", s.index > 0) {
                        following = true
                        deck?.step(-1)
                    }
                    JumpButton(false, back) {
                        following = true
                        deck?.jump(false)
                    }
                    FilledIconButton({ deck?.toggle() }, Modifier.size(66.dp)) {
                        Icon(
                            if (s.playing || s.waiting) Icons.Rounded.Pause
                            else Icons.Rounded.PlayArrow,
                            "播放或暂停",
                            Modifier.size(36.dp),
                        )
                    }
                    JumpButton(true, forward) {
                        following = true
                        deck?.jump(true)
                    }
                    Act(Icons.Rounded.SkipNext, "下一句", s.index < s.lines.lastIndex) {
                        following = true
                        deck?.step(1)
                    }
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    val padding = PaddingValues(horizontal = 4.dp)
                    TextButton({ popup = 1 }, contentPadding = padding) {
                        Text("${s.speed}×")
                    }
                    TextButton({ popup = 4 }, contentPadding = padding) {
                        if (!largeFont) Icon(Icons.Rounded.Menu, null, Modifier.size(18.dp))
                        Text("目录")
                    }
                    TextButton(
                        {
                            val line = s.current.id
                            vm.run("标记台词") {
                                vm.io { vm.db.flagCue(s.ch.id, line, !marked) }
                            }
                        },
                        contentPadding = padding,
                    ) {
                        if (!largeFont) Icon(Icons.Rounded.Flag, null, Modifier.size(18.dp))
                        Text(if (marked) "已标" else "标错")
                    }
                    TextButton({ popup = 2 }, contentPadding = padding) {
                        if (!largeFont) Icon(Icons.Rounded.Timer, null, Modifier.size(18.dp))
                        val sleepLabel =
                            when (s.sleep) {
                                0L -> "定时"
                                -1L -> "本章结束"
                                else -> s.sleep.clock()
                            }
                        Text(sleepLabel)
                    }
                }
            }
        }
    }
    if (compact && !short) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Hint(s.book.name, limit = 1)
                Heading(s.ch.title, size = 16, limit = 1)
                if (s.sampleEnd > 0) Hint("配音样片", tint = colors.primary) else NextAudio(vm, s)
            }
            TextButton(vm::readAlong) { Text("读原文") }
        }
    } else if (!compact) {
        Row(
            Modifier.padding(horizontal = 22.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Cover(s.book, 56)
            Column(
                Modifier.weight(1f).padding(start = 16.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Hint(s.book.name, limit = 1)
                Heading(s.ch.title, size = 21)
                val status =
                    when {
                        s.sampleEnd > 0 -> "配音样片 · 第 ${s.lines.first().id}–${s.sampleEnd} 句"
                        s.waiting -> "等待下一句…"
                        s.ch.done -> s.ch.recordedLanguage.title + " · 离线播放"
                        s.ch.makingAudio -> "边配边听 · 已就绪 ${s.ch.ready}/${s.ch.total}"
                        else -> "试听已合成片段"
                    }
                Hint(status, tint = colors.primary)
                if (s.sampleEnd == 0) NextAudio(vm, s)
            }
            TextButton(vm::readAlong, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Icon(Icons.Rounded.AutoStories, null, Modifier.size(17.dp))
                Spacer(Modifier.width(4.dp))
                Text("读原文")
            }
        }
    }

    PlayerTranscript(s, deck, following, seek == null) { following = it }
    controls()
}

@Composable
private fun ColumnScope.PlayerTranscript(
    s: Listening,
    deck: ListenService?,
    following: Boolean,
    canFollow: Boolean,
    setFollowing: (Boolean) -> Unit,
) {
    Box(Modifier.weight(1f)) {
        val list = rememberLazyListState()
        val blocks = remember(s.lines) { transcriptBlocks(s.lines) }
        val current = remember(blocks, s.index) { blocks.indexOfFirst { s.index <= it.last } }
        val fraction = blocks[current].fraction(s)
        var activeText by
            remember(s.ch.id, blocks[current]) {
                mutableStateOf<TextLayoutResult?>(null)
            }
        FollowTranscript(list, s.ch.id, current, fraction, activeText, following && canFollow) {
            setFollowing(false)
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            state = list,
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(blocks) { idx, block ->
                val active = idx == current
                val l = s.lines[block.first]
                var measured by remember(block) { mutableStateOf<TextLayoutResult?>(null) }
                fun seekTo(index: Int) {
                    setFollowing(true)
                    deck?.seek(s.starts[index])
                }
                Surface(
                    onClick = { seekTo(block.first) },
                    color = if (active) colors.surface else Color.Transparent,
                    shape = regular,
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        if (active)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Rounded.GraphicEq,
                                    null,
                                    Modifier.size(18.dp),
                                    tint = colors.primary,
                                )
                                Spacer(Modifier.width(6.dp))
                                Hint("${l.role} · ${moods[l.mood]}", tint = colors.primary)
                            }
                        val layout = if (active) activeText else null
                        val accent = colors.primary
                        val text = buildAnnotatedString {
                            append(block.text)
                            if (active && layout != null && layout.lineCount >= 5 && length > 0) {
                                val at = (fraction * length).toInt().coerceIn(0, length - 1)
                                val line = layout.getLineForOffset(at)
                                addStyle(
                                    SpanStyle(color = accent),
                                    layout.getLineStart(line),
                                    layout.getLineEnd(line),
                                )
                            }
                        }
                        Text(
                            text,
                            modifier =
                                if (block.first == block.last) Modifier
                                else
                                    Modifier.pointerInput(block, deck, s.starts) {
                                        detectTapGestures { point ->
                                            val offset = measured?.getOffsetForPosition(point) ?: 0
                                            seekTo(block.indexAt(offset))
                                        }
                                    },
                            color = if (active) colors.onSurface else colors.onSurfaceVariant,
                            onTextLayout = {
                                measured = it
                                if (active) activeText = it
                            },
                            fontSize = if (active) 21.sp else 17.sp,
                            lineHeight = if (active) 32.sp else 25.sp,
                            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                        )
                    }
                }
            }
        }
        if (list.canScrollBackward)
            Spacer(
                Modifier.fillMaxWidth()
                    .height(22.dp)
                    .align(Alignment.TopCenter)
                    .background(
                        Brush.verticalGradient(
                            listOf(colors.background, colors.background.copy(alpha = 0f))
                        )
                    )
            )
        if (list.canScrollForward)
            Spacer(
                Modifier.fillMaxWidth()
                    .height(22.dp)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(
                            listOf(colors.background.copy(alpha = 0f), colors.background)
                        )
                    )
            )
        if (!following)
            FilledTonalButton(
                { setFollowing(true) },
                Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 10.dp),
            ) {
                Icon(Icons.Rounded.MyLocation, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("回到当前句")
            }
    }
}

@Composable
private fun PlaybackSettings(
    vm: Reader,
    s: Listening,
    deck: ListenService?,
    back: Int,
    forward: Int,
    setBack: (Int) -> Unit,
    setForward: (Int) -> Unit,
    close: () -> Unit,
) {
    val speed = listOf(.75f, .9f, 1f, 1.1f, 1.25f, 1.5f, 1.75f, 2f)
    Modal("播放设置", { close() }) {
        ThemeOptions(vm)
        Heading("播放速度", size = 15)
        val count = if (LocalDensity.current.fontScale > 1.2f) 3 else 4
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            for (row in speed.chunked(count)) Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                for (rate in row) {
                    val selected = s.speed == rate
                    Box(
                        Modifier.weight(1f)
                            .clip(small)
                            .background(
                                if (selected) colors.primaryContainer else colors.surfaceContainer
                            )
                            .selectable(selected, role = Role.RadioButton) {
                                deck?.speed(rate)
                                close()
                            }
                            .heightIn(min = 46.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "${rate}×",
                            color = if (selected) colors.onPrimaryContainer else colors.onSurface,
                            fontSize = 14.sp,
                        )
                    }
                }
                repeat(count - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        JumpSetting(vm, false, back, setBack)
        JumpSetting(vm, true, forward, setForward)
        var express by remember {
            mutableStateOf(vm.app.getSharedPreferences("listen", 0).getBoolean("expression", true))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("随情绪微调语速", Modifier.weight(1f))
            Switch(
                express,
                {
                    express = it
                    deck?.expression(it)
                },
            )
        }
        LevelSetting(vm)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Heading("句间停顿", size = 16)
            Hint("原音保留录音本身的停顿")
        }
        Chips(Pacing.labels, s.pacing) { deck?.pacing(it) }
        var shorten by remember {
            mutableStateOf(
                vm.app.getSharedPreferences("listen", 0).getBoolean("skipLongSilence", false)
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("缩短长静音", Modifier.weight(1f))
            Switch(
                shorten,
                {
                    shorten = it
                    deck?.shorten(it)
                },
            )
        }
    }
}

@Composable
private fun SleepTimer(deck: ListenService?, close: () -> Unit) {
    Modal("定时关闭", { close() }) {
        listOf(0, -1, 10, 15, 30, 45, 60, 90).forEach { m ->
            TextButton(
                {
                    deck?.sleep(m)
                    close()
                },
                Modifier.fillMaxWidth(),
            ) {
                Text(
                    when (m) {
                        0 -> "关闭计时"
                        -1 -> "播完本章"
                        else -> "$m 分钟后"
                    }
                )
            }
        }
    }
}
