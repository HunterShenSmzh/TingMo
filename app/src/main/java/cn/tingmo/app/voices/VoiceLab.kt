package cn.tingmo.app

import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

data class DesignResult(val sample: String, val voice: Voice?)

data class VoiceSample(val bytes: ByteArray, val ext: String, val ms: Long)

private fun reference(context: Context, uri: Uri): VoiceSample {
    val resolver = context.contentResolver
    val name =
        resolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
            .orEmpty()
    val ext = name.substringAfterLast('.', "").lowercase()
    require(ext in setOf("wav", "mp3", "m4a", "flac")) { "请选择 WAV、MP3、M4A 或 FLAC 文件" }
    val data =
        resolver.openInputStream(uri)?.use { it.readLimited(10_000_000) } ?: error("无法读取所选音频")
    val meta = MediaMetadataRetriever()
    val duration =
        try {
            meta.setDataSource(context, uri)
            require(
                meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes" &&
                    meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes"
            )
            meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            error("无法识别纯音频，请重新选择")
        } finally {
            meta.release()
        }
    require(duration in 1..30000) { "参考音频需在 30 秒内" }
    return VoiceSample(data, ext, duration)
}

internal fun Actor.designPrompt(): String {
    val profile =
        listOfNotNull(
                age.takeIf { it != "unknown" }?.zh(),
                gender.takeIf { it != "neutral" }?.let { it.zh() + "声" },
                style.takeIf { it.isNotBlank() },
            )
            .joinToString("，")
    val delivery =
        if (name == NARRATOR) "有声书旁白，叙述从容，语气克制，句尾舒展，吐字清晰" else "自然的对话语气，语速适中，保留呼吸和轻重音，避免播音腔"
    return listOf(profile, "标准普通话，平翘舌清晰，句尾自然", delivery)
        .filter { it.isNotBlank() }
        .joinToString("。")
}

