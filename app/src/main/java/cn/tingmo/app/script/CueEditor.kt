package cn.tingmo.app

import android.media.MediaPlayer
import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlin.math.roundToInt
import kotlinx.coroutines.*

@Composable
private fun PickCueValue(label: String, value: String, choices: List<String>, set: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            { open = true },
            enabled = choices.isNotEmpty(),
            shape = small,
            contentPadding = PaddingValues(horizontal = 10.dp),
        ) {
            Text(
                value,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, false),
            )
            Icon(Icons.Rounded.ArrowDropDown, label, Modifier.size(18.dp))
        }
        DropdownMenu(open, { open = false }, Modifier.heightIn(max = 300.dp)) {
            choices.forEachIndexed { i, name ->
                DropdownMenuItem(
                    { Text(name) },
                    {
                        open = false
                        set(i)
                    },
                )
            }
        }
    }
}

@Composable
internal fun CueEditor(
    vm: Reader, c: Chapter, l: Cue, people: List<Actor> = vm.data.people, close: () -> Unit,
) {
    val pronunciation by
        produceState(vm.options, c.book, vm.options, vm.textRevision) {
            value = vm.io { vm.db.forVolume(c.book, vm.options) }
        }
    val filters by
        produceState(emptyList<TextRule>(), c.book, vm.textRevision) {
            value = vm.io { vm.db.filters(c.book) }
        }
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            Modifier.padding(14.dp).widthIn(max = 560.dp).fillMaxWidth().imePadding(),
            color = colors.surface,
            shape = regular,
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                var line by remember { mutableStateOf(l) }
                var redo by remember { mutableStateOf(false) }
                val roles = people.map { it.name }
                var annotation by
                    remember(l) {
                        mutableStateOf(
                            l.hints.readings.joinToString("\n") { "${it.first}=${it.second}" }
                        )
                    }
                val choices =
                    remember(l.text) {
                        l.text.indices
                            .filter { i -> i < l.text.lastIndex && l.text[i] in "，。、；：？！…,.!?;:" }
                            .map { it + 1 }
                    }
                val readings =
                    remember(annotation, l.text) {
                        runCatching {
                            Script.dictionary(annotation).also { list ->
                                require(list.all { it.first in l.text }) { "注音词必须在原文中" }
                                require(
                                    list.size <= 16 &&
                                        list.distinctBy { it.first }.size == list.size
                                ) {
                                    "每句最多 16 个不同的词"
                                }
                            }
                        }
                    }
                val target = c.listeningLanguage.target(line.role)
                val draft =
                    l.dub?.takeIf {
                        line.role == l.role && it.target == target && line.speech.isBlank()
                    }
                val effective =
                    line.copy(
                        dub = draft,
                        hints =
                            line.hints.copy(readings = readings.getOrNull() ?: line.hints.readings),
                    )
                var expanded by remember { mutableStateOf(false) }
                val preview = runCatching {
                    vm.options.provider.input(filters.forSpeech(effective), pronunciation)
                }
                val valid = readings.isSuccess && preview.isSuccess && !vm.working
                val changed = effective.copy(dub = l.dub) != l || redo
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading("修订第 ${l.id} 句", Modifier.weight(1f), 19)
                    Act(Icons.Rounded.Close, "关闭", click = close)
                }
                Column(
                    Modifier.weight(1f, false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(l.text, fontSize = 16.sp, lineHeight = 24.sp)
                    RecordingVersions(vm, c, l, close)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.weight(1f)) {
                            PickCueValue("说话人", line.role, roles) {
                                line = line.copy(role = roles[it])
                            }
                        }
                        if (target.isNotEmpty() && line.speech.isBlank())
                            Hint("跟随本书 · " + target.zh())
                        else
                            PickCueValue("朗读语种", line.lang.zh(), languages.map { it.zh() }) {
                                line = line.copy(lang = languages[it])
                            }
                    }
                    OutlinedTextField(
                        line.speech,
                        {
                            val lang =
                                if (line.speech.isBlank() && target.isNotEmpty()) target
                                else line.lang
                            line = line.copy(speech = it.take(1000), lang = lang)
                        },
                        Modifier.fillMaxWidth(),
                        label = {
                            Text(
                                if (c.listeningLanguage.enabled) "手工朗读稿 · 留空跟随本书"
                                else "手工朗读稿 · 留空读原文"
                            )
                        },
                        minLines = 2,
                        maxLines = 5,
                    )
                    if (line.speech.isBlank() && target.isNotEmpty() && draft == null)
                        Hint("制作时翻译成" + target.zh())
                    else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Hint("实际朗读稿", Modifier.weight(1f))
                            if (draft != null)
                                TextButton({
                                    line = line.copy(speech = draft.words, lang = draft.target)
                                }) {
                                    Text("用译稿修订")
                                }
                        }
                        Text(
                            preview.getOrNull() ?: "请填写有效的朗读内容",
                            fontSize = 16.sp,
                            lineHeight = 24.sp,
                            color = colors.primary,
                        )
                    }
                    HorizontalDivider()
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { expanded = !expanded }
                            .heightIn(min = 46.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Heading("语气与停顿", Modifier.weight(1f), 15)
                        if (!expanded)
                            Hint(
                                moods[line.mood] +
                                    if (line.pause > 0) " · ${line.pause/10f} 秒" else ""
                            )
                        Icon(
                            if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            null,
                        )
                    }
                    if (expanded) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Hint("情绪", Modifier.weight(1f))
                            PickCueValue("情绪", moods[line.mood], moods) {
                                line = line.copy(mood = it)
                            }
                        }
                        if (vm.options.usesHub) Hint(vm.options.hub.model.hint)
                        if (vm.options.supportsLineRate) {
                            Hint("相对语速 · ${line.hints.rate}%")
                            InkSlider(
                                line.hints.rate.toFloat(),
                                {
                                    line =
                                        line.copy(hints = line.hints.copy(rate = it.roundToInt()))
                                },
                                valueRange = 80f..120f,
                                steps = 7,
                            )
                        } else if (
                            !vm.options.externalVoice &&
                                "{{mood}}" !in vm.options.template
                        )
                            Hint("当前模板只应用停顿和注音，情绪标注保留在台本中。")
                        Hint("句末额外停顿   ${line.pause/10f} 秒")
                        if (vm.options.usesFish) Hint("Fish Audio 将句中和句末停顿换成短停或长停，时长由模型决定。")
                        InkSlider(
                            line.pause.toFloat(),
                            { line = line.copy(pause = it.roundToInt()) },
                            valueRange = 0f..30f,
                            steps = 29,
                        )
                        if (line.speech.isBlank() && target.isEmpty()) {
                            if (line.lang == "Chinese") {
                                OutlinedTextField(
                                    annotation,
                                    { annotation = it.take(500) },
                                    Modifier.fillMaxWidth(),
                                    minLines = 1,
                                    maxLines = 5,
                                    isError = readings.isFailure,
                                    label = { Text("本句注音 · 原词=拼音") },
                                )
                                if (readings.isFailure)
                                    Hint(
                                        readings.exceptionOrNull()?.message.orEmpty(),
                                        tint = colors.error,
                                    )
                            }
                            if (choices.isNotEmpty()) {
                                Section("句中停顿")
                                var at by remember {
                                    mutableIntStateOf(
                                        l.hints.pauses.firstOrNull()?.first ?: choices.first()
                                    )
                                }
                                Chips(
                                    choices.map { pos ->
                                        l.text.substring(maxOf(0, pos - 6), pos) +
                                            (if (line.hints.pauses.any { it.first == pos }) " ✓"
                                            else "")
                                    },
                                    choices.indexOf(at),
                                ) {
                                    at = choices[it]
                                }
                                val ticks =
                                    line.hints.pauses.firstOrNull { it.first == at }?.second ?: 0
                                Hint("此处额外停顿  ${ticks/10f} 秒")
                                InkSlider(
                                    ticks.toFloat(),
                                    { f ->
                                        val v = f.roundToInt()
                                        val updated =
                                            (line.hints.pauses.filterNot { it.first == at } +
                                                    listOfNotNull(if (v > 0) at to v else null))
                                                .sortedBy { it.first }
                                        line = line.copy(hints = line.hints.copy(pauses = updated))
                                    },
                                    valueRange = 0f..9f,
                                    steps = 8,
                                )
                            }
                        }
                    }
                    if (readings.isFailure && !expanded) Hint("展开语气与停顿，检查注音", tint = colors.error)
                    if (l.clip.isNotBlank()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(redo, { redo = it })
                            Text("清除本句音频")
                        }
                        Hint(if (redo) "单独保存修订将清除本句录音和旧版。" else "保存并配音成功后才替换录音。仅保存改稿会保留旧版供试听和恢复。")
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (c.total > 0 && c.total == c.marked && !c.languageConflict)
                        OutlinedButton(
                            {
                                close()
                                vm.prepare(listOf(c), only = l.id, edit = CueRevision(l, effective))
                            },
                            Modifier.weight(1f).heightIn(min = 48.dp),
                            enabled = valid,
                            shape = small,
                            contentPadding = PaddingValues(6.dp),
                        ) {
                            Text(if (changed) "保存并配音" else if (l.clip.isBlank()) "本句配音" else "重配本句")
                        }
                    MainButton("保存修订", Modifier.weight(1f), valid && changed) {
                        val force = redo
                        val cfg = pronunciation
                        vm.change(c.book, { vm.db.edit(c.id, effective, force, cfg) }, close)
                    }
                }
            }
        }
    }
}

