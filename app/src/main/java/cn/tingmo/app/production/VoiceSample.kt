package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

internal data class BookSample(val plan: PageListenPlan, val text: String)

// Before script analysis, quotes are only a hint. Never send text just to choose a passage.
internal fun sampleRanges(units: List<Segment>, lines: List<Cue>): List<IntRange> {
    val candidates =
        units.indices.map { start ->
            var end = start
            var chars = units[start].text.length
            while (
                end < minOf(start + 7, units.lastIndex) && chars + units[end + 1].text.length <= 180
            ) {
                chars += units[++end].text.length
            }
            val roles = mutableSetOf<String>()
            var quoted = 0
            for (i in start..end) {
                val role = lines.getOrNull(i)?.role
                if (role != null && role != NARRATOR) roles += role
                if (role?.let { it != NARRATOR } ?: units[i].quoted) quoted++
            }
            val mixed = quoted in 1..(end - start)
            val score =
                roles.size.coerceAtMost(3) * 300 +
                    (if (mixed) 600 else 0) +
                    quoted.coerceAtMost(2) * 100 +
                    chars.coerceAtMost(180)
            (start..end) to score
        }
    val choices = mutableListOf<IntRange>()
    for ((range, _) in candidates.sortedByDescending { it.second }) {
        if (choices.none { it.first <= range.last && range.first <= it.last }) choices += range
        if (choices.size == 5) break
    }
    return choices
}

internal fun Library.voiceSamples(id: Long): List<BookSample> {
    val chapter = chapter(id) ?: error("章节不存在")
    val saved = lines(id)
    val units = scriptUnits(chapter, saved)
    require(units.isNotEmpty()) { "本章没有可朗读文本" }
    check(saved.size <= units.size && saved.indices.all { saved[it].text == units[it].text }) {
        "分段规则已改变，请先核对旧台本"
    }
    return sampleRanges(units, saved).map { range ->
        val plan = listenPlan(chapter, saved, units, range.first, units[range.last].id)
        BookSample(plan, range.joinToString("\n") { units[it].text })
    }
}

@Composable
internal fun ColumnScope.VoiceSamplePicker(
    vm: Reader,
    initial: Chapter,
    chapters: List<Chapter>,
) {
    val available = remember(chapters) { chapters.filter { it.chars > 0 } }
    var chapterId by remember { mutableLongStateOf(initial.id) }
    val index = available.indexOfFirst { it.id == chapterId }
    if (index < 0) {
        LaunchedEffect(initial.id) { chapterId = initial.id }
        return
    }
    key(chapterId) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Act(Icons.Rounded.ChevronLeft, "上一章", index > 0) { chapterId = available[index - 1].id }
            Heading(available[index].title, Modifier.weight(1f), size = 16)
            Act(Icons.Rounded.ChevronRight, "下一章", index < available.lastIndex) {
                chapterId = available[index + 1].id
            }
        }
        key(available[index]) {
            val result by
                produceState<Result<List<BookSample>>?>(null) {
                    value =
                        try {
                            Result.success(vm.io { vm.db.voiceSamples(chapterId) })
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Result.failure(e)
                        }
                }
            var choice by remember { mutableIntStateOf(0) }
            val samples = result?.getOrNull()
            if (result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (samples == null) Hint(result?.exceptionOrNull()?.message ?: "无法选段")
            else {
                val sample = samples[choice]
                val plan = sample.plan
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Hint("${plan.sampleRange} · 已配 ${plan.reuse} 句", Modifier.weight(1f))
                    if (samples.size > 1)
                        TextButton({ choice = (choice + 1) % samples.size }) {
                            Text("换一段")
                        }
                }
                var expanded by remember(sample) { mutableStateOf(false) }
                var long by remember(sample) { mutableStateOf(false) }
                Surface(
                    onClick = { expanded = !expanded },
                    enabled = long,
                    color = colors.surfaceContainer,
                    shape = small,
                ) {
                    Row(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(
                            sample.text,
                            Modifier.weight(1f),
                            maxLines = if (expanded) Int.MAX_VALUE else 4,
                            overflow = TextOverflow.Ellipsis,
                            onTextLayout = { if (!expanded) long = it.hasVisualOverflow },
                        )
                        if (long)
                            Icon(
                                if (expanded) Icons.Rounded.ExpandLess
                                else Icons.Rounded.ExpandMore,
                                if (expanded) "收起试配原文" else "展开试配原文",
                                tint = colors.primary,
                            )
                    }
                }
                val cached = plan.missing == 0
                if (cached) Hint("已有完整录音，直接播放。")
                else {
                    Hint(if (vm.production.solo) "当前使用单音色。" else "多角色配音 · 正式制作会沿用这段录音。")
                    if (!vm.production.solo && plan.needsScript)
                        Hint("首次需分析整章台本，语音只合成所选段落。确认用量后才会提交。")
                }
                MainButton(
                    if (cached) "播放样片" else "查看试配用量",
                    Modifier.fillMaxWidth(),
                    !vm.working,
                    Icons.Rounded.Headphones,
                ) {
                    if (cached) vm.playPage(plan, false)
                    else
                        vm.prepare(listOf(plan.chapter), listen = true, expand = false, page = plan)
                }
            }
        }
    }
}
