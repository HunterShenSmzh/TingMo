package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal fun Options.sampleNotice(): String {
    if (importsSamples) return samples.sources.joinToString(" → ") { it.label } +
        if (usesFish) " · 样音随正文发送到 Fish" else " · 新角色自动注册至 MOSS 私有音色库"
    if (narratorRef.isNotEmpty() && (usesFish || referenceSources.isEmpty()))
        return "旁白使用音色库样音，首次使用在线音色可能产生制样费。"
    if (!autoHubReference && !(usesCustom && tts.requiresAudio)) return ""
    val sources = if (usesCustom) referenceSources else samples.sources
    if (sources.isEmpty()) return "自定义朗读接口需要参考音，请在角色样音来源中选择制样模型。"
    val labels = sources.joinToString(" → ") {
        when (it) {
            SampleSource.FISH -> "Fish · ${samples.fishModel.label}"
            SampleSource.MIMO -> "小米 MiMo · 声音设计"
            SampleSource.CUSTOM -> "自定义 · ${samples.custom.access.url}"
            SampleSource.HUB -> listOf(it.label, samples.hubModel, samples.address(this))
                .filter(String::isNotBlank).joinToString(" · ")
            else -> if (it.designer.isNotEmpty()) "${it.label} · ${samples.address(this)}" else it.label
        }
    }
    val external = sources.any { it != SampleSource.HUB }
    return "复用角色样音，缺少时按序尝试 · $labels" +
        (if (external) "。外部制样仅用固定样句和音色参数。" else "") +
        (if (usesCustom) "参考音随正文发送。" else "")
}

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
            plan != null -> if (plan.inPlayer) "从阅读处听" else "从本页听"
            vm.follow -> "边配边听 · $count 章"
            reviewed -> "按校对稿配音 · $count 章"
            audio -> "生成离线音频 · $count 章"
            mode.enabled -> "生成译稿 · $count 章"
            else -> "生成台本 · $count 章"
        }
    val action =
        when {
            only > 0 -> "生成本句音频"
            plan != null -> if (plan.sampleEnd > 0) "开始试配" else "开始收听"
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
    if (estimate?.translating == true && !cfg.llmReady) {
        AlertDialog(
            onDismissRequest = ::dismiss,
            title = { Heading("需要翻译朗读稿", size = 19) },
            text = { Text("还有待译句，请先配置 ${cfg.llmName}，或在书籍设置中选择朗读原文。") },
            confirmButton = { Button({ dismiss(); vm.configureTranslation() }) { Text("去设置") } },
            dismissButton = { TextButton(::dismiss) { Text("取消") } },
        )
        return
    }
    if (audio && estimate == null) {
        val failure = quote?.exceptionOrNull() as? Exception
        AlertDialog(
            onDismissRequest = ::dismiss,
            title = { Heading(title, size = 19) },
            text = { Text(failure?.userMessage() ?: "正在估算费用…") },
            confirmButton = { TextButton(::dismiss) { Text("取消") } },
        )
        return
    }
    val script =
        !reviewed && !production.solo &&
            (plan?.needsScript ?: chapters.any { it.marked == 0 || it.marked < it.total })
    val translate = !reviewed && mode.enabled && estimate?.translating != false
    val voices = estimate?.voices
    val fishDesigns =
        if (cfg.usesFish && !cfg.importsSamples) voices?.designs?.size ?: estimate?.fishDesigns ?: 0 else 0
    val mossDesigns =
        if (audio && !production.solo && !cfg.externalVoice && !cfg.importsSamples && cfg.casting.enabled)
            voices?.designs?.size ?: cfg.casting.limit
        else 0
    val describe =
        audio && !production.solo && cfg.llmReady &&
            when {
                reviewed -> voices?.prompts?.isNotEmpty() == true
                cfg.usesFish -> fishDesigns > 0
                cfg.usesCustom -> cfg.tts.describe && "{{prompt}}" in cfg.tts.template
                cfg.usesHub -> cfg.hub.describe && cfg.hub.model.allowsPrompt
                else -> mossDesigns > 0
            }
    val sound by vm.app.immersion.settings.collectAsState()
    val arrange = sound.arrange && audio && !production.solo && !production.textOnly &&
        only == 0 && (plan?.sampleEnd ?: 0) == 0 && cfg.llmReady
    val tasks = buildList {
        if (script) add(if (plan == null) "台本拆分" else "整章台本分析")
        if (translate) add("翻译")
        if (describe) add("音色描述")
        if (arrange) add("按需 AI 音效编排")
    }
    val inputs = buildList {
        if (script) add("原文、相关角色和前文摘要（含前卷）")
        if (translate) add("待译句和相邻原文")
        if (describe) add("人物资料与片段")
        if (arrange) add("需编排章节的整章台本和候选音效目录")
    }
    val defer = only == 0 && plan == null && !vm.follow
    AlertDialog(
        onDismissRequest = ::dismiss,
        modifier = Modifier.padding(horizontal = 16.dp),
        title = { Heading(title, size = 19) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                when {
                    plan != null -> {
                        Hint(plan.chapter.title, limit = 2)
                        Text(plan.rangeLabel(checkNotNull(estimate)))
                    }
                    only > 0 -> revision?.let {
                        Hint(it.after.role + " · " + it.after.transcript, limit = 3)
                    }
                    else -> {
                        val range =
                            if (count == 1) first.title
                            else if (chapters.indices.all { chapters[it].no == first.no + it })
                                "第 ${first.no} 至 ${chapters.last().no} 章"
                            else "按所选顺序"
                        val pending = if (estimate == null) "" else "待合成 ${estimate.missing} 句 · "
                        Hint(pending + range, limit = 2)
                    }
                }
                if (estimate != null)
                    Heading("语音 · " + estimate.cost(cfg), limit = Int.MAX_VALUE)
                if (tasks.isNotEmpty()) {
                    val fee =
                        when {
                            !audio -> tasks.joinToString("、") + "，按用量计费"
                            plan != null || tasks.size == 1 -> tasks.joinToString("、") { "${it}另计" }
                            else -> tasks.joinToString("、") + "，费用另计"
                        }
                    Text(fee, color = colors.primary)
                }
                if (mossDesigns > 0) {
                    val cost = cfg.prices.design.amount(mossDesigns.toLong() * VoiceDirector.SAMPLE_LIMIT)
                    Hint("专属音色本次最多新增 $mossDesigns 个，设计费另计，最高 ${cost.yuan()}。", tint = colors.primary)
                }
                if (fishDesigns > 0 && estimate != null) {
                    Hint(estimate.fishNotice(cfg), tint = colors.primary)
                    if (production.cap > 0 && cfg.fish.designCharge().incomplete)
                        Hint("使用人民币预算前，请填写 Fish 美元折算汇率。", tint = colors.error)
                }
                val extra = if (fishDesigns > 0) fishDesigns * cfg.fish.designCharge().high else 0.0
                FeeBudget(production.cap, (estimate?.price ?: 0.0) + extra)
                if (mode.enabled) Hint(mode.title + " · 手工稿优先")
                if (production.textOnly) Hint("原文直读 · 不调用文字模型")
                else if (production.solo) Hint("单音色配音")
                HorizontalDivider()
                if (inputs.isNotEmpty()) Hint(inputs.joinToString("、") + " → " + cfg.llmTarget)
                if (audio) {
                    Hint(cfg.speechDestination(mossDesigns > 0 || fishDesigns > 0))
                    estimate?.readerSummary?.takeIf { it.isNotEmpty() }?.let { Hint(it, tint = colors.primary) }
                    if (!production.solo || !cfg.importsSamples || cfg.autoFishSolo)
                        cfg.sampleNotice().takeIf { it.isNotBlank() }?.let { Hint(it) }
                }
                val impact =
                    when {
                        only > 0 -> "成功后替换本句，取消或失败保留原稿和录音"
                        reviewed -> "保留修订、已选音色和已有录音"
                        audio -> "保留已有录音"
                        tasks.isEmpty() -> "已有台本，无需重新拆分"
                        else -> "生成后等待校对，不自动配音"
                    }
                Hint("$impact · 仅处理有权使用的内容", tint = colors.onSurface)
                FeeDetails {
                    if (estimate != null) {
                        Hint(estimate.detail(cfg))
                        SpeechBillingNotes(cfg)
                    }
                    if (tasks.isNotEmpty() && cfg.textApi == TextApi.DEEPSEEK)
                        Hint("文字模型 · ${cfg.model}")
                    if (only > 0) Hint("不影响其他待办。")
                    else if (plan == null) Hint("原文 ${chapters.sumOf { it.chars.toLong() }} 字")
                    if (defer) Hint("加入待办后暂不启动，保留已有待办顺序。")
                    if (production.solo)
                        Hint("旁白 · " + cfg.narratorLabel(production.voice, vm.data.voices))
                    if (production.textOnly) Hint("按段落和标点在本地分句，不分析角色或翻译。")
                    if (fishDesigns > 0) {
                        val fallback = if (cfg.fish.auto) "匹配公用音色" else "沿用旁白"
                        Hint("按角色名保存，每次设计成功收取 ${cfg.fish.designUsd.decimal()} 美元。复用已绑定及系列共享音色，超出上限时$fallback。")
                    }
                    if (mossDesigns > 0)
                        Hint("设计费按每个最多 ${VoiceDirector.SAMPLE_LIMIT} 字估算。")
                    if (describe && voices != null) {
                        val prompts = voices.prompts
                        if (prompts.size == 1 && prompts.first().length <= 12)
                            Hint("为「${prompts.first()}」拟写声音描述")
                        else Hint("拟写 ${prompts.size} 个声音描述")
                    }
                    if (audio && !cfg.externalVoice && !cfg.importsSamples && !production.solo) {
                        if (voices != null) ReviewedVoiceDetails(voices)
                        else Hint(cfg.casting.summary() + " · 沿用已有绑定")
                    }
                    if (count > 1) {
                        Heading("章节清单", size = 15)
                        LazyColumn(Modifier.heightIn(max = 160.dp)) {
                            items(count) { index ->
                                val ch = chapters[index]
                                Hint("${ch.no}  ${ch.title}", limit = 2)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            FlowRow(horizontalArrangement = Arrangement.End) {
                TextButton(::dismiss, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("取消") }
                if (defer)
                    TextButton(vm::deferProduction, contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text("加入待办")
                    }
                Button(start, contentPadding = PaddingValues(horizontal = 14.dp)) { Text(action) }
            }
        },
    )
}

@Composable
private fun ReviewedVoiceDetails(voices: ReviewedVoices) {
    val counts = buildList {
        if (voices.designs.isNotEmpty()) add("专属 ${voices.designs.size} 个")
        if (voices.publicVoices.isNotEmpty()) add("公用 ${voices.publicVoices.size} 个")
    }
    if (counts.isNotEmpty()) Hint("自动补齐音色 · " + counts.joinToString(" · "))
    val reasons = buildList {
        if (voices.overLimit > 0) add("${voices.overLimit} 个超出专属上限")
        if (voices.unpicked > 0) add("${voices.unpicked} 个未手选")
        if (voices.unavailable > 0) add("${voices.unavailable} 个暂不可设计")
    }
    if (reasons.isNotEmpty()) Hint("使用公用音色的角色中，" + reasons.joinToString("，") + "。")
}
