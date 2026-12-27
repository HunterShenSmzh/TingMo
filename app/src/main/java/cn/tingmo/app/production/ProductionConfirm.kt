package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun ProductionConfirm(vm: Reader, start: () -> Unit) {
    val chapters = vm.confirm
    val cfg = vm.options
    val plan = vm.pagePlan
    val production = vm.planned
    val mode = chapters.first().listeningLanguage
    val only = vm.onlyCue
    val revision = vm.revision
    val reviewed = vm.action == REVIEWED_AUDIO
    val audio = vm.action != 1
    val first = chapters.first()
    val count = chapters.size
    val title =
        when {
            only > 0 -> "为第 $only 句配音"
            plan != null && plan.sampleEnd > 0 -> "试配一段"
            vm.follow -> "边配边听 · $count 章"
            reviewed -> "按校对稿配音 · $count 章"
            audio -> "生成离线音频 · $count 章"
            mode.enabled -> "生成译稿 · $count 章"
            else -> "生成台本 · $count 章"
        }
    val action =
        when {
            only > 0 -> "生成本句音频"
            vm.follow -> "边配边听"
            reviewed -> "立即配音"
            audio -> "生成 $count 章音频"
            mode.enabled -> "立即生成译稿"
            else -> "立即生成台本"
        }
    fun dismiss() {
        vm.confirm = emptyList()
        vm.pagePlan = null
        vm.revision = null
    }
    val quote by
        produceState<Result<SpeechEstimate>?>(
            null,
            chapters,
            revision,
            plan,
            cfg,
            production,
            only,
            vm.follow,
            reviewed,
        ) {
            if (audio) {
                val settings =
                    cfg.copy(singleVoice = production.voice, streaming = vm.follow || cfg.streaming)
                value =
                    try {
                        Result.success(
                            vm.io {
                                val voices =
                                    if (reviewed) vm.db.reviewedVoices(chapters, settings) else null
                                vm.db
                                    .estimateSpeech(
                                        chapters,
                                        settings,
                                        only,
                                        plan?.first ?: 0,
                                        revision,
                                        throughCue = plan?.sampleEnd ?: 0,
                                    )
                                    .copy(voices = voices)
                            }
                        )
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
            }
        }
    val estimate = quote?.getOrNull()
    if (audio && estimate == null) {
        val failure = quote?.exceptionOrNull() as? Exception
        AlertDialog(
            onDismissRequest = ::dismiss,
            title = { Heading(title, size = 19) },
            text = { Text(failure?.userMessage() ?: "正在核对缓存和待合成用量…") },
            confirmButton = { TextButton(::dismiss) { Text("取消") } },
        )
        return
    }
    if (plan != null) {
        val price = checkNotNull(estimate)
        val label = if (plan.sampleEnd > 0) "试配一段" else if (plan.inPlayer) "从阅读处听" else "从本页边配边听"
        AlertDialog(
            onDismissRequest = ::dismiss,
            title = { Heading(label, size = 19) },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Hint(plan.chapter.title, limit = 2)
                    Text(
                        if (plan.sampleEnd > 0) "仅试配${plan.sampleRange}，补配 ${price.missing} 句"
                        else "从第 ${plan.first} 句听到本章末尾，补配 ${price.missing} 句"
                    )
                    Heading("语音合成 · " + price.cost(cfg), size = 18)
                    if (!production.solo && plan.needsScript)
                        Text("整章台本分析另计 · ${cfg.llmTarget}", color = colors.primary)
                    if (production.cap > 0 && price.price > production.cap)
                        Hint("语音估价超出本批预算，余额不足时会暂停。", tint = colors.error)
                    Hint(plan.details(cfg, production, price))
                }
            },
            confirmButton = { Button(start) { Text("开始") } },
            dismissButton = { TextButton(::dismiss) { Text("取消") } },
        )
        return
    }
    val chars = chapters.sumOf { it.chars.toLong() }
    val script =
        !reviewed && !production.solo && chapters.any { it.marked == 0 || it.marked < it.total }
    val voices = estimate?.voices
    val design =
        audio &&
            !production.solo &&
            when {
                reviewed -> voices?.prompts?.isNotEmpty() == true
                cfg.usesCustom -> cfg.custom.describe
                cfg.usesHub -> cfg.hub.describe
                else -> cfg.casting.enabled
            }
    val tasks = buildList {
        if (script) add("拆分")
        if (!reviewed && mode.enabled && estimate?.translating != false) add("翻译")
        if (design)
            add(
                when {
                    voices == null -> "音色描述"
                    voices.prompts.size == 1 && voices.prompts.first().length <= 12 ->
                        "为「${voices.prompts.first()}」拟写声音描述"
                    else -> "拟写 ${voices.prompts.size} 个声音描述"
                }
            )
    }
    var expanded by remember(chapters) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Heading(title, size = 19) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (estimate != null) {
                    Heading("语音 · " + estimate.cost(cfg), size = 18)
                    Hint(estimate.detail())
                    if (production.cap > 0 && estimate.price > production.cap)
                        Hint("预计语音费用超过本批预算，余额不足时将暂停。", tint = colors.error)
                }
                if (reviewed) Hint("按当前台本配音，保留修订、已有录音和已选音色。", tint = colors.primary)
                if (voices != null && !cfg.externalVoice && !production.solo) {
                    val counts = buildList {
                        if (voices.designs.isNotEmpty()) add("专属 ${voices.designs.size} 个")
                        if (voices.publicVoices.isNotEmpty())
                            add("公用 ${voices.publicVoices.size} 个")
                    }
                    if (counts.isNotEmpty()) Hint("自动补齐音色 · " + counts.joinToString(" · "))
                    val reasons = buildList {
                        if (voices.overLimit > 0) add("${voices.overLimit} 个超出专属上限")
                        if (voices.unpicked > 0) add("${voices.unpicked} 个未手选")
                        if (voices.unavailable > 0) add("${voices.unavailable} 个暂不可设计")
                    }
                    if (reasons.isNotEmpty()) Hint("使用公用音色的角色中，" + reasons.joinToString("，") + "。")
                }
                if (!audio) Hint("分析后等待校对，不会自动配音。", tint = colors.primary)
                if (tasks.isNotEmpty())
                    Text(
                        (if (cfg.textApi == TextApi.DEEPSEEK) cfg.model else cfg.llmName) +
                            " · " +
                            tasks.joinToString("、") +
                            (if (audio) "，费用另计" else "，按用量计费"),
                        color = colors.primary,
                    )
                if (production.cap > 0) Hint("本批预算 " + production.cap.yuan())
                if (only == 0) {
                    val range =
                        if (count == 1) first.title
                        else if (chapters.indices.all { chapters[it].no == first.no + it })
                            "第 ${first.no} 至 ${chapters.last().no} 章"
                        else "按所选顺序共 $count 章"
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Hint("$range · 原文 $chars 字", Modifier.weight(1f), limit = 2)
                        if (count > 1)
                            TextButton({ expanded = !expanded }) {
                                Text(if (expanded) "收起" else "清单")
                                Icon(
                                    if (expanded) Icons.Rounded.ExpandLess
                                    else Icons.Rounded.ExpandMore,
                                    null,
                                )
                            }
                    }
                    if (expanded) chapters.forEach { Hint("${it.no}  ${it.title}", limit = 2) }
                } else {
                    revision?.let { Hint(it.after.role + " · " + it.after.transcript, limit = 3) }
                    Hint("只重制这一句，成功后替换原录音。取消或失败会保留原稿和录音，不影响其他待办。")
                }
                if (mode.enabled) Hint(mode.title + " · 手工稿优先", tint = colors.onSurface)
                HorizontalDivider()
                if (tasks.isNotEmpty()) {
                    val inputs = buildList {
                        if (script) add("章节原文、相关角色和前文摘要（含系列前卷）")
                        if ("翻译" in tasks) add("待译句及相邻原文")
                        if (design) add("人物资料与片段")
                    }
                    Hint(inputs.joinToString("、") + "发给 " + cfg.llmTarget)
                }
                if (audio) {
                    when {
                        cfg.usesHub ->
                            Hint(
                                "朗读稿、指令和参考音发给 ${cfg.hub.model.label} · ${cfg.hub.address}，服务端可能保留历史。"
                            )
                        cfg.usesCustom -> Hint("朗读稿与模板参数发给 ${cfg.custom.access.url}")
                        else -> {
                            Hint("朗读稿发给 MOSS，复用缓存不计费。")
                            val countToDesign = voices?.designs?.size ?: cfg.casting.limit
                            if (!production.solo && cfg.casting.enabled && countToDesign > 0) {
                                val cost =
                                    cfg.prices.design
                                        .amount(countToDesign.toLong() * VoiceDirector.SAMPLE_LIMIT)
                                        .yuan()
                                Hint("MOSS 保存私有音色，本次最多新增 $countToDesign 个，设计费另计，估算上限 $cost。")
                            }
                            Hint(MOSS_RETRY_NOTICE)
                        }
                    }
                    if (!reviewed && !production.solo && !cfg.externalVoice)
                        Hint(cfg.casting.summary() + " · 沿用已有绑定")
                    else if (production.solo) Hint("单音色配音")
                } else if (tasks.isEmpty()) Hint("已有台本，无需重新拆分")
                Hint("仅处理有权使用的内容")
                if (only == 0 && !vm.follow) {
                    OutlinedButton(vm::deferProduction, Modifier.fillMaxWidth()) { Text("加入待办") }
                    Hint("暂不启动，保留已有待办的顺序。")
                }
            }
        },
        confirmButton = { Button(start) { Text(action) } },
        dismissButton = { TextButton(::dismiss) { Text("取消") } },
    )
}
