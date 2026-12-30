package cn.tingmo.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** These tasks have no TTS history. They must never enter the book's speech queue. */
internal val hubToolGroups =
    linkedMapOf(
        "asr" to "识别",
        "align" to "对齐",
        "sep" to "分离",
        "vc" to "换声",
        "gen" to "音频生成",
        "vevo2" to "Vevo 2",
    )
internal val hubToolModels =
    HubModels.all
        .filter { !it.tts || it.id == "vevo2" }
        .groupBy {
            if (it.id == "vevo2") it.id else it.task
        }
internal val hubVevoRoutes =
    linkedMapOf(
        "zero_shot_tts" to "参考音朗读",
        "text_to_singing" to "文字转歌声",
        "svs" to "歌声合成",
        "style_preserved_vc" to "换声 · 保留风格",
        "style_converted_vc" to "换声 · 转换风格",
        "editing" to "音频编辑",
        "style_preserved_svc" to "歌声转换 · 保留风格",
        "style_converted_svc" to "歌声转换 · 转换风格",
        "singing_style_conversion" to "演唱风格转换",
        "humming_to_singing" to "哼唱转歌声",
        "instrument_to_singing" to "乐器转歌声",
    )

internal data class HubToolInput(
    val model: HubModel,
    val language: String = model.defaultLanguage,
    val text: String = "",
    val extra: String = "",
    val route: String = if (model.id == "vevo2") "style_preserved_vc" else "",
) {
    val vevo
        get() = model.id == "vevo2"

    val allowsSource
        get() = model.task != "gen"

    val needsSource
        get() =
            allowsSource &&
                (!vevo ||
                    route.endsWith("_vc") ||
                    route.endsWith("_svc") ||
                    route in
                        setOf(
                            "singing_style_conversion",
                            "humming_to_singing",
                            "instrument_to_singing",
                        ))

    val needsText
        get() =
            model.task in setOf("align", "gen") ||
                vevo && route in setOf("zero_shot_tts", "text_to_singing")

    val allowsText
        get() = needsText || vevo || model.id == "qwen3_asr"

    /** Paths can only come from this task's upload responses. */
    fun request(hasSource: Boolean, hasReference: Boolean): JSONObject {
        require(!model.tts || vevo) { "请在朗读设置中使用此模型" }
        require(if (vevo) route in hubVevoRoutes else route.isEmpty()) { "请选择有效的任务类型" }
        require(!needsSource || hasSource) { "请选择原音 WAV" }
        require(allowsSource || !hasSource) { "此模型不接收原音" }
        require(model.needsRef == hasReference) { "请检查参考音选择" }
        require(!needsText || text.isNotBlank()) { "请填写文本" }
        require(!vevo || hasSource || text.isNotBlank()) { "请提供原音或文本" }
        require(allowsText || text.isBlank()) { "此模型不接收文本" }
        require(text.length <= 65536) { "文本请控制在 65536 字以内" }
        require(
            if (model.languages.isEmpty()) language.isEmpty() else language in model.languages
        ) {
            "请选择有效的语种"
        }
        return JSONObject().apply {
            if (vevo) put("task_route", route)
            if (text.isNotBlank()) put("text", text.trim())
            if (language.isNotEmpty()) put("language", language)
            put("options", model.options(extra))
        }
    }

    suspend fun submit(
        hub: AudioCppHub,
        selected: HubInstance,
        source: ByteArray?,
        reference: ByteArray?,
        report: (String) -> Unit = {},
    ): String {
        require(selected.modelId == model.id) { "实例与工具不匹配" }
        val payload = request(source != null, reference != null)
        source?.let(::validateHubWave)
        reference?.let(::validateHubWave)
        // Require an exact ID match. A name collision must not redirect a stale selection.
        report("核对实例")
        val instance =
            hub.instances().singleOrNull { it.id == selected.id && it.modelId == model.id }
                ?: error("所选实例未就绪，请刷新后重选")
        if (source != null) {
            report("上传原音")
            payload.put("audio", hub.upload(source))
        }
        if (reference != null) {
            report("上传参考音")
            payload.put("voice_ref", hub.upload(reference))
        }
        currentCoroutineContext().ensureActive()
        report("提交任务")
        return hub.submit(instance, payload)
    }
}

internal class HubToolTrack(val label: String, private val encoded: String) {
    // Decode only the chosen stem, never all tracks at once.
    fun wav(): ByteArray = hubDecodeAudio(encoded).also(::validateHubWave)
}

internal class HubToolResult(val text: String, val json: String, val tracks: List<HubToolTrack>)

internal fun hubToolResult(model: HubModel, result: JSONObject): HubToolResult {
    val text = (result.opt("text") as? String).orEmpty()
    if (model.output in setOf("json", "text")) {
        require(result.length() > 0) { "Hub 未返回结果" }
        return HubToolResult(text, result.toString(2), emptyList())
    }
    val summary = JSONObject()
    val tracks =
        buildList<HubToolTrack> {
            fun addTrack(obj: JSONObject, label: String) {
                val encoded = (obj.opt("audio") as? String)?.takeIf { it.isNotBlank() } ?: return
                add(HubToolTrack(label, encoded))
            }
            val stems = result.optJSONArray("named_audio_outputs")
            if (stems != null) {
                require(stems.length() <= 32) { "音轨数量异常" }
                repeat(stems.length()) { i ->
                    val stem = stems.optJSONObject(i) ?: return@repeat
                    val id =
                        (stem.opt("id") as? String).orEmpty().filterNot(Char::isISOControl).take(40)
                    val label =
                        when (id.lowercase()) {
                            "vocals",
                            "vocal" -> "人声"
                            "drums" -> "鼓"
                            "bass" -> "贝斯"
                            "other" -> "其他"
                            "instrumental",
                            "accompaniment" -> "伴奏"
                            else -> id.ifBlank { "音轨 " + (i + 1) }
                        }
                    addTrack(stem, label)
                }
            }
            // The Hub "other" panel exposes both outputs if present. Separation
            // uses the generic stream only when no named stems were produced.
            if (isEmpty() || model.task != "sep") addTrack(result, "输出音频")
        }
    require(tracks.isNotEmpty()) { "Hub 未返回可用的音频" }
    for (key in result.keys()) when (key) {
        "audio" -> Unit
        "named_audio_outputs" -> {
            val stems = result.optJSONArray(key) ?: continue
            val metadata = JSONArray()
            repeat(stems.length()) { i ->
                val item = stems.optJSONObject(i) ?: return@repeat
                val fields = JSONObject()
                for (field in listOf("id", "sample_rate", "channels")) if (item.has(field))
                    fields.put(field, item.opt(field))
                metadata.put(fields)
            }
            summary.put(key, metadata)
        }
        else -> summary.put(key, result.opt(key))
    }
    return HubToolResult(text, if (summary.length() > 0) summary.toString(2) else "", tracks)
}

internal suspend fun receiveHubTool(
    hub: AudioCppHub,
    model: HubModel,
    id: String,
    report: (String) -> Unit = {},
): HubToolResult {
    hub.awaitTask(id, model.id, report = report)
    report("读取结果")
    val data = hub.result(id)
    return withContext(Dispatchers.Default) { hubToolResult(model, data) }
}
