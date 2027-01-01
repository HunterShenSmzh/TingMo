package cn.tingmo.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun <T> TrackSearch(
    title: String,
    hint: String,
    choices: List<T>,
    selected: Int,
    match: (T, String) -> Boolean,
    name: (T) -> String,
    close: () -> Unit,
    preview: (@Composable (T) -> Unit)? = null,
    choose: (T) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val search = query.trim()
    val results = if (search.isEmpty()) choices else choices.filter { match(it, search) }
    val current = choices.getOrNull(selected)
    Modal(title, close) {
        OutlinedTextField(
            query, { query = it.take(72) }, Modifier.fillMaxWidth(), singleLine = true,
            shape = small, placeholder = { Text(hint) },
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            trailingIcon = {
                if (query.isNotEmpty()) Act(Icons.Rounded.Close, "清空") { query = "" }
            },
        )
        if (results.isEmpty()) Hint("没有匹配结果")
        else key(search) {
            val scroll = rememberLazyListState(
                initialFirstVisibleItemIndex = (results.indexOf(current) - 2).coerceAtLeast(0)
            )
            LazyColumn(Modifier.heightIn(max = 348.dp), state = scroll) {
                items(results) { item ->
                    Row(
                        Modifier.fillMaxWidth().clickable { choose(item) }.heightIn(min = 48.dp)
                            .padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(name(item), Modifier.weight(1f), maxLines = 3,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            color = if (current == item) colors.primary else colors.onSurface)
                        if (current == item) Icon(Icons.Rounded.Check, "已选", tint = colors.primary)
                        preview?.invoke(item)
                    }
                }
            }
        }
    }
}

/** The original reference, not a position in a sorted list, identifies the event being edited. */
internal fun replaceSound(
    events: List<SoundEvent>,
    original: SoundEvent?,
    updated: SoundEvent?,
): DirectorPlan {
    val edits = events.toMutableList()
    if (original != null) {
        val index = edits.indexOfFirst { it === original }
        check(index >= 0) { "编排已变化，请重新选择" }
        edits.removeAt(index)
    }
    if (updated != null) edits.add(updated)
    return DirectorPlan(edits.sortedWith(compareBy({ it.line }, { it.fraction }, { it.offset })))
}

private enum class TrackPicker { LINE, SOUND }

