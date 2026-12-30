package cn.tingmo.app

import android.media.MediaPlayer
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import java.io.File
import kotlinx.coroutines.*

@Composable
internal fun HubToolsOutput(vm: Reader, modelId: String, output: HubToolResult) {
    val scope = rememberCoroutineScope()
    var playing by remember { mutableIntStateOf(-1) }
    var saving by remember { mutableStateOf(false) }
    var chosen by remember { mutableIntStateOf(-1) }
    var pending by rememberSaveable { mutableIntStateOf(-1) }
    var notice by remember { mutableStateOf("") }
    fun save(uri: Uri?, data: () -> ByteArray) {
        if (uri == null || saving) return
        playing = -1
        saving = true
        notice = "正在保存"
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val bytes = data()
                    vm.app.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                        ?: error("无法写入所选位置")
                }
                notice = "已保存"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notice = e.userMessage()
            } finally {
                saving = false
            }
        }
    }
    val document =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) {
            save(it) { output.json.toByteArray() }
        }
    val text =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) {
            save(it) { output.text.toByteArray() }
        }
    val audio =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri
            ->
            val track = output.tracks.getOrNull(chosen)
            if (track != null) save(uri) { track.wav() }
        }
    LaunchedEffect(playing) {
        val selected = playing
        val track = output.tracks.getOrNull(selected) ?: return@LaunchedEffect
        var tmp: File? = null
        var player: MediaPlayer? = null
        try {
            notice = "正在准备试听"
            val file = File.createTempFile("hub-track-", ".wav", vm.app.cacheDir)
            tmp = file
            withContext(Dispatchers.IO) { file.writeBytes(track.wav()) }
            val media = MediaPlayer()
            player = media
            media.setOnPreparedListener {
                if (playing == selected) {
                    vm.app.deck?.pause()
                    notice = ""
                    it.start()
                }
            }
            media.setOnCompletionListener { if (playing == selected) playing = -1 }
            media.setOnErrorListener { _, _, _ ->
                if (playing == selected) {
                    playing = -1
                    notice = "当前设备无法试听，可保存 WAV"
                }
                true
            }
            media.setDataSource(file.path)
            media.prepareAsync()
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            playing = -1
            notice = e.userMessage()
        } finally {
            player?.release()
            tmp?.delete()
        }
    }
    var details by remember { mutableStateOf(false) }
    val hasAudio = output.tracks.isNotEmpty()
    val canExpand = output.json.isNotBlank() && (hasAudio || output.text.isNotBlank())
    val preview = if (details || !hasAudio && output.text.isBlank()) output.json else output.text
    if (preview.isNotBlank()) {
        SelectionContainer { Text(preview.take(4000)) }
        if (preview.length > 4000) Hint("仅预览前 4000 字，保存可获取全文。")
    }
    if (canExpand) TextButton({ details = !details }) { Text(if (details) "收起详情" else "查看结果详情") }
    if (output.json.isNotBlank())
        Row {
            if (output.text.isNotBlank())
                TextButton({ text.launch(modelId + ".txt") }, enabled = !saving) { Text("保存文本") }
            TextButton({ document.launch(modelId + ".json") }, enabled = !saving) {
                Text(if (hasAudio) "保存元数据" else "保存完整 JSON")
            }
        }
    output.tracks.forEachIndexed { i, track ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Heading(track.label, Modifier.weight(1f), 16)
            TextButton(
                {
                    notice = ""
                    playing = if (playing == i) -1 else i
                },
                enabled = !saving,
            ) {
                Text(if (playing == i) "停止" else "试听")
            }
            TextButton(
                {
                    playing = -1
                    pending = i
                },
                enabled = !saving,
            ) {
                Text("保存 WAV")
            }
        }
    }
    if (pending in output.tracks.indices) ExportConsent("导出", cancel = { pending = -1 }) {
        chosen = pending
        pending = -1
        audio.launch(modelId + "-" + (chosen + 1) + ".wav")
    }
    if (notice.isNotBlank()) Hint(notice)
}
