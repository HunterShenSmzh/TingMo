package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*

internal data class WorkshopPlan(
    val draft: List<Chapter>,
    val audio: List<Chapter>,
    val gap: Chapter?,
    val mode: Int,
) {
    val targets
        get() = if (mode == 1) draft else audio
}

internal fun Options.narratorLabel(selected: String, voices: List<Voice>): String =
    when {
        narratorRef.isNotEmpty() -> "音色库旁白"
        autoFishSolo -> samples.primary.label
        usesFish -> fish.narrator().fishLabel()
        usesMimo -> if (mimo.mode == MiMoMode.PRESET) mimo.voice else mimo.mode.label
        usesCustom && tts.requiresAudio -> "参考音"
        usesCustom -> tts.voice.ifBlank { tts.label }
        usesHub && hub.reference.isNotBlank() -> "已选参考音"
        usesHub && autoHubReference -> "自动制样"
        usesHub -> hub.speaker.ifBlank { hub.model.defaultVoice }.ifBlank { hub.model.label }
        selected.isBlank() || selected == "@hub" -> "未选择单音色"
        else -> voices.firstOrNull { it.id == selected }?.name ?: selected
    }

/** Use the same selection for analysis and recording. Never expand an explicit range. */
internal fun workshopPlan(
    chapters: List<Chapter>,
    proof: ProofList?,
    direct: Boolean,
): WorkshopPlan {
    val text = chapters.filter { it.chars > 0 }
    val pending = proof?.analyze?.toSet()
    val draft = text.filter { if (pending == null) !it.scripted else it.id in pending }
    val audio = text.filterNot { it.done }
    val gap = text.firstOrNull { proof != null && it.id in proof.gaps }
    val mode =
        when {
            direct -> 2
            draft.isNotEmpty() -> 1
            else -> REVIEWED_AUDIO
        }
    return WorkshopPlan(draft, audio, gap, mode)
}

