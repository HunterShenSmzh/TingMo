package cn.tingmo.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException

@Composable
internal fun FishCloneDialog(
    vm: Reader, cfg: Options, actor: Actor, close: () -> Unit, select: (CustomVoice) -> Unit,
) {
    var name by remember { mutableStateOf(actor.name.take(80)) }
    var clips by remember { mutableStateOf(emptyList<VoiceSample>()) }
    var draft by remember { mutableStateOf<FishDraft?>(null) }
    var error by remember { mutableStateOf("") }
    val preview = rememberVoicePreview(vm)
    val idle = vm.busy.isBlank() && !vm.working
    val pending = draft?.pending == true
    val safe = vm.apiSecrets.none { it.length >= 6 && it in name }
    fun run(label: String, work: suspend () -> Unit) {
        preview.stop()
        error = ""
        vm.run(label) {
            try { work() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.userMessage() }
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) run("检查录音") {
            require(uris.size <= 20) { "一次最多选择 20 段录音" }
            clips = vm.io {
                var remaining = FISH_CLONE_BYTES
                uris.distinct().map { uri ->
                    voiceRecording(vm.app, uri, remaining).also { remaining -= it.bytes.size }
                }
            }
            draft = FishDraft(clips)
        }
    }
    Modal("Fish Audio · 克隆音色", { if (vm.busy.isBlank()) close() }) {
        Field("音色名称", name) { if (idle && !pending) name = it.take(80) }
        Hint("同一人清晰独白，建议约 30 秒\nWAV / MP3 · 最多 20 段 · 合计不超过 32 MB")
        OutlinedButton(
            { pick.launch(arrayOf("audio/*")) },
            Modifier.fillMaxWidth(),
            enabled = idle && !pending,
        ) { Text(if (clips.isEmpty()) "选择本机录音" else "重新选择录音") }
        clips.forEachIndexed { i, clip ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val id = "clip-$i"
                Text("录音 ${i + 1} · ${clip.ext.uppercase()} · ${clip.ms / 100 / 10.0} 秒", Modifier.weight(1f))
                TextButton({ preview.listen(id, clip) }, enabled = idle) {
                    Text(if (preview.current == id) "停止" else "本机试听")
                }
                if (clips.size > 1 && !pending)
                    TextButton({
                        preview.stop()
                        clips = clips.filterIndexed { index, _ -> index != i }
                        draft = FishDraft(clips)
                    }, enabled = idle) { Text("移除") }
            }
        }
        if (preview.message.isNotBlank()) Hint(preview.message, tint = colors.error)
        Hint(if (pending) "只核对已提交的音色。关闭后可在「我的音色」查看结果。"
            else "仅上传获授权的声音。Fish 将接收名称和录音，自动转写并保存为私有音色。")
        if (!safe) Hint("请勿在音色名称中填写密钥。", tint = colors.error)
        if (error.isNotBlank()) Hint(error, tint = colors.error)
        if (vm.busy.isNotBlank()) Hint(vm.busy + "…", tint = colors.primary)
        MainButton(
            if (pending) "继续查询并选用" else "上传并克隆为私有音色",
            Modifier.fillMaxWidth(),
            idle && safe && name.isNotBlank() && name.none(Char::isISOControl) && draft != null,
        ) {
            val upload = checkNotNull(draft)
            val title = name.trim()
            run(if (pending) "核对音色" else "上传并克隆") {
                select(vm.io { upload.save(vm.app.api.fish, cfg, title) })
            }
        }
    }
}
