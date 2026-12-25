package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun LanguageChoice(vm: Reader, ch: Chapter) {
    val setting = ch.listeningLanguage
    var show by remember(ch.book) { mutableStateOf(false) }
    TextButton(
        { show = true },
        Modifier.fillMaxWidth(),
        enabled = !vm.working,
        contentPadding = PaddingValues(horizontal = 0.dp),
    ) {
        Icon(Icons.Rounded.Translate, null, Modifier.size(18.dp))
        Spacer(Modifier.width(7.dp))
        Text(if (ch.languageConflict) "下次配音" else "配音语言")
        Spacer(Modifier.weight(1f))
        Text(setting.title)
        Icon(Icons.Rounded.ChevronRight, null, Modifier.size(18.dp))
    }
    if (show)
        Modal("本书配音语言", { show = false }) {
            var mode by remember {
                mutableIntStateOf(if (!setting.enabled) 0 else if (setting.split) 2 else 1)
            }
            var full by remember {
                mutableStateOf(
                    if (setting.enabled && !setting.split) setting.narrator else "Chinese"
                )
            }
            var narrator by remember {
                mutableStateOf(if (setting.split) setting.narrator else "Chinese")
            }
            var dialogue by remember {
                mutableStateOf(if (setting.split) setting.dialogue else "Japanese")
            }
            Sections(listOf("原文", "全文翻译", "旁白与对白"), mode, compact = true) { mode = it }
            @Composable
            fun choose(label: String, lang: String, original: Boolean, set: (String) -> Unit) {
                val choices = if (original) listOf("") + languages else languages
                var open by remember { mutableStateOf(false) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.weight(1f))
                    Box {
                        OutlinedButton({ open = true }, shape = small) {
                            Text(lang.zh().ifEmpty { "原文" })
                            Icon(Icons.Rounded.ArrowDropDown, null)
                        }
                        DropdownMenu(open, { open = false }) {
                            choices.forEach { key ->
                                DropdownMenuItem(
                                    { Text(key.zh().ifEmpty { "原文" }) },
                                    {
                                        set(key)
                                        open = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
            val next =
                when (mode) {
                    0 -> ListeningLanguage()
                    1 -> ListeningLanguage(full, full)
                    else -> ListeningLanguage(narrator, dialogue)
                }
            when (mode) {
                0 -> Hint("按原文和台本语种配音")
                1 -> choose("目标语言", full, false) { full = it }
                else -> {
                    choose("旁白", narrator, true) { narrator = it }
                    choose("角色对白", dialogue, true) { dialogue = it }
                }
            }
            if (next.enabled) {
                Hint("${vm.options.llmName} 翻译另计用量 · 手工稿优先")
                val problem = runCatching {
                    vm.options.checkLanguage(next)
                }
                    .exceptionOrNull()
                    ?.message
                if (problem != null) Hint(problem, tint = colors.error)
                else if (vm.options.usesCustom || vm.options.usesHub) Hint("请确认语音模型和音色支持目标语言。")
                if (next.split && vm.production.solo)
                    Hint("请在「设置 → 制作」切换为多角色。", tint = colors.error)
            }
            Hint("仅用于本书新配音，已有音频保留")
            MainButton("保存配音语言", Modifier.fillMaxWidth(), !vm.working) {
                if (next == setting) show = false
                else
                    vm.run("保存配音语言") {
                        vm.io { vm.db.setListeningLanguage(ch.book, next) }
                        show = false
                    }
            }
        }
}
