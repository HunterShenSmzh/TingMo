package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*

@Composable
private fun ApiKeyField(key: String, title: String, set: (String) -> Unit) {
    OutlinedTextField(
        key,
        set,
        Modifier.fillMaxWidth(),
        label = { Text("$title API Key") },
        shape = small,
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = { if (key.isNotEmpty()) Act(Icons.Rounded.Close, "清空密钥") { set("") } },
    )
}

internal fun LazyListScope.serviceSettings(
    vm: Reader,
    cfg: Options,
    url: UriHandler,
    openPrices: () -> Unit,
    openLab: () -> Unit,
    openTemplate: () -> Unit,
) {
    item {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val missing =
                vm.setupNeeds
                    ?.let { needs ->
                        buildList {
                            if (needs.script && !cfg.llmReady) add(cfg.llmName)
                            if (needs.speech && !cfg.speechReady)
                                add(
                                    when {
                                        cfg.usesCustom -> "自定义 TTS"
                                        cfg.usesHub -> "AudioCppHub"
                                        else -> "MOSS"
                                    }
                                )
                            if (needs.solo && !cfg.externalVoice) add("制作页的单音色")
                        }
                    }
                    .orEmpty()
            if (missing.isEmpty()) Hint("密钥在本机加密保存，可随设置备份。", Modifier.weight(1f))
            else {
                Icon(Icons.Rounded.Info, null, Modifier.size(18.dp), tint = colors.secondary)
                Spacer(Modifier.width(6.dp))
                Hint(
                    "配音前请配置 " + missing.joinToString("、"),
                    Modifier.weight(1f),
                    colors.onSurface,
                )
            }
            TextButton(openPrices) {
                Text(if (cfg.prices == PriceBook.defaults) "本地费率" else "本地费率 · 自定义")
            }
        }
    }

    item { LanguageModelPanel(vm, cfg, url) }
    item { SpeechServicePanel(vm, cfg, url, openLab, openTemplate) }
}

@Composable
private fun LanguageModelPanel(vm: Reader, cfg: Options, url: UriHandler) {
    Panel {
        Heading("语言模型")
        Sections(
            TextApi.entries.map { it.label },
            cfg.textApi.ordinal,
            compact = true,
        ) {
            vm.draft = cfg.copy(textApi = TextApi.entries[it])
        }
        if (cfg.textApi != TextApi.DEEPSEEK) key(cfg.textApi) { ChatFields(vm) }
        else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Hint("台本分析与音色描述", Modifier.weight(1f))
                TextButton({
                    url.openUri("https://platform.deepseek.com/api_keys")
                }) {
                    Text("获取密钥")
                }
            }
            ApiKeyField(cfg.llm, "DeepSeek") { vm.draft = cfg.copy(llm = it) }
            val models = listOf(FLASH, PRO_MODEL)
            Chips(listOf("Flash · 默认", "V4 Pro"), models.indexOf(cfg.model)) {
                vm.draft = cfg.copy(model = models[it])
            }
            OutlinedButton(
                { vm.save(1) },
                enabled = cfg.llm.isNotBlank() && vm.busy.isEmpty(),
                shape = small,
            ) {
                Text("保存并检查余额")
            }
        }
    }
}

@Composable
private fun SpeechServicePanel(
    vm: Reader,
    cfg: Options,
    url: UriHandler,
    openLab: () -> Unit,
    openTemplate: () -> Unit,
) {
    Panel {
        Heading("语音合成")
        Sections(
            listOf("MOSS", "AudioCppHub", "自定义"),
            if (cfg.usesCustom) 2 else if (cfg.usesHub) 1 else 0,
            compact = true,
        ) {
            vm.draft =
                cfg.copy(
                    provider =
                        when (it) {
                            1 -> HubSpeech
                            2 -> CustomSpeech
                            else -> MossSpeech
                        }
                )
        }
        if (cfg.usesCustom) CustomServiceFields(vm)
        else if (cfg.usesHub) HubServiceFields(vm)
        else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Hint(
                    "¥${cfg.prices.speech.price.decimal()} / 万字符",
                    Modifier.weight(1f),
                )
                TextButton({
                    url.openUri("https://platform.moss.cn/app/api-keys/")
                }) {
                    Text("获取密钥")
                }
            }
            ApiKeyField(cfg.moss, "MOSS") { vm.draft = cfg.copy(moss = it) }
            Hint(
                "公用 ${vm.data.voices.count { !it.personal }}   ·   私有 ${vm.data.voices.count { it.personal && !it.hidden }}"
            )
            OutlinedButton(
                { vm.save(2) },
                shape = small,
                enabled = cfg.moss.isNotBlank() && vm.busy.isEmpty(),
            ) {
                Text("保存并同步音色")
            }
            MainButton("声音工作室 · 设计与私有音色", Modifier.fillMaxWidth()) { openLab() }
            OutlinedButton(
                { openTemplate() },
                Modifier.fillMaxWidth(),
                shape = small,
            ) {
                Icon(Icons.Rounded.Code, null)
                Spacer(Modifier.width(8.dp))
                Text(if (cfg.template.isBlank()) "请求体模板 · 默认" else "请求体模板 · 自定义")
            }
        }
    }
}

@Composable
internal fun TemplateDialog(cfg: Options, dismiss: () -> Unit, accept: (String) -> Unit) {
    var body by remember { mutableStateOf(cfg.template.ifBlank { cfg.provider.defaultTemplate }) }
    val preview =
        remember(body, cfg.secrets, cfg.streaming, cfg.merge) {
            runCatching {
                require(cfg.secrets.none { it.isNotBlank() && body.contains(it.trim()) }) {
                    "请勿在模板中填写密钥"
                }
                val example = cfg.provider.preview(body)
                if ((cfg.streaming || cfg.merge) && cfg.provider === MossSpeech) {
                    val req =
                        MossSpeech.render(
                            Cue(1, "“我们走吧。”", "林夏", 8, 3),
                            "示例音色",
                            cfg.copy(template = body),
                        )
                    val input = req.body.getString("input")
                    val texts = if (cfg.merge) listOf(input, "“已经很晚了。”") else listOf(input)
                    MossSpeech.streaming(req, texts).body.toString(2)
                } else example
            }
        }
    Modal("MOSS 请求体", dismiss) {
        Hint(
            "编辑请求数据，地址与鉴权由应用管理。保留 {{input}} 和 {{voice_id}}，语言用 {{language}}。其他文本字段可引用 {{role}}、{{mood}}。"
        )
        Hint("请以同步 MP3 为基础模板。流式和合并请求会自动切换为 PCM，移除采样率和交付方式。情绪变量不会新增表演控制能力。")
        OutlinedTextField(
            body,
            { body = it.take(6000) },
            Modifier.fillMaxWidth(),
            shape = small,
            textStyle =
                androidx.compose.ui.text.TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                ),
            label = { Text("JSON 模板") },
            minLines = 6,
            maxLines = 12,
            isError = preview.isFailure,
        )
        if (preview.isSuccess) {
            Hint("本地预览 · 无网络请求", tint = colors.primary)
            Text(
                preview.getOrThrow(),
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 18.sp,
            )
        } else Hint(preview.exceptionOrNull()?.message ?: "无效请求体", tint = colors.error)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton({ body = cfg.provider.defaultTemplate }) { Text("恢复默认") }
            Spacer(Modifier.weight(1f))
            MainButton("应用到设置", Modifier.weight(2f), preview.isSuccess) {
                accept(if (body.trim() == cfg.provider.defaultTemplate) "" else body.trim())
            }
        }
        Hint("应用后请在设置页点保存。")
    }
}