@Composable
internal fun WorkshopProduction(
    vm: Reader,
    book: Book,
    chapters: List<Chapter>,
    summary: ProofList?,
    work: Progress?,
) {
    val skip = vm.data.skipExtras
    val automatic = chapters.automaticScope(skip)
    val focus =
        automatic.find { it.id == book.reading }
            ?: automatic.firstOrNull { !it.done }
            ?: automatic.firstOrNull()
            ?: chapters.firstOrNull()
            ?: return
    val linked = vm.route.chapter.takeIf { it != 0L && it == book.reading }
    var scope by rememberSaveable { mutableIntStateOf(if (linked != null) 1 else 0) }
    var selection by rememberSaveable { mutableStateOf(listOf(linked ?: focus.id)) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    var direct by rememberSaveable { mutableStateOf(linked != null || vm.production.solo) }
    var textOnly by rememberSaveable { mutableStateOf(false) }
    var listen by rememberSaveable { mutableStateOf(linked != null) }
    var dict by rememberSaveable { mutableStateOf(false) }
    val ids = remember(selection) { selection.toSet() }
    val chosen = chapters.filter { it.id in ids }
    val range = if (scope == 1) chosen else automatic
    val plan = workshopPlan(range, summary, direct)
    val pendingReview = summary?.open?.takeIf { it > 0 }?.let { "全书有 $it 处待校对" }
    val showOnReview = scope != 2 && plan.mode == REVIEWED_AUDIO && work == null &&
        plan.gap == null && plan.targets.isNotEmpty()
    val running = work != null || vm.working
    val reading = range.singleOrNull()?.takeIf { it.id == book.reading }
    val streaming = direct && scope == 1 && range.singleOrNull()?.done == false && listen
    val atPosition = streaming && reading != null
    if (choosing)
        ChapterSelection(vm.data.chapters, chosen, focus, { choosing = false }) {
            selection = it
            scope = 1
            listen = false
            choosing = false
        }
    if (dict) PronunciationDialog(vm, book, vm.data.series) { dict = false }

    val large = LocalDensity.current.fontScale > 1.35f
    LazyColumn(contentPadding = pagePadding, verticalArrangement = gap) {
        item {
            Panel {
                Heading("制作范围", size = 16)
                val scopes = if (large) listOf("全书", "选章", "试配") else listOf("整本书", "选章节", "试配一段")
                Sections(scopes, scope, compact = true) {
                    if (it == 1) choosing = true else scope = it
                }
                if (scope == 0) {
                    ChapterScopeSwitch(chapters, vm.data.series != null, skip) { enabled ->
                        vm.run("更新章节范围") {
                            vm.saveListeningScope(book.id, enabled)
                        }
                    }
                    if (range.isEmpty()) Hint("没有可自动制作的章节。可以关闭跳过或手动选章。")
                }
                if (scope == 2) {
                    VoiceSamplePicker(vm, focus, chapters)
                } else {
                    if (scope == 1) {
                        Surface(
                            onClick = { choosing = true },
                            shape = small,
                            color = colors.surfaceContainer,
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val first = range.firstOrNull()
                                val label =
                                    when {
                                        first == null -> "重新选择章节"
                                        range.size == 1 -> "第 ${first.no} 章 · ${first.title}"
                                        range.last().no - first.no + 1 == range.size ->
                                            "第 ${first.no} 至 ${range.last().no} 章"
                                        else -> "已选 ${range.size} 章 · ${first.title} 等"
                                    }
                                Heading(label, Modifier.weight(1f), 15)
                                Icon(Icons.Rounded.ChevronRight, "修改章节范围")
                            }
                        }
                    }
                    if (range.isNotEmpty()) {
                        val ready = range.size - plan.audio.size
                        val scripted = range.size - plan.draft.size
                        val total = range.size
                        Hint(
                            buildList {
                                add("共 $total 章")
                                if (scripted > 0 && !textOnly) add("已分析 $scripted 章")
                                if (ready > 0) add("已配音 $ready 章")
                            }.joinToString(" · ")
                        )
                        if (ready in 1 until total)
                            LinearProgressIndicator(
                                { ready.toFloat() / total },
                                Modifier.fillMaxWidth(),
                            )
                        when {
                            work != null -> Hint("任务进行中 · ${work.name} · ${work.label}", limit = 2)
                            summary == null -> Hint("正在核对台本和译稿…")
                            plan.gap != null ->
                                TextButton({ vm.go(Screen.Chapter, book.id, plan.gap.id) }) {
                                    Text("第 ${plan.gap.no} 章台本缺句，前往核对")
                                }
                            plan.audio.isEmpty() && plan.draft.isEmpty() ->
                                Hint(
                                    if (scope == 0) "全书录音已就绪" else "所选章节已有录音",
                                    tint = colors.primary,
                                )
                            else -> {
                                Spacer(Modifier.height(2.dp))
                                Heading("制作方式", size = 16)
                                Sections(
                                    listOf("先做台本", "自动配音", "原文直读"),
                                    if (textOnly) 2 else if (direct) 1 else 0,
                                    compact = true,
                                ) {
                                    direct = it != 0
                                    textOnly = it == 2
                                }
                                if (scope == 1 && direct && range.singleOrNull()?.done == false)
                                    Toggle(if (reading != null) "从阅读处边配边听" else "边配边听", listen) {
                                        listen = it
                                    }
                                val n = plan.targets.size
                                val failures = plan.draft.count { it.jobFailure != null }
                                val desc =
                                    when {
                                        plan.targets.isEmpty() -> "已有录音，无需重复配音。"
                                        textOnly && atPosition -> "从阅读处直读至章末，不调用文字模型。"
                                        textOnly -> "用旁白朗读原文，不调用文字模型。"
                                        atPosition -> "从阅读处补配至章末，保留已有录音。"
                                        streaming -> "边配边听，保留已有录音。"
                                        plan.mode == 1 && failures > 0 ->
                                            "$failures 章分析失败，已保留台本，可在制作队列查看原因。"
                                        plan.mode == 1 -> "先生成台本，校对后再配音。"
                                        plan.mode == REVIEWED_AUDIO ->
                                            if (vm.production.solo) "按校对稿补配，保留已有录音。"
                                            else "保留修订、选声和已有录音，自动补齐缺少的音色。"
                                        vm.production.solo -> "用单音色补配，保留已有录音。"
                                        else -> "自动补齐台本并配音，保留已有录音。"
                                    }
                                Hint(desc)
                                if (showOnReview && pendingReview != null)
                                    Hint(pendingReview, tint = colors.primary)
                                val prompt =
                                    when {
                                        streaming -> "查看预计费用"
                                        plan.mode == 1 && failures == n -> "重试分析 $n 章"
                                        plan.mode == 1 && n == total && scope == 0 -> "分析整本书"
                                        plan.mode == 1 -> "分析 $n 章"
                                        plan.mode == REVIEWED_AUDIO -> "按校对稿配音"
                                        textOnly -> "直接合成原文"
                                        else -> "生成离线音频"
                                    }
                                MainButton(prompt, Modifier.fillMaxWidth(), !running && n > 0) {
                                    if (atPosition)
                                        vm.listenHere(
                                            checkNotNull(reading),
                                            make = true,
                                            fromBook = book,
                                            textOnly = textOnly,
                                        )
                                    else
                                        vm.prepare(
                                            plan.targets,
                                            if (textOnly) DIRECT_TEXT else plan.mode,
                                            listen = streaming,
                                            expand = false,
                                        )
                                }
                            }
                        }
                    }
                }
            }
        }
        item {
            Panel {
                val solo = (scope != 2 && textOnly) || (vm.production.solo && (scope == 2 || plan.mode != 1))
                // Keep the language picker visible when the current selection prevents direct reading.
                val compact = scope != 2 && textOnly && !focus.listeningLanguage.enabled && !focus.languageConflict
                var more by rememberSaveable(book.id) { mutableStateOf(false) }
                if (solo) {
                    val narrator = vm.options.narratorLabel(vm.production.voice, vm.data.voices)
                    Hint("旁白 · $narrator", limit = 2)
                } else {
                    LanguageChoice(vm, focus)
                    HorizontalDivider()
                }
                FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = if (large) 1 else 2) {
                    if (!compact)
                        ShortAction("角色与音色", Icons.Rounded.PeopleOutline, Modifier.weight(1f)) {
                            vm.go(Screen.Cast, book.id)
                        }
                    ShortAction("读音词典", Icons.AutoMirrored.Rounded.MenuBook, Modifier.weight(1f)) {
                        if (running) vm.say("请先暂停制作再修改") else dict = true
                    }
                    if (compact)
                        ShortAction(
                            if (more) "收起设置" else "其他制作设置",
                            if (more) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            Modifier.weight(1f),
                        ) { more = !more }
                }
                if (solo && (!compact || more)) {
                    HorizontalDivider()
                    LanguageChoice(vm, focus)
                    if (compact)
                        ShortAction("角色与音色", Icons.Rounded.PeopleOutline, Modifier.fillMaxWidth()) {
                            vm.go(Screen.Cast, book.id)
                        }
                }
                if (!showOnReview && pendingReview != null) Hint(pendingReview)
                val conflicts = summary?.collisions.orEmpty()
                if (conflicts.isNotEmpty()) Hint("可能重名 · " + conflicts.first(), limit = 3)
                if (chapters.any { it.done }) ChapterExport(vm, book)
            }
        }
    }
}