@Composable
internal fun RecordingVersions(vm: Reader, chapter: Chapter, current: Cue, close: () -> Unit) {
    val previous by
        produceState<Cue?>(null, chapter.id, current) {
            value = vm.io { vm.db.previousRecording(chapter.id, current.id) }
        }
    val old = previous ?: return
    var restore by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf<MediaPlayer?>(null) }
    var clip by remember { mutableStateOf("") }
    fun stop() {
        playing?.release()
        playing = null
        clip = ""
    }
    DisposableEffect(Unit) { onDispose { stop() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { stop() }
    fun listen(cue: Cue) {
        val same = clip == cue.clip
        stop()
        if (same) return
        vm.speech.pause()
        vm.app.deck?.pause()
        try {
            val p = MediaPlayer()
            playing = p
            clip = cue.clip
            p.setOnCompletionListener { if (playing === it) stop() }
            p.setOnErrorListener { media, _, _ ->
                if (playing === media) {
                    stop()
                    vm.say("无法播放这段录音")
                }
                true
            }
            p.setOnPreparedListener { if (playing === it) it.start() }
            val source = vm.db.recording(cue.clip)
            source.file.inputStream().use { p.setDataSource(it.fd, source.start, source.size) }
            p.prepareAsync()
        } catch (_: Exception) {
            stop()
            vm.say("无法播放这段录音")
        }
    }
    Hint("上版 · ${old.role} · ${old.transcript}", limit = 2)
    Row {
        TextButton({ listen(old) }) { Text(if (clip == old.clip) "停止上版" else "试听上版") }
        if (current.clip.isNotBlank() && current.clip != old.clip)
            TextButton({ listen(current) }) { Text(if (clip == current.clip) "停止当前" else "试听当前") }
        TextButton(
            {
                stop()
                restore = true
            },
            enabled = !vm.working,
        ) {
            Text("恢复上版")
        }
    }
    if (restore)
        Confirm("恢复上版？", "将用上版台词和录音替换当前版本，未保存的编辑会丢弃。已产生的用量不变。", "恢复", { restore = false }) {
            vm.change(chapter.book, { vm.db.restoreRecording(chapter.id, old) }, close)
        }
}
