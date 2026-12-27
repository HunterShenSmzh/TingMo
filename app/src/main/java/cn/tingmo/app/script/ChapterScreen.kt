package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

@Composable
fun ChapterScreen(vm: Reader) {
    val data = vm.data
    val c = data.ch!!
    val work by vm.app.active.collectAsStateWithLifecycle()
    var edit by remember { mutableStateOf<Cue?>(null) }
    val target = vm.route.cue
    var opened by remember(c.id, target) { mutableStateOf(false) }
    LaunchedEffect(c.id, target) {
        if (target > 0 && !opened && c.id == vm.route.chapter) {
            opened = true
            edit = data.lines.firstOrNull { it.id == target }
            if (edit == null) vm.say("台本已变化，找不到这句台词")
        }
    }
    var reset by remember { mutableStateOf(false) }
    var original by rememberSaveable { mutableStateOf(false) }
    val flags = remember(data.lines, data.people) { CueReview.reasons(data.lines, data.people) }
    var review by rememberSaveable(c.id) { mutableStateOf(false) }
    val pieces = remember(data.body) { data.body.lines().flatMap { it.chunked(1600) } }
    val ready = c.ready > 0
    var removeAudio by remember(c.id) { mutableStateOf(false) }
    if (removeAudio)
        Confirm(
            "清除本章音频？",
            "保留台本、角色和修订。需另行配音，可能产生费用。",
            "清除音频",
            { removeAudio = false },
        ) {
            vm.change(c.book, { vm.db.clearChapterAudio(c.id) })
            removeAudio = false
        }
    Bar(c.title, vm::back) {
        ThemeButton(vm)
        Act(Icons.Rounded.AutoStories, "阅读正文") { vm.read(data.book!!, c.id) }
        if (c.marked > 0) Act(Icons.Rounded.RestartAlt, "重置台本") { reset = true }
    }
    if (reset)
        Confirm("重置本章台本？", "会清除本章台词分配、人工修订和音频。原文和全书角色保留。", "重置", { reset = false }) {
            vm.change(c.book, { vm.db.reset(c.id) })
            reset = false
        }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = pagePadding,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading(if (c.marked > 0 && !original) "配音台本" else "章节原文", Modifier.weight(1f))
                    Hint(
                        if (c.done) c.duration.clock() else c.displayStatus(work),
                        tint = colors.primary,
                    )
                }
                if (c.total > 0 && !c.done) {
                    if (c.marked < c.total)
                        LinearProgressIndicator(
                            progress = { c.marked.toFloat() / c.total },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    else if (ready)
                        LinearProgressIndicator(
                            progress = { c.ready.toFloat() / c.total },
                            modifier = Modifier.fillMaxWidth(),
                        )
                }
                if (ready)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Hint(
                            "已有音频 · " + c.recordedLanguage.title + " · " + c.engineLabel,
                            Modifier.weight(1f),
                            colors.secondary,
                        )
                        if (c.languageConflict || !c.sameEngine(vm.options))
                            TextButton(
                                { removeAudio = true },
                                enabled = !vm.working,
                                contentPadding = PaddingValues(horizontal = 4.dp),
                            ) {
                                Text("清除音频", color = colors.error)
                            }
                    }
                LanguageChoice(vm, c)
                TextButton(
                    { vm.go(Screen.Cast, c.book) },
                    Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Icon(Icons.Rounded.PeopleOutline, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(7.dp))
                    Text("角色与音色")
                    Spacer(Modifier.weight(1f))
                    Icon(Icons.Rounded.ChevronRight, null, Modifier.size(18.dp))
                }
                if (c.error.isNotBlank()) Hint(c.error, tint = colors.error)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (ready)
                        MainButton(
                            if (c.done) "播放本章" else "试听",
                            Modifier.weight(1f),
                            icon = Icons.Rounded.PlayArrow,
                        ) {
                            vm.play(
                                c.id,
                                if (c.done) 0 else data.lines.first { it.clip.isNotBlank() }.id,
                            )
                        }
                    if (!c.done && !c.languageConflict)
                        MainButton(
                            if (ready) "继续配音" else "开始配音",
                            Modifier.weight(1f),
                            c.queue == 0,
                        ) {
                            vm.prepare(listOf(c))
                        }
                    if (
                        !ready &&
                            (c.marked < c.total || c.total == 0 || c.listeningLanguage.enabled)
                    )
                        OutlinedButton(
                            { vm.prepare(listOf(c), 1) },
                            Modifier.weight(1f).heightIn(min = 48.dp),
                            enabled = c.queue == 0,
                            shape = small,
                        ) {
                            Text(if (c.listeningLanguage.enabled) "仅生成译稿" else "仅生成台本")
                        }
                }
                if (!c.done && c.queue == 0 && !c.languageConflict)
                    OutlinedButton(
                        { vm.prepare(listOf(c), listen = true) },
                        Modifier.fillMaxWidth(),
                        shape = small,
                    ) {
                        Icon(Icons.Rounded.Headphones, null)
                        Spacer(Modifier.width(8.dp))
                        Text("边配边听")
                    }
                if (c.marked > 0)
                    TextButton({ original = !original }) {
                        Text(if (original) "查看台本" else "查看原文")
                    }
            }
        }
        if (original || c.marked == 0) {
            items(pieces) { p -> Text(p, fontSize = 18.sp, lineHeight = 31.sp) }
        } else {
            if (flags.isNotEmpty())
                item {
                    FilterChip(
                        selected = review,
                        onClick = { review = !review },
                        label = { Text(if (review) "显示全部" else "只看建议核对 · ${flags.size} 句") },
                    )
                }
            items(
                if (review && flags.isNotEmpty()) data.lines.filter { it.id in flags }
                else data.lines,
                key = { it.id },
            ) { l ->
                Surface(onClick = { edit = l }, shape = regular, color = colors.surface) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Hint(l.id.toString().padStart(2, '0'), Modifier.padding(end = 10.dp))
                            Hint(
                                "${l.role} · ${moods[l.mood]}" +
                                    (if (l.pause > 0) " · 停 ${l.pause/10f}s" else "") +
                                    (if (l.speech.isNotBlank()) " · 已修订" else ""),
                                Modifier.weight(1f),
                                if (l.role == NARRATOR) colors.secondary else colors.primary,
                            )
                            if (l.clip.isNotBlank())
                                Act(Icons.Rounded.PlayCircle, "从此句试听") { vm.play(c.id, l.id) }
                            Icon(
                                Icons.Rounded.Edit,
                                "修订第 ${l.id} 句",
                                Modifier.size(16.dp),
                                tint = colors.onSurfaceVariant,
                            )
                        }
                        flags[l.id]?.let { Hint(it, tint = colors.secondary) }
                        Text(l.text, fontSize = 17.sp, lineHeight = 27.sp)
                        if (l.dub != null && l.speech.isBlank()) {
                            Text(
                                l.dub.target.zh() + " · " + l.dub.words,
                                Modifier.padding(top = 5.dp),
                                color = colors.primary,
                                fontSize = 16.sp,
                                lineHeight = 25.sp,
                            )
                        } else if (l.speech.isNotBlank())
                            Hint(l.lang.zh() + " · " + l.speech, tint = colors.primary)
                        if (
                            l.speech.isBlank() &&
                                l.dub == null &&
                                (l.hints.pauses.isNotEmpty() ||
                                    (l.lang == "Chinese" && l.hints.readings.isNotEmpty()))
                        ) {
                            Hint(
                                listOfNotNull(
                                        l.hints.pauses
                                            .takeIf { it.isNotEmpty() }
                                            ?.let { "句中停顿 ${it.size} 处" },
                                        l.hints.readings
                                            .takeIf { it.isNotEmpty() && l.lang == "Chinese" }
                                            ?.joinToString("，") { "${it.first} ${it.second}" },
                                    )
                                    .joinToString("  ·  "),
                                Modifier.padding(top = 6.dp),
                                colors.primary,
                            )
                        }
                    }
                }
            }
        }
    }
    edit?.let { l -> CueEditor(vm, c, l) { edit = null } }
}
