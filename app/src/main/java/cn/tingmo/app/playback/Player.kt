package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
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
internal fun ColumnScope.Player(vm: Reader, s: Listening?, onImmersive: (Boolean) -> Unit = {}) {
    val deck = vm.app.deck
    var repair by remember { mutableStateOf<RepairPoint?>(null) }
    repair?.let { point -> PlayerRepair(vm, point) { repair = null } }
    var popup by remember { mutableIntStateOf(0) }
    val largeFont = LocalDensity.current.fontScale > 1.3f
    val short =
        LocalWindowInfo.current.containerSize.height <
            with(LocalDensity.current) { 540.dp.roundToPx() }
    if (s == null) {
        Bar("正在收听", vm::back) { ThemeButton(vm) }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val active by vm.app.active.collectAsState()
            if (repair != null) Text("正在处理这句录音")
            else if (active != null && (vm.follow || active?.automatic == true))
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
                        Text(if (active?.automatic == true) "停止自动合成" else "取消自动播放，继续制作")
                    }
                }
            else TextButton(vm::back) { Text("暂无播放内容，返回书架") }
        }
        return
    }
    val offeringSound = ChapterSoundOffer(vm, s, popup == 0 && repair == null)
    if (popup == 3) PlayQueue(vm, s.book.id) { popup = 0 }
    if (popup == 7) PlayerMix(vm.app.immersion, s, vm.options) { popup = 0 }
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
    var byChapter by remember { mutableStateOf(prefs.chapterButtons()) }
    if (popup == 6) ContinuousDialog(vm, s.book.id) { popup = 0 }
    if (popup == 1)
        PlaybackSettings(vm, s, deck, back, forward, { back = it }, { forward = it },
            byChapter, { byChapter = it; prefs.edit().putBoolean("chapterButtons", it).apply() },
            { popup = 6 },
        ) { popup = 0 }
    if (popup == 2) SleepTimer(deck, prefs) { popup = 0 }
    var seek by remember(s.ch.id) { mutableStateOf<Float?>(null) }
    val panels = remember(s.ch.id) { PlayerPanels() }
    // A short decoder handoff between two sentences is not a user pause.
    var playing by remember(s.ch.id) { mutableStateOf(s.playing) }
    LaunchedEffect(s.playing) {
        if (!s.playing) delay(350)
        playing = s.playing
    }
    val immersive = panels.immersive(
        playing && !s.waiting && popup == 0 && repair == null && seek == null &&
            !offeringSound && following && !vm.showJobs,
        onImmersive,
    )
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
                    StepControl(-1, byChapter, s.index > 0, s.sampleEnd == 0) { chapters ->
                        following = true
                        deck?.step(-1, chapters)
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
                    StepControl(1, byChapter, s.index < s.lines.lastIndex, s.sampleEnd == 0) { chapters ->
                        following = true
                        deck?.step(1, chapters)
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
                                -2L, -3L, -5L -> "${-s.sleep} 章后"
                                else -> s.sleep.clock()
                            }
                        Text(sleepLabel)
                    }
                }
            }
        }
    }
    Column(Modifier.fillMaxSize().then(panels.observe)) {
        AnimatedVisibility(
            visible = !immersive,
            enter = expandVertically(tween(190), expandFrom = Alignment.Top) + fadeIn(tween(150)),
            exit = shrinkVertically(tween(190), shrinkTowards = Alignment.Top) + fadeOut(tween(150)),
        ) {
            Column {
                PlayerBar(vm, s, short) { popup = it }
                if (!short) PlayingBook(vm, s, largeFont) { popup = 6 }
            }
        }
        PlayerTranscript(s, deck, vm.app.immersion, immersive, panels::reveal,
            following, seek == null, { following = it }) { line ->
            deck?.pause()
            repair = RepairPoint(s.book, s.ch, line)
        }
        AnimatedVisibility(
            visible = !immersive,
            enter = expandVertically(tween(190), expandFrom = Alignment.Bottom) + fadeIn(tween(150)),
            exit = shrinkVertically(tween(190), shrinkTowards = Alignment.Bottom) + fadeOut(tween(150)),
        ) { controls() }
    }
}

@Composable
private fun PlayingBook(vm: Reader, s: Listening, largeFont: Boolean, continuous: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!largeFont) {
            Cover(s.book, 52)
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { ListeningTitle(s.book) }
                TextButton(vm::readAlong, Modifier.heightIn(min = 32.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                    Icon(Icons.Rounded.AutoStories, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("读原文")
                }
            }
            Heading(s.ch.title, size = if (largeFont) 16 else 19, limit = if (largeFont) 1 else 2)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val status = when {
                    s.sampleEnd > 0 -> "配音样片 · 第 ${s.lines.first().id}–${s.sampleEnd} 句"
                    s.waiting -> "等待下一句…"
                    s.ch.done -> s.ch.recordedLanguage.title + " · 离线播放"
                    s.ch.makingAudio -> "边配边听 ${s.ch.ready}/${s.ch.total}"
                    else -> "试听已合成片段"
                }
                if (s.sampleEnd > 0) Hint(status, limit = 1, tint = colors.primary)
                else {
                    Hint(status, Modifier.weight(.43f, fill = false), limit = 1)
                    Box(Modifier.weight(.57f, fill = false)) { NextAudio(vm, s, continuous) }
                }
            }
        }
    }
}

