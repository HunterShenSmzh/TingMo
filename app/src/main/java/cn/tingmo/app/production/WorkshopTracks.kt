package cn.tingmo.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException

private data class ChapterTracks(
    val lines: List<Cue>,
    val events: List<SoundEvent>,
    val source: PlanSource?,
)

internal enum class TrackLane(val tag: String, val label: String, val icon: ImageVector) {
    ACTION("shots", "动作", Icons.Rounded.GraphicEq),
    MUSIC("music", "配乐", Icons.Rounded.MusicNote),
    AMBIENCE("beds", "环境", Icons.Rounded.Air),
    ACCENT("stings", "短音", Icons.Rounded.Bolt),
}

internal val SoundEvent.lane get() = TrackLane.entries.first { it.tag == kind }

internal class TrackLibrary(manager: Immersion) {
    val clips = buildMap<TrackLane, Map<String, String>> {
        val effects = manager.effects
        put(TrackLane.ACTION, manager.personalNames(SoundPack.EFFECTS) + effects.names.filterKeys { it !in effects.loops && it !in effects.stings })
        put(TrackLane.MUSIC, manager.songs())
        put(TrackLane.AMBIENCE, sceneNames.filterKeys { manager.file(it) != null } +
            effects.names.filterKeys { it in effects.loops })
        put(TrackLane.ACCENT, effects.names.filterKeys { it in effects.stings })
    }.filterValues { it.isNotEmpty() }

    fun name(e: SoundEvent) = clips[e.lane]?.get(e.id) ?: "素材未安装"
}

/** Audition one installed sample at a time, without touching the narration or its playhead. */
internal class TrackAudition(
    app: android.content.Context,
    private val manager: Immersion = app.immersion,
) : AutoCloseable {
    private val output = ActionOutput(app)
    private var player: ActionClip? = null
    private var token: Any? = null
    private var current by mutableStateOf("")

    fun stop() {
        token = null
        player?.close()
        player = null
        current = ""
    }

    override fun close() {
        stop()
        output.close()
    }

    @Composable
    fun Button(id: String, title: String, level: Float = .5f) {
        val playing = current == id
        val file = manager.file(id)
        Act(
            if (playing) Icons.Rounded.StopCircle else Icons.Rounded.PlayCircle,
            if (playing) "停止试听" else "试听$title",
            enabled = file != null,
        ) {
            stop()
            if (!playing && file != null) {
                val ticket = Any()
                current = id
                token = ticket
                player = output.play(file, level) { if (token === ticket) stop() }
            }
        }
    }
}

@Composable
internal fun WorkshopTracks(vm: Reader, book: Book, chapters: List<Chapter>, make: () -> Unit) {
    val manager = vm.app.immersion
    val revision by manager.revision.collectAsStateWithLifecycle()
    val packs by manager.status.collectAsStateWithLifecycle()
    val library = remember(revision) { TrackLibrary(manager) }
    var settings by remember { mutableStateOf(false) }
    if (settings) ImmersionDialog(manager, vm.options) { settings = false }
    var personal by rememberSaveable { mutableStateOf(false) }
    if (personal) PersonalDialog(manager) { personal = false }
    val ready = chapters.filter { it.scripted }
    if (ready.isEmpty() || library.clips.isEmpty()) {
        Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            when {
                packs.values.any { it.busy } -> LinearProgressIndicator()
                library.clips.isEmpty() -> {
                    Hint("可导入自己的音乐和音效，也可安装资源包")
                    OutlinedButton({ personal = true }) { Text("我的配乐与音效") }
                    TextButton({ settings = true }) { Text("配置沉浸音效") }
                }
                else -> {
                    Hint("本书还没有完成的台本")
                    TextButton(make) { Text("前往制作") }
                }
            }
        }
        return
    }

    var selected by rememberSaveable(book.id) {
        mutableLongStateOf(
            listOf(vm.route.chapter, book.chapter, book.reading)
                .firstOrNull { id -> ready.any { it.id == id } } ?: ready.first().id
        )
    }
    val index = ready.indexOfFirst { it.id == selected }.coerceAtLeast(0)
    val chapter = ready[index]
    var choosing by remember { mutableStateOf(false) }
    if (choosing) {
        TrackSearch("选择章节", "章节名或序号", ready, index,
            { item, query -> item.title.contains(query, true) || item.no == query.toIntOrNull() },
            { it.title }, { choosing = false }) {
            selected = it.id
            choosing = false
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Act(Icons.Rounded.ChevronLeft, "上一章", index > 0) { selected = ready[index - 1].id }
        Row(
            Modifier.weight(1f).clickable { choosing = true }.heightIn(min = 48.dp)
                .semantics { contentDescription = "选择章节" },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Heading(chapter.title, Modifier.weight(1f, fill = false), size = 16, limit = 1)
            Icon(Icons.Rounded.ArrowDropDown, null, tint = colors.onSurfaceVariant)
        }
        Act(Icons.Rounded.ChevronRight, "下一章", index < ready.lastIndex) {
            selected = ready[index + 1].id
        }
    }
    key(chapter.id) {
        val audition = remember { TrackAudition(vm.app) }
        DisposableEffect(audition) { onDispose { audition.close() } }
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) { audition.stop() }
        TrackTimeline(vm, chapter, library, audition) {
            audition.stop()
            settings = true
        }
    }
}

