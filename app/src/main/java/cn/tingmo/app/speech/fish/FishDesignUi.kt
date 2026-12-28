package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

@Composable
internal fun FishDesignDialog(
    vm: Reader, cfg: Options, actor: Actor, book: Long, close: () -> Unit, select: (CustomVoice) -> Unit,
) {
    var name by remember { mutableStateOf(actor.name) }
    var words by remember { mutableStateOf(VoiceDirector.sample(actor.name == NARRATOR)) }
    var description by remember { mutableStateOf(actor.brief.ifBlank { actor.designPrompt() }) }
    var samples by remember { mutableStateOf(emptyList<VoiceSample>()) }
    var selected by remember { mutableIntStateOf(0) }
    var drafts by remember { mutableStateOf(emptyList<FishDraft>()) }
    var error by remember { mutableStateOf("") }
    val preview = rememberVoicePreview(vm)
    val idle = vm.busy.isBlank() && !vm.working
    fun submit(label: String, action: suspend () -> Unit) {
        preview.stop()
        error = ""
        vm.run(label) {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.userMessage() }
        }
    }
    Modal("Fish Audio · 设计音色", { if (vm.busy.isBlank()) close() }) {
        Field("音色名称", name) { if (idle) name = it.take(80) }
        Field("声音描述", description, 3) { if (idle) description = it.take(2000) }
        if (book > 0 && cfg.llmReady && actor.appearances > 0) {
            TextButton({
                submit("拟写声音描述") {
                    description = vm.io {
                        val context = vm.db.voiceContext(book, actor)
                        vm.app.api.describe(listOf(context), vm.db.cast(book), cfg) {
                            vm.db.spend(book, it)
                        }.getValue(actor.name)
                    }
                }
            }, enabled = idle) { Text("用 ${cfg.llmName} 根据台词拟写 · 另计用量") }
        }
        Field("试听文本", words, 2) { if (idle) words = it.take(150) }
        Hint("Fish 接收描述和试听文本。每次生成 2 份候选，共 " + cfg.fish.designCost(1) +
            "。试听免费，重新生成另计费。")
        val safe = vm.apiSecrets.none { it.length >= 6 && (it in words || it in description || it in name) }
        if (!safe) Hint("请勿在音色信息中填写密钥。", tint = colors.error)
        if (error.isNotBlank()) Hint(error, tint = colors.error)
        if (!idle && vm.busy.isNotBlank()) Hint(vm.busy + "…", tint = colors.primary)
        OutlinedButton({
            submit("生成候选音色") {
                val result = vm.io {
                    // Let Fish detect the language of user-written audition text.
                    val lang = if (words == VoiceDirector.sample(actor.name == NARRATOR)) "zh" else ""
                    vm.app.api.fishSamples(vm.db, book, cfg.copy(allowance = null), description, words, lang, 2)
                }
                samples = result
                drafts = result.map { FishDraft(listOf(it)) }
                selected = 0
            }
        }, Modifier.fillMaxWidth(), enabled = idle && safe && description.isNotBlank() && words.isNotBlank()) {
            Text(if (samples.isEmpty()) "生成候选音色" else "重新生成候选")
        }
        if (samples.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                samples.forEachIndexed { i, sample ->
                    val id = "fish-sample-$i"
                    val label = if (i == 0) "A" else "B"
                    OutlinedButton({
                        selected = i
                        preview.listen(id, sample)
                    }, Modifier.weight(1f), enabled = idle) {
                        Text((if (preview.current == id) "停止 " else "试听 ") + label)
                    }
                }
            }
            if (preview.message.isNotBlank()) Hint(preview.message, tint = colors.error)
            val choice = if (selected == 0) "A" else "B"
            Hint("存入「我的音色」后，返回保存选声设置或角色绑定。")
            MainButton("将 $choice 保存为私有音色并选用", Modifier.fillMaxWidth(),
                idle && safe && name.isNotBlank() && name.none(Char::isISOControl)) {
                submit("保存私有音色") {
                    val voice = vm.io { drafts[selected].save(vm.app.api.fish, cfg, name.trim()) }
                    select(voice)
                }
            }
        }
    }
}
