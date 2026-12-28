package cn.tingmo.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun VoiceShelfPicker(vm: Reader, cfg: Options, ref: String, select: (ShelfVoice) -> Unit) {
    val shelf = remember { VoiceShelf(vm.app) }
    val selected = remember(ref) { shelf.entry(ref) }
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = true }, Modifier.fillMaxWidth(), shape = small) {
        Text(selected?.let { "音色库 · " + it.name } ?: "从音色库选择", maxLines = 2)
    }
    if (!open) return
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf(emptyList<ShelfVoice>()) }
    var search by remember { mutableStateOf("") }
    var filter by remember { mutableIntStateOf(0) }
    var limit by remember { mutableIntStateOf(20) }
    var more by remember { mutableIntStateOf(1) }
    var busy by remember { mutableStateOf(true) }
    var note by remember { mutableStateOf("") }
    var sample by remember { mutableStateOf<Pcm?>(null) }
    var name by remember { mutableStateOf("") }
    var words by remember { mutableStateOf("") }
    val transcript = cfg.usesFish || cfg.usesHub && cfg.hub.model.needsTranscript ||
        cfg.usesCustom && "{{reference_text}}" in cfg.tts.template
    fun task(action: suspend () -> Unit) {
        busy = true
        note = ""
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { note = e.userMessage() }
            finally { busy = false }
        }
    }
    fun add(rows: List<ShelfVoice>) {
        entries = (rows + entries).distinctBy { it.key }
        limit = 20
    }
    suspend fun choose(v: ShelfVoice) {
        withContext(Dispatchers.IO) { shelf.choose(v, cfg.referenceDestination) }
        val voice = if (cfg.provider === MossSpeech && v.origin != "MOSS") {
            val id = shelf.registerMoss(v, cfg, vm)
            ShelfVoice("MOSS", id, v.name, owner = cfg.moss.digest())
        } else v
        select(voice)
        open = false
    }
    LaunchedEffect(cfg) {
        task { add(withContext(Dispatchers.IO) { shelf.catalog(vm.db, cfg) }) }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) task {
            sample = withContext(Dispatchers.IO) {
                val bytes = vm.app.contentResolver.openInputStream(uri)?.use { it.readLimited(10_000_000) }
                    ?: error("无法读取音频")
                samplePcm(bytes).also { it.checkSample() }
            }
        }
    }
    val sources = buildList {
        add("全部")
        add("本机")
        if (cfg.moss.isNotEmpty()) add("MOSS")
        if (cfg.mimo.key.isNotEmpty()) add("MiMo")
        if (cfg.fish.key.isNotEmpty()) add("Fish")
        if (cfg.shelfHubs.isNotEmpty()) add("Hub")
        if (entries.any { it.origin.startsWith("自定义") }) add("自定义")
    }
    val current = sources.getOrNull(filter) ?: "全部"
    val list = remember(entries, current, search) {
        entries.filter { v ->
            (current == "全部" || current == "本机" && shelf.cached(v) || v.origin.startsWith(current)) &&
                (v.name.contains(search, true) || v.id.contains(search, true) || v.origin.contains(search, true))
        }
    }
    Modal("音色库", { open = false }) {
        if (sample != null) {
            Field("音色名称", name) { name = it.take(60) }
            Field(if (transcript) "样音原文" else "样音原文 · 可选", words, 2) { words = it.take(400) }
            MainButton("导入并使用", enabled = !busy && name.isNotBlank() && (!transcript || words.isNotBlank())) {
                task {
                    val v = withContext(Dispatchers.IO) { shelf.importSample(name, checkNotNull(sample), words) }
                    choose(v)
                }
            }
            TextButton({ sample = null }) { Text("取消导入") }
        } else {
            Field("搜索名称或音色 ID", search) { search = it; more = 1; limit = 20 }
            WrappedChips(sources, filter) { filter = it; limit = 20; more = 1 }
            if (current == "本机" || current == "全部")
                TextButton({ import.launch(arrayOf("audio/*")) }, enabled = !busy) { Text("导入样音 · 2–20 秒") }
            if (current in listOf("MOSS", "Fish", "Hub")) {
                fun fetch(mine: Boolean, hub: String = "") = task {
                    val rows = withContext(Dispatchers.IO) {
                        when (current) {
                            "Hub" -> AudioCppHub(hub).voices().map {
                                val prefix = if (cfg.shelfHubs.size == 1) "" else if (hub == cfg.shelfHubs.first()) "朗读 · " else "制样 · "
                                ShelfVoice("Hub 音色库", it.id, prefix + it.name, it.transcript, hub.digest())
                            }
                            "MOSS" -> vm.app.api.voices(cfg.moss, mine, search).filter { it.available && !it.hidden }
                                .map { ShelfVoice("MOSS", it.id, it.name, owner = cfg.moss.digest()) }
                            else -> vm.app.api.fish.voices(cfg.fish.key, search, mine, if (mine) 1 else more)
                                .voices.map { ShelfVoice("Fish", it.id, it.name, owner = cfg.fish.key.digest()) }
                        }
                    }
                    if (current == "Fish" && !mine && rows.isNotEmpty()) more++
                    if (rows.isEmpty()) note = "没有更多音色" else add(rows)
                }
                Row {
                    if (current == "Hub") {
                        cfg.shelfHubs.forEachIndexed { i, address ->
                            TextButton({ fetch(false, address) }, enabled = !busy) {
                                Text(if (cfg.shelfHubs.size == 1) "读取在线列表" else if (i == 0) "朗读 Hub" else "制样 Hub")
                            }
                        }
                    } else {
                        TextButton({ fetch(false) }, enabled = !busy) {
                            Text(if (current == "Fish" && more > 1) "加载下一页" else "读取在线列表")
                        }
                        TextButton({ fetch(true) }, enabled = !busy) { Text("我的音色") }
                    }
                }
            }
            Hint("样音会发给${cfg.engineName}。在线音色首次使用时制样，可能计费。")
            if (list.isEmpty() && !busy) Hint("暂无匹配音色")
            list.take(limit).forEach { v ->
                val needsText = transcript && v.words.isBlank()
                TextButton({ task { choose(v) } }, enabled = !busy && !needsText, modifier = Modifier.fillMaxWidth()) {
                    Text(v.name.ifBlank { v.id }.take(60), Modifier.weight(1f), maxLines = 2)
                    Spacer(Modifier.width(6.dp))
                    Hint(if (needsText) "缺少原文" else if (shelf.cached(v)) "本机" else v.origin.substringBefore(':'))
                }
            }
            if (list.size > limit) TextButton({ limit += 20 }) { Text("显示更多") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (note.isNotBlank()) Hint(note, tint = colors.error)
    }
}
