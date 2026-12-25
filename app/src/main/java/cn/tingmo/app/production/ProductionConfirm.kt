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
    val audio = vm.action == 2
    val first = chapters.first()
    val count = chapters.size
    val title =
        when {
            only > 0 -> "为第 $only 句配音"
            vm.follow -> "边配边听 · $count 章"
            audio -> "生成离线音频 · $count 章"
            mode.enabled -> "生成译稿 · $count 章"
            else -> "生成台本 · $count 章"
        }
    val action =
        when {
            only > 0 -> "生成本句音频"
            vm.follow -> "边配边听"
            audio -> "生成 $count 章音频"
            mode.enabled -> "生成译稿"
            else -> "生成台本"
        }
    fun dismiss() {
        vm.confirm = emptyList()
        vm.pagePlan = null
    }
    if (plan != null) {
        Confirm("从本页边配边听", plan.confirmation(cfg, production), "开始", ::dismiss, start)
        return
    }
    val chars = chapters.sumOf { it.chars }
    val script = !production.solo && chapters.any { it.marked == 0 || it.marked < it.total }
    val design =
        audio &&
            !production.solo &&
            when {
                cfg.usesCustom -> cfg.custom.describe
                cfg.usesHub -> cfg.hub.describe
                else -> cfg.casting.enabled
            }
    val tasks = buildList {
        if (script) add("拆分")
        if (mode.enabled) add("翻译")
        if (design) add("音色描述")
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
                if (audio) {
                    val price =
                        when {
                            cfg.usesHub -> "本地记账 ¥0"
                            only > 0 -> "按实际用量"
                            cfg.usesCustom -> cfg.custom.costLabel(chars)
                            else -> "约 " + cfg.speechCharge(chars).high.yuan()
                        }
                    Heading("语音 · $price", size = 18)
                }
                if (tasks.isNotEmpty())
                    Text(
                        cfg.llmName +
                            " · " +
                            tasks.joinToString("、") +
                            (if (audio) "另计" else "按用量计费"),
                        color = colors.primary,
                    )
                if (production.cap > 0) Hint("本批预算 " + production.cap.yuan())
                if (only == 0) {
                    val range =
                        if (count == 1) first.title else "第 ${first.no} 至 ${chapters.last().no} 章"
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
                } else Hint("按已保存的台本配音")
                if (mode.enabled) Hint(mode.title + " · 手工稿优先", tint = colors.onSurface)
                HorizontalDivider()
                if (tasks.isNotEmpty()) {
                    val inputs = buildList {
                        if (script) add("章节原文")
                        if (mode.enabled) add("待译句及相邻原文")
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
                            Hint("朗读稿发给 MOSS" + if (only == 0) "，按原文估价，复用缓存不计费。" else "。")
                            if (!production.solo && cfg.casting.enabled) {
                                val cost =
                                    cfg.prices.design
                                        .amount(
                                            cfg.casting.limit.toLong() * VoiceDirector.SAMPLE_LIMIT
                                        )
                                        .yuan()
                                Hint("MOSS 保存私有音色，本次最多新增 ${cfg.casting.limit} 个，设计费另计，估算上限 $cost。")
                            }
                            Hint(MOSS_RETRY_NOTICE)
                        }
                    }
                    if (!production.solo && !cfg.externalVoice)
                        Hint(cfg.casting.summary() + " · 沿用已有绑定")
                    else if (production.solo) Hint("单音色配音")
                } else if (tasks.isEmpty()) Hint("已有台本，无需重新拆分")
                Hint("仅处理有权使用的内容")
            }
        },
        confirmButton = { Button(start) { Text(action) } },
        dismissButton = { TextButton(::dismiss) { Text("取消") } },
    )
}