@Composable
internal fun TrackEventDialog(
    lines: List<Cue>,
    events: List<SoundEvent>,
    original: SoundEvent?,
    library: TrackLibrary,
    manager: Immersion,
    audition: TrackAudition,
    close: () -> Unit,
    save: suspend (DirectorPlan) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val lanes = library.clips.keys.toList()
    var kind by remember { mutableStateOf(original?.lane ?: lanes.first()) }
    var id by remember { mutableStateOf(original?.id.orEmpty()) }
    var line by remember { mutableIntStateOf(original?.line ?: 0) }
    var fraction by remember { mutableDoubleStateOf(original?.fraction ?: 0.0) }
    var offset by remember { mutableLongStateOf(original?.offset ?: 0L) }
    var span by remember { mutableLongStateOf(original?.span?.takeIf { it > 0 } ?: 10000L) }
    var depth by remember { mutableIntStateOf(original?.depth ?: 2) }
    var picker by remember { mutableStateOf<TrackPicker?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val title = library.clips[kind]?.get(id)
    val cue = lines[line]

    fun dismiss() {
        if (saving) return
        audition.stop()
        close()
    }
    fun commit(updated: SoundEvent?) {
        if (saving) return
        audition.stop()
        saving = true
        scope.launch {
            try {
                save(replaceSound(events, original, updated))
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.userMessage()
            } finally {
                saving = false
            }
        }
    }
    when (picker) {
        TrackPicker.LINE -> {
            TrackSearch("选择台词", "搜索句子序号或原文", lines, line,
                { item, q -> item.id == q.toIntOrNull() || item.text.contains(q, true) },
                { "第 ${it.id} 句 · ${it.text}" }, { picker = null }) {
                if (it != cue) {
                    line = lines.indexOf(it)
                    fraction = 0.0
                }
                picker = null
            }
            return
        }
        TrackPicker.SOUND -> {
            val files = library.clips[kind].orEmpty()
            val ids = files.keys.toList()
            val songs = manager.music.tracks
            fun back() {
                audition.stop()
                picker = null
            }
            TrackSearch("选择${kind.label}", if (kind == TrackLane.MUSIC) "搜索曲名或情绪" else "搜索音效",
                ids, ids.indexOf(id),
                { item, q ->
                    files.getValue(item).contains(q, true) || songs[item]?.mood?.contains(q) == true ||
                        songs[item]?.category?.contains(q) == true ||
                        (q == "长配" && (songs[item]?.seconds ?: 0) >= 120) ||
                        manager.effects.categories[item]?.contains(q) == true ||
                        manager.effects.descriptions[item]?.substringBefore("，非")?.contains(q) == true ||
                        manager.effects.tags[item]?.any { q in it } == true
                },
                { files.getValue(it) }, ::back,
                preview = { audition.Button(it, files.getValue(it)) }) {
                id = it
                back()
            }
            return
        }
        null -> Unit
    }

    if (deleting) {
        Confirm("删除这条音效？", "不会改动本句人声。", "删除", { deleting = false }) {
            deleting = false
            commit(null)
        }
    }
    Modal(if (original == null) "添加音效" else "编辑音效", ::dismiss) {
        if (lanes.size > 1 || kind !in lanes)
            Sections(lanes.map { it.label }, lanes.indexOf(kind), compact = true) {
                if (kind != lanes[it]) {
                    audition.stop()
                    kind = lanes[it]
                    id = ""
                    picker = TrackPicker.SOUND
                }
            }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(
                { audition.stop(); picker = TrackPicker.SOUND },
                Modifier.weight(1f),
                shape = small,
                enabled = kind in lanes,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Icon(kind.icon, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(title ?: "选择${kind.label}", Modifier.weight(1f), maxLines = 1)
                Icon(Icons.Rounded.ArrowDropDown, null)
            }
            if (title != null) audition.Button(id, title)
        }
        Surface(
            { audition.stop(); picker = TrackPicker.LINE },
            shape = small,
            color = colors.surfaceContainer,
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Hint("第 ${cue.id} 句 · ${cue.role}", Modifier.weight(1f), colors.secondary, 1)
                    Icon(Icons.Rounded.ChevronRight, "选择台词", tint = colors.onSurfaceVariant)
                }
                AnchorText(cue.text, fraction)
            }
        }
        if (cue.text.length > 1) {
            TrackControl("触发位置", "第 ${(fraction * cue.text.length).roundToInt() + 1} 字") {
                val last = cue.text.lastIndex
                InkSlider(
                    (fraction * cue.text.length).toFloat().coerceIn(0f, last.toFloat()),
                    { fraction = it.roundToInt().toDouble() / cue.text.length },
                    Modifier.weight(1f).semantics { contentDescription = "触发位置" },
                    valueRange = 0f..last.toFloat(),
                )
            }
        }
        TrackControl("微调", if (offset > 0) "+$offset ms" else "$offset ms") {
            InkSlider(offset.toFloat(), { offset = it.roundToInt().toLong() },
                Modifier.weight(1f).semantics { contentDescription = "微调" },
                valueRange = -1500f..1500f, steps = 59)
        }
        if (kind == TrackLane.AMBIENCE) {
            val maxSeconds = remember { (span / 1000).toInt().coerceIn(60, 3600) }
            TrackControl("持续", "${span / 1000} 秒") {
                InkSlider(
                    (span / 1000f).coerceIn(1f, maxSeconds.toFloat()),
                    { span = it.roundToInt() * 1000L },
                    Modifier.weight(1f).semantics { contentDescription = "持续时间" },
                    valueRange = 1f..maxSeconds.toFloat(),
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("强度", Modifier.padding(end = 10.dp))
            Sections(listOf("微弱", "轻", "中", "强"), 4 - depth, compact = true) { depth = 4 - it }
        }
        if (kind == TrackLane.ACTION || kind == TrackLane.MUSIC) PersonalEntry(manager)
        if (error.isNotEmpty()) Hint(error, tint = colors.error)
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (original != null) {
                Act(Icons.Rounded.DeleteOutline, "删除音效", !saving) { deleting = true }
                Spacer(Modifier.width(8.dp))
            }
            MainButton("保存", Modifier.weight(1f), enabled = title != null && !saving) {
                val length = if (kind == TrackLane.AMBIENCE) span else 0L
                commit(SoundEvent(kind.tag, id, line, fraction, offset, length, depth))
            }
        }
    }
}

@Composable
private fun TrackControl(label: String, value: String, slider: @Composable RowScope.() -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Hint(label)
        slider()
        Hint(value, tint = colors.primary)
    }
}

@Composable
private fun AnchorText(text: String, fraction: Double) {
    if (text.isBlank()) return
    val start = (fraction * text.length).roundToInt().coerceIn(text.indices)
    val end = (start + 4).coerceAtMost(text.length)
    val accent = colors.primary
    Text(
        buildAnnotatedString {
            if (start > 12) append("…")
            append(text.substring((start - 12).coerceAtLeast(0), start))
            withStyle(SpanStyle(color = accent)) { append(text.substring(start, end)) }
            append(text.substring(end, (end + 15).coerceAtMost(text.length)))
            if (end + 15 < text.length) append("…")
        },
        maxLines = 3,
    )
}
