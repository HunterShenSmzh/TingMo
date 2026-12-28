package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal fun Options.speechDestination(designing: Boolean = false) =
    when {
        usesHub ->
            "朗读稿、指令及所用参考音 → $engineName · ${hub.address}（可能保留历史）"
        usesFish && importsSamples -> "朗读稿、样音与样音原文 → $engineName"
        usesFish -> {
            val extra = if (designing) "、描述、试听词和角色名" else ""
            "朗读稿、音色 ID$extra → $engineName"
        }
        usesMimo ->
            "朗读稿、风格指令" + (if (tts.requiresAudio) "和参考音" else "") + " → $engineName"
        usesCustom ->
            "朗读稿、模板参数" + (if (tts.requiresAudio) "和参考音" else "") +
                " → $engineName · ${tts.access.url}"
        designing -> "朗读稿、声音描述和试听词 → MOSS（保存私有音色）"
        else -> "朗读稿 → MOSS"
    }

@Composable
internal fun FeeDetails(content: @Composable ColumnScope.() -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton({ open = !open }, contentPadding = PaddingValues(0.dp)) {
        Text(if (open) "收起详情" else "费用与用量详情")
        Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
    }
    if (open) Column(verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
}

@Composable
internal fun FeeBudget(cap: Double, price: Double) {
    if (cap <= 0) return
    if (price > cap)
        Hint("预计超出本批预算 ${cap.yuan()}，余额不足时暂停。", tint = colors.error)
    else Hint("本批预算 " + cap.yuan())
}

@Composable
internal fun SpeechBillingNotes(cfg: Options) {
    Hint("复用缓存不计费。")
    if (cfg.usesFish) Hint("网页积分不抵扣 API 费用。")
    if (!cfg.externalVoice) Hint(MOSS_RETRY_NOTICE)
}

@Composable
internal fun RevoiceConfirm(
    vm: Reader,
    job: RevoicePlan,
    label: String,
    dismiss: () -> Unit,
    cfg: Options = vm.options,
    start: () -> Unit,
) {
    val unpriced = cfg.speechCharge(1).incomplete
    val unit = if (cfg.usesFish) "字节" else "字符"
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Heading("重配「${job.role}」？", size = 19) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("${job.chapters.size} 章 · ${job.count} 句 · ${job.characters} $unit")
                if (label.isNotBlank()) Hint("新音色 · $label")
                Heading("语音 · " + cfg.speechCost(job.characters, job.estimate, unpriced), limit = Int.MAX_VALUE)
                FeeBudget(vm.production.cap, job.estimate)
                Hint("仅替换本书该角色的录音，未完成的句子保留原音频。", tint = colors.onSurface)
                Hint(cfg.speechDestination())
                Hint("仅处理有权使用的内容")
                FeeDetails { SpeechBillingNotes(cfg) }
            }
        },
        confirmButton = { Button(start) { Text("确认重配") } },
        dismissButton = { TextButton(dismiss) { Text("取消") } },
    )
}