@Composable
private fun ListeningTitle(book: Book) {
    val volume = remember(book.name) { volumeTitle(book.name) }
    Row {
        Hint(volume?.series ?: book.name, Modifier.weight(1f, fill = false), limit = 1)
        if (volume != null) Hint(" · 第 ${volume.number} 卷", limit = 1)
    }
}

@Composable
private fun transcriptLabels(s: Listening, manager: Immersion): SoundLabels {
    if (s.sampleEnd != 0) return emptyMap()
    val source = manager.labelSource() ?: return emptyMap()
    return key(s.ch.id) {
        val labels by produceState<SoundLabels>(emptyMap(), source, s.lines, s.textOnly) {
            value = withContext(Dispatchers.IO) {
                val lines = if (s.lines.size == s.ch.total && s.ch.scripted) s.lines
                    else manager.director.currentLines(s.ch).ifEmpty { s.lines }
                manager.labels(s.ch, lines, source.directed && !s.textOnly)
            }
        }
        labels
    }
}

@Composable
private fun ColumnScope.PlayerTranscript(
    s: Listening,
    deck: ListenService?,
    manager: Immersion,
    immersive: Boolean,
    reveal: () -> Unit,
    following: Boolean,
    canFollow: Boolean,
    setFollowing: (Boolean) -> Unit,
    edit: (Cue) -> Unit,
) {
    Box(Modifier.weight(1f)) {
        val list = rememberLazyListState()
        val labels = transcriptLabels(s, manager)
        val blocks = remember(s.lines, labels) { transcriptBlocks(s.lines, labels) }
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
            // The alignment is used only when the entire transcript fits in the viewport.
            verticalArrangement = Arrangement.spacedBy(8.dp, BiasAlignment.Vertical(-.34f)),
        ) {
            itemsIndexed(blocks) { idx, block ->
                val active = idx == current
                val l = s.lines[block.first]
                var measured by remember(block) { mutableStateOf<TextLayoutResult?>(null) }
                fun seekTo(index: Int) {
                    // The first tap on the current line simply brings the controls back.
                    if (immersive) {
                        reveal()
                        if (index == s.index) return
                    }
                    setFollowing(true)
                    deck?.seek(s.starts[index])
                }
                Surface(
                    modifier = Modifier.combinedClickable(
                        onClick = { seekTo(block.first) },
                        onLongClickLabel = "处理这句录音",
                        onLongClick = if (s.sampleEnd == 0) {
                            { edit(if (active) s.current else l) }
                        } else null,
                    ),
                    color = if (active) colors.surface else Color.Transparent,
                    shape = regular,
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        if (active) PlayingLineHeader(manager, l, s.playing && s.sampleEnd == 0)
                        val layout = if (active) activeText else null
                        val accent = colors.primary
                        val highlight = colors.primaryContainer.copy(alpha = .34f)
                        val longActive = layout != null && layout.lineCount >= 5
                        val dark = colors.surface.luminance() < .5f
                        val badges = remember(block, dark) {
                            block.marks.map { it.second }.distinct().associateWith { name ->
                                val badge = SoundBadge(name, dark)
                                InlineTextContent(
                                    Placeholder(badge.width(1f).em, 1.em, PlaceholderVerticalAlign.TextCenter)
                                ) {
                                    Canvas(Modifier.fillMaxSize().semantics { contentDescription = "音效：$name" }) {
                                        badge.draw(drawContext.canvas.nativeCanvas, 0f, size.height / 2f, size.height)
                                    }
                                }
                            }
                        }
                        val text = buildAnnotatedString {
                            var cursor = 0
                            for ((at, name) in block.marks) {
                                append(block.text, cursor, at)
                                appendInlineContent(name)
                                cursor = at
                            }
                            append(block.text, cursor, block.text.length)
                            if (longActive && length > 0) {
                                val at = (fraction * length).toInt().coerceIn(0, length - 1)
                                val line = layout.getLineForOffset(at)
                                addStyle(
                                    SpanStyle(color = accent, background = highlight),
                                    layout.getLineStart(line),
                                    layout.getLineEnd(line),
                                )
                            }
                        }
                        Text(
                            text,
                            inlineContent = badges,
                            modifier =
                                if (block.first == block.last) Modifier
                                else
                                    Modifier.pointerInput(block, deck, s.starts, immersive, s.index) {
                                        detectTapGestures(onLongPress = { point ->
                                            val offset = measured?.getOffsetForPosition(point) ?: 0
                                            if (s.sampleEnd == 0) edit(s.lines[block.indexAt(offset)])
                                        }) { point ->
                                            val offset = measured?.getOffsetForPosition(point) ?: 0
                                            seekTo(block.indexAt(offset))
                                        }
                                    },
                            color = when {
                                active && !longActive -> colors.onSurface
                                !active && colors.surface.luminance() < .5f ->
                                    colors.onSurfaceVariant.copy(alpha = .8f)
                                else -> colors.onSurfaceVariant
                            },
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
    byChapter: Boolean,
    setChapter: (Boolean) -> Unit,
    continuous: () -> Unit,
    close: () -> Unit,
) {
    val speed = listOf(.75f, .9f, 1f, 1.1f, 1.25f, 1.5f, 1.75f, 2f)
    Modal("播放设置", { close() }) {
        if (s.sampleEnd == 0) {
            OutlinedButton(continuous, Modifier.fillMaxWidth()) { Text("连续收听与自动合成") }
            ImmersionEntry(vm.app.immersion, vm.options)
            Heading("切换按钮与耳机按键", size = 15)
            Chips(listOf("按句", "按章"), if (byChapter) 1 else 0) { setChapter(it == 1) }
            Hint("长按播放器的切换按钮可临时使用另一种方式")
        }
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
        var gap by remember(s.minimumGap, s.pacing) {
            mutableIntStateOf(if (s.minimumGap < 0) Pacing.legacyGap(s.pacing) else s.minimumGap)
        }
        val gapLabel = if (gap == 0) "原音" else "$gap 毫秒"
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("句间停顿", Modifier.weight(1f))
            Text(gapLabel, color = colors.primary)
        }
        Slider(
            modifier = Modifier.semantics {
                contentDescription = "句间停顿"
                stateDescription = gapLabel
            },
            value = gap.toFloat(),
            onValueChange = { gap = (it / 25 + .5f).toInt() * 25 },
            valueRange = 0f..Pacing.MAX_GAP.toFloat(),
            steps = Pacing.MAX_GAP / 25 - 1,
            onValueChangeFinished = { deck?.minimumGap(gap) },
        )
        var shorten by remember {
            mutableStateOf(
                vm.app.getSharedPreferences("listen", 0).getBoolean("skipLongSilence", false)
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (shorten && !Pacing.canShorten(gap, s.speed, express)) "缩短长静音 · 暂停以保留句间停顿"
                else "缩短长静音",
                Modifier.weight(1f),
            )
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
private fun SleepTimer(deck: ListenService?, prefs: android.content.SharedPreferences, close: () -> Unit) {
    Modal("定时关闭", close) {
        var fade by remember { mutableStateOf(prefs.getBoolean("sleepFade", true)) }
        var back by remember { mutableIntStateOf(prefs.rewindSeconds()) }
        ListenSwitch("结束前 10 秒渐弱", fade) {
            fade = it
            prefs.edit().putBoolean("sleepFade", it).apply()
        }
        Heading("恢复播放时回退", size = 15)
        val offsets = listOf(0, 5, 10, 15)
        WrappedChips(listOf("不回退", "5 秒", "10 秒", "15 秒"), offsets.indexOf(back)) {
            back = offsets[it]
            prefs.edit().putInt("resumeRewind", back).apply()
        }
        HorizontalDivider()
        Hint("章数包含当前章。到时停止播放和自动合成。")
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            listOf(-1, -2, -3, -5, 10, 15, 30, 45, 60, 90, 0).forEach { m ->
                TextButton({ deck?.sleep(m); close() }, Modifier.widthIn(min = 104.dp)) {
                    Text(when (m) {
                        0 -> "关闭计时"
                        -1 -> "播完本章"
                        -2, -3, -5 -> "播完 ${-m} 章"
                        else -> "$m 分钟后"
                    })
                }
            }
        }
    }
}

@Composable
private fun StepControl(
    delta: Int, byChapter: Boolean, cueAvailable: Boolean, full: Boolean, step: (Boolean) -> Unit,
) {
    val chapter = full && byChapter
    val name = if (delta < 0) "上一" else "下一"
    val icon = if (delta < 0) Icons.Rounded.SkipPrevious else Icons.Rounded.SkipNext
    val label = name + if (chapter) "章" else "句"
    Box(
        Modifier.size(48.dp).combinedClickable(
            role = Role.Button,
            enabled = full || cueAvailable,
            onLongClickLabel = name + if (chapter) "句" else "章",
            onLongClick = if (full) ({ step(!chapter) }) else null,
            onClick = { step(chapter) },
        ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, tint = colors.onSurface.copy(alpha = if (chapter || cueAvailable) 1f else .4f))
    }
}