@Composable
fun VoiceLab(
    vm: Reader,
    actor: Actor? = null,
    choose: ((Voice) -> Unit)? = null,
    dismiss: () -> Unit,
) {
    val key = vm.options.moss
    var page by remember { mutableIntStateOf(if (actor == null || actor.designPending) 0 else 1) }
    var instruction by remember {
        mutableStateOf(actor?.let { it.brief.ifBlank { it.designPrompt() } }.orEmpty())
    }
    val book = vm.data.book?.id
    var examples by remember { mutableStateOf(emptyList<String>()) }
    var example by remember { mutableIntStateOf(0) }
    LaunchedEffect(actor, book) {
        if (actor != null && book != null) examples = vm.io { vm.db.examples(book, actor.name) }
    }
    var line by remember {
        mutableStateOf(VoiceDirector.sample(actor == null || actor.name == NARRATOR))
    }
    var name by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var consent by remember { mutableStateOf(false) }
    var sample by remember { mutableStateOf<VoiceSample?>(null) }
    var selected by remember { mutableStateOf<Uri?>(null) }
    var state by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<DesignResult?>(null) }
    var confirm by remember { mutableIntStateOf(0) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var current by remember { mutableStateOf("") }
    val active by vm.app.active.collectAsState()
    val idle = vm.busy.isEmpty() && active == null
    fun stop() {
        player?.release()
        player = null
        current = ""
    }
    DisposableEffect(Unit) { onDispose { stop() } }
    fun listen(url: String) {
        val playing = current == url
        stop()
        if (playing) return
        vm.app.deck?.pause()
        try {
            current = url
            val p = MediaPlayer()
            player = p
            p.setOnPreparedListener { if (player === it) it.start() }
            p.setOnCompletionListener { if (player === it) stop() }
            p.setOnErrorListener { _, _, _ ->
                stop()
                state = "试听失败，请刷新私有音色链接"
                true
            }
            p.setDataSource(vm.app, Uri.parse(url))
            p.prepareAsync()
        } catch (_: Exception) {
            stop()
            state = "无法试听，请重新同步或选择音频"
        }
    }
    fun job(label: String, block: suspend () -> String) {
        stop()
        state = ""
        vm.run(label) {
            state =
                try {
                    block()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.userMessage()
                }
        }
    }
    val pick =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                consent = false
                selected = null
                sample = null
                job("读取本机音频") {
                    sample = vm.io { reference(vm.app, uri) }
                    selected = uri
                    "已在本机检查，尚未上传"
                }
            }
        }
    if (confirm != 0) {
        val mode = confirm
        val file = sample
        val title =
            when (mode) {
                1 -> "仅设计试听"
                2 -> "生成并保存到 MOSS"
                else -> "上传并注册到 MOSS"
            }
        val cost =
            if (mode == 3) "上传选中的音频和名称，创建云端私有音色。请确认你有权使用这段录音和声音。"
            else
                "将把声音描述和试听文本交给 MOSS。本次预计 ${vm.options.prices.design.amount(line.trim().characters().toLong()).yuan()}，最终以平台扣费为准。" +
                    if (mode == 2) "本次生成的声音将直接保存为私有音色，与此前试听可能不同。" else "本次只返回试听链接，之后再保存需重新生成并计费。"
        Confirm(title, cost, "确认", { confirm = 0 }) {
            confirm = 0
            val desc = instruction
            val words = line
            val label = name
            job(title) {
                if (mode == 3 && file != null) {
                    check(consent)
                    val v = vm.io {
                        vm.app.api.register(key, label, file).also {
                            vm.db.rememberVoices(key, listOf(it))
                        }
                    }
                    sample = null
                    selected = null
                    consent = false
                    page = 0
                    "已注册 ${v.name}，请刷新列表获取云端试听链接"
                } else {
                    val output = vm.io {
                        vm.app.api.design(key, desc, words, mode == 2).also { d ->
                            d.voice?.let { vm.db.rememberVoices(key, listOf(it)) }
                        }
                    }
                    result = output
                    if (mode == 2) "已保存到私有音色，角色选声中可直接绑定" else "试听已就绪，链接有时效"
                }
            }
        }
    }
    Modal(if (actor == null) "声音工作室" else "为「${actor.name}」选声", dismiss) {
        if (key.isBlank() || vm.draft.moss.trim() != key) {
            Hint("请先在设置中保存 MOSS 密钥，再打开声音工作室。")
            return@Modal
        }
        Chips(listOf("私有音色", "设计", "注册"), page) {
            stop()
            page = it
            state = ""
        }
        if (vm.busy.isNotBlank()) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Hint(vm.busy)
        }
        if (state.isNotBlank()) Hint(state, tint = colors.primary)
        when (page) {
            0 -> {
                val list =
                    vm.data.voices.filter {
                        it.personal &&
                            (it.id.contains(query, true) || it.name.contains(query, true))
                    }
                MainButton("刷新私有音色", Modifier.fillMaxWidth(), idle) {
                    job("同步私有音色") {
                        val size = vm.io {
                            val entries = vm.app.api.voices(key, true)
                            vm.db.rememberVoices(key, entries, true)
                            entries.size
                        }
                        "已同步 $size 个私有音色"
                    }
                }
                Hint(
                    if (choose != null) "选用后返回角色页，点保存才会替换原音色。" else "仅手动使用。前往本书的角色与音色，选中角色后切换到「私有」。"
                )
                if (vm.data.voices.any { it.personal })
                    OutlinedTextField(
                        query,
                        { query = it },
                        Modifier.fillMaxWidth(),
                        label = { Text("查找名称或 ID") },
                        singleLine = true,
                    )
                var limit by remember { mutableIntStateOf(12) }
                for (v in list.take(limit)) {
                    HorizontalDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(v.name, Modifier.weight(1f))
                        if (v.sample.isNotEmpty())
                            TextButton({ listen(v.sample) }) {
                                Text(if (current == v.sample) "停止" else "试听")
                            }
                    }
                    if (choose != null && v.available)
                        TextButton({ choose(v) }, enabled = idle) { Text("选用此音色") }
                    SelectionContainer {
                        Hint((if (v.available) "可绑定" else v.status) + " · " + v.id)
                    }
                }
                if (list.size > limit) TextButton({ limit += 12 }) { Text("显示更多") }
            }
            1 -> {
                Hint(
                    "MOSS Voice Design 2.0 · 每万输入字符 ¥${vm.options.prices.design.price.decimal()}。每次生成单独计费，试听后再生成，声音可能变化。"
                )
                OutlinedTextField(
                    instruction,
                    { instruction = it.take(800) },
                    Modifier.fillMaxWidth(),
                    minLines = 2,
                    label = { Text("声音描述") },
                    placeholder = { Text("温暖的中年女声，语气从容，语速稍慢") },
                )
                OutlinedTextField(
                    line,
                    { line = it.take(300) },
                    Modifier.fillMaxWidth(),
                    minLines = 2,
                    label = { Text("试听文本 · ${line.length}/300") },
                )
                if (examples.isNotEmpty()) {
                    TextButton({
                        line = examples[example % examples.size]
                        example++
                    }) {
                        Text(if (example == 0) "用本书台词试听" else "换一句本书台词")
                    }
                    Hint("仅填入文本框，确认生成后才发送给 MOSS。")
                }
                val ok = idle && instruction.isNotBlank() && line.isNotBlank()
                val estimate =
                    vm.options.prices.design.amount(line.trim().characters().toLong()).yuan()
                OutlinedButton({ confirm = 1 }, Modifier.fillMaxWidth(), enabled = ok) {
                    Text("仅生成试听 · 约 $estimate")
                }
                MainButton("生成并保存音色 · 约 $estimate", Modifier.fillMaxWidth(), ok) { confirm = 2 }
                result?.let { d ->
                    if (d.sample.isNotEmpty())
                        TextButton({ listen(d.sample) }) {
                            Text(if (current == d.sample) "停止" else "播放上次生成结果")
                        }
                    d.voice?.let { v ->
                        SelectionContainer { Text(v.id) }
                        if (choose != null)
                            MainButton("选用刚生成的音色", Modifier.fillMaxWidth(), idle) { choose(v) }
                    }
                }
            }
            else -> {
                Hint("请选单人、清晰的授权录音。WAV、MP3、FLAC、M4A，最长 30 秒，最大 10 MB。")
                OutlinedButton({ pick.launch(arrayOf("audio/*")) }, enabled = idle) {
                    Text("选择本机录音")
                }
                sample?.let { f ->
                    Hint("${f.ext.uppercase()} · ${f.ms/1000.0} 秒 · ${f.bytes.size/1000} KB")
                    selected?.let { uri ->
                        TextButton({ listen(uri.toString()) }) {
                            Text(if (current.isBlank()) "试听录音" else "停止")
                        }
                    }
                    OutlinedTextField(
                        name,
                        { name = it.take(50) },
                        Modifier.fillMaxWidth(),
                        label = { Text("音色名称 · 可选") },
                        singleLine = true,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(consent, { consent = it })
                        Text("我拥有上传、克隆和使用该声音的授权")
                    }
                    MainButton("上传并注册私有音色", Modifier.fillMaxWidth(), idle && consent) {
                        confirm = 3
                    }
                }
            }
        }
    }
}
