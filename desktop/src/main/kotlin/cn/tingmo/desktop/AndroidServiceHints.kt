package cn.tingmo.desktop

import org.json.JSONObject

private val textModels =
    setOf("deepseek-flash", "deepseek-v4-flash", "deepseek-v4-flash-vision-exp", "deepseek-v4-pro")
private val fishModels =
    setOf("s3-pro-free", "s2.1-pro-free", "s3-pro", "drama-3", "s2.1-pro", "s2-pro")
private val mimoText = setOf("mimo-v2.6-flash", "mimo-v2.6-pro", "mimo-v2.6-pro-ultraspeed")
private val presets = setOf("冰糖", "苏打", "茉莉", "白桦", "Mia", "Milo", "Chloe", "Dean")
private val authModes = setOf("Bearer", "x-api-key", "api-key", "Authorization")
private val languages =
    setOf("Chinese", "English", "Japanese", "Korean", "French", "German", "Spanish", "Russian")

private fun JSONObject.pick(key: String, values: Set<String>) =
    (opt(key) as? String)?.takeIf { it in values }

private fun JSONObject.amount(key: String): Double? =
    when (val value = opt(key)) {
        is Number -> value.toDouble()
        is String -> value.takeIf { it.length in 1..24 }?.toDoubleOrNull()
        else -> null
    }?.takeIf { it.isFinite() && it in 0.0..1_000_000.0 }

/**
 * Never return a foreign object, a key, a custom model, a URL, a template or a voice ID. The helper
 * exits after a single archive. Only these fixed slot names and typed hints cross the process
 * boundary. A saved profile or a selection is not consent to use a service.
 */
internal fun mobileServiceHints(options: JSONObject, services: JSONObject): JSONObject {
    val result = JSONObject()
    val speech = services.opt("speech")
    val text = services.opt("text")
    val prices =
        (options.opt("prices") as? String)
            ?.takeIf { it.length in 1..32768 }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
    fun slot(name: String, selected: Boolean): JSONObject {
        val textSlot = name in setOf("deepseek", "mimoChat", "openAi", "anthropic")
        val key = if (textSlot) "llmTimeoutSeconds" else "ttsTimeoutSeconds"
        val timeout = (options.opt(key) as? Int)?.takeIf { it in 1..3600 }
        return JSONObject()
            .put("active", selected)
            .put("timeoutSeconds", timeout)
            .also { result.put(name, it) }
    }
    val model = options.pick("model", textModels)
    if (services.has("ds") || model != null) {
        val draft = slot("deepseek", text == "DEEPSEEK").put("model", model)
        val band = if (model == "deepseek-v4-pro") "pro" else "flash"
        if (model != null) {
            val plan = prices?.optJSONObject(band)
            val off = plan?.optJSONObject("off")
            plan?.optJSONObject("peak")?.let { peak ->
                draft
                    .put("price", peak.amount("input"))
                    .put("outputPrice", peak.amount("output"))
                    .put("cachedPrice", peak.amount("cached"))
                if (
                    off != null &&
                        listOf("input", "output", "cached").all { key ->
                            peak.amount(key) != null && off.amount(key) != null
                        }
                ) {
                    draft.put(
                        "offPeak",
                        JSONObject()
                            .put("price", off.amount("input"))
                            .put("outputPrice", off.amount("output"))
                            .put("cachedPrice", off.amount("cached")),
                    )
                }
            }
        }
    }
    val streaming = options.opt("streaming") as? Boolean
    val merge = options.opt("mergeShortV2") as? Boolean
    val workers = (options.opt("parallelism") as? Int)?.takeIf { it in 1..4 }
    if (services.has("moss") || streaming != null || merge != null || workers != null) {
        slot("moss", speech == "moss")
            .put("streaming", streaming)
            .put("merge", merge)
            .put("concurrency", workers)
            .put("price", prices?.amount("speech"))
            .put("designPrice", prices?.amount("design"))
    }
    services.optJSONObject("fish")?.let {
        slot("fish", speech == "fish")
            .put("model", it.pick("model", fishModels))
            .put("merge", merge)
    }
    services.optJSONObject("mimo")?.let {
        val mode = it.pick("mode", setOf("PRESET", "DESIGN", "CLONE"))
        val draft = slot("mimo", speech == "mimo").put("mode", mode)
        if (mode == "PRESET") draft.put("voice", it.pick("voice", presets))
        val llm = it.pick("textModel", mimoText)
        if (llm != null || text == "MIMO") slot("mimoChat", text == "MIMO").put("model", llm)
    }
    for ((name, api) in listOf("openAi" to "OPENAI", "anthropic" to "ANTHROPIC")) {
        services.optJSONObject(name)?.let {
            slot(name, text == api)
                .put("auth", it.pick("auth", authModes))
                .put("modern", it.opt("modern") as? Boolean)
                .put("price", it.amount("input"))
                .put("outputPrice", it.amount("output"))
                .put("cachedPrice", it.amount("cached"))
        }
    }
    fun custom(name: String, cfg: JSONObject?, selected: Boolean) {
        if (cfg == null) return
        val draft =
            slot(name, selected)
                .put("auth", cfg.pick("auth", authModes))
                .put("language", cfg.pick("language", languages))
                .put("speed", cfg.amount("speed")?.takeIf { it in 0.25..4.0 })
                .put("pitch", cfg.amount("pitch")?.takeIf { it in 0.25..4.0 })
        if (name != "reader") draft.put("price", cfg.amount("price"))
    }
    custom("custom", services.optJSONObject("custom"), speech == "custom")
    custom("reader", services.optJSONObject("reader"), false)
    val sample = services.optJSONObject("samples")?.optJSONObject("http")
    if (sample?.has("key") == true) custom("sample", sample, false)
    return result
}