@Composable
private fun TrackTimeline(
    vm: Reader,
    chapter: Chapter,
    library: TrackLibrary,
    audition: TrackAudition,
    configure: () -> Unit,
) {
    val manager = vm.app.immersion
    val director = manager.director
    val revision by director.revision.collectAsStateWithLifecycle()
    val settings by manager.settings.collectAsStateWithLifecycle()
    val status by director.status.collectAsStateWithLifecycle()
    val state = status[chapter.id].orEmpty()
    var error by remember { mutableStateOf("") }
    var content by remember { mutableStateOf<ChapterTracks?>(null) }
    LaunchedEffect(revision, chapter, library, settings.directed) {
        error = ""
        try {
            content = vm.io {
                val lines = vm.db.lines(chapter.id)
                check(lines.isNotEmpty() && lines.size == chapter.total) { "章节已更新，请重新选择" }
                val cached = director.cachedSource(chapter, lines, settings.directed)
                val plan = cached?.second ?: director.editable(chapter, lines, settings.directed)
                val events = plan.events.sortedWith(compareBy({ it.line }, {
                    val line = lines[it.line]
                    val duration = line.duration.takeIf { ms -> ms > 0 } ?: (line.text.length * 230L + 300L)
                    it.fraction * duration + it.offset
                }))
                ChapterTracks(lines, events, cached?.first)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            content = null
            error = e.userMessage()
        }
    }
    if (error.isNotBlank()) {
        Hint(error, Modifier.padding(20.dp), colors.error)
        return
    }
    val data = content
    if (data == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }

    var editing by remember { mutableStateOf<SoundEvent?>(null) }
    var adding by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(false) }
    fun edit(e: SoundEvent?) {
        audition.stop()
        adding = e == null
        editing = e
    }
    if (adding || editing != null) {
        // Keep the original script and event list until the user commits this edit.
        val original = remember { data }
        val selected = editing
        TrackEventDialog(
            original.lines, original.events, selected, library, manager, audition,
            close = {
                adding = false
                editing = null
            },
            save = { plan -> vm.io { director.saveEdits(chapter, original.lines, plan) } },
        )
    }
    if (restoring) {
        Confirm("恢复自动音效？", "本章的手动修改将被移除，保留原有录音。", "恢复",
            { restoring = false }) {
            restoring = false
            vm.run("恢复自动音效") { vm.io { director.discardEdits(chapter, data.lines) } }
        }
    }
    val busy = state == "编排中"
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val mode = when {
            busy -> "编排中"
            data.source == PlanSource.MANUAL -> "手动"
            data.source == PlanSource.MODEL -> "AI 编排"
            else -> "本地"
        }
        Hint("$mode · ${data.events.size} 处", Modifier.weight(1f), limit = 1)
        if (data.source == PlanSource.MANUAL)
            Act(Icons.Rounded.Restore, "恢复自动音效", vm.busy.isBlank()) {
                audition.stop()
                restoring = true
            }
        else if (data.source != PlanSource.MODEL && settings.arrange && !busy)
            TextButton({ director.arrange(chapter) }) { Text("AI 编排") }
        Act(Icons.Rounded.Tune, "配置沉浸音效", click = configure)
        FilledTonalButton(
            { edit(null) }, enabled = !busy, shape = small,
            contentPadding = PaddingValues(horizontal = 12.dp),
        ) {
            Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
            Text("添加音效")
        }
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    else if (state.isNotBlank() && PlanSource.entries.none { it.label == state })
        Hint(state, Modifier.padding(horizontal = 20.dp), tint = colors.error)
    if (data.events.any { library.clips[it.lane]?.containsKey(it.id) != true })
        Hint("有素材未安装，可重新导入或点选替换。", Modifier.padding(horizontal = 18.dp))
    if (!settings.enabled) {
        TextButton(
            { if (settings.pureVoice) manager.pureVoice(false) else configure() },
            Modifier.padding(horizontal = 12.dp),
        ) {
            Text(if (settings.pureVoice) "退出纯人声" else "开启沉浸音效")
            Icon(Icons.Rounded.ChevronRight, null)
        }
    }
    LazyColumn(contentPadding = pagePadding, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (data.events.isEmpty() && !busy) item { Hint("本章暂无音效") }
        items(data.events) { event ->
            val title = library.name(event)
            val line = data.lines[event.line]
            val music = event.lane == TrackLane.MUSIC
            Surface({ edit(event) }, enabled = !busy, shape = regular, color = colors.surface) {
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp, top = 9.dp, bottom = 9.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = small, color = if (music) colors.tertiaryContainer else colors.primaryContainer) {
                        Icon(event.lane.icon, event.lane.label, Modifier.padding(9.dp).size(21.dp),
                            tint = if (music) colors.onTertiaryContainer else colors.onPrimaryContainer)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Heading(title, size = 16, limit = 1)
                        Hint("第 ${line.id} 句 · ${line.text}", limit = 1)
                    }
                    audition.Button(event.id, title, event.level * .5f)
                    Icon(Icons.Rounded.ChevronRight, "编辑音效", tint = colors.onSurfaceVariant)
                }
            }
        }
    }
}
