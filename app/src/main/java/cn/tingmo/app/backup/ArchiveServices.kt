package cn.tingmo.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/** Only this ZIP entry contains portable API keys. Never put it in the manifest or journal. */
internal class ArchiveServices(val vault: Vault, val engine: EngineStore) {
    constructor(context: Context) : this(Vault(context), EngineStore(context))

    fun collect(): JSONObject? {
        val o = vault.read()
        val data = JSONObject()
        if (o.llm.isNotEmpty()) data.put("ds", o.llm)
        if (o.moss.isNotEmpty()) data.put("moss", o.moss)
        if (o.fish.key.isNotEmpty()) data.put("fish", o.fish.encode().put("key", o.fish.key))
        if (o.mimo.key.isNotEmpty()) data.put("mimo", o.mimo.encode().put("key", o.mimo.key))
        fun profile(name: String, config: JSONObject, access: ApiAccess) {
            if (access.key.isNotEmpty()) data.put(name, config.put("key", access.key))
        }
        profile("openAi", o.openAi.encode(), o.openAi.access)
        profile("anthropic", o.anthropic.encode(), o.anthropic.access)
        profile("custom", o.custom.encode(), o.custom.access)
        // Preserve an explicitly saved native source too. The reader Hub address isn't
        // part of a credentials backup, so resolve it for any dependent sample profile.
        val samples = o.samples
        val nativeOnly = samples == SampleSettings(primary = o.recommendedSource)
        val configured = o.usesMimo && data.has("mimo") || o.usesFish && data.has("fish") ||
            o.provider === MossSpeech && data.has("moss")
        if (samples != SampleSettings() && (!nativeOnly || configured)) {
            val c = samples.custom
            val needsHub = samples.sources.any { it.designer.isNotEmpty() || it == SampleSource.HUB }
            val portable = if (needsHub) samples.copy(designerAddress = samples.address(o)) else samples
            data.put("samples", portable.encode().put("http", c.encode().apply {
                if (c.access.key.isNotBlank()) put("key", c.access.key)
            }))
        }
        val activeKey = if (o.textApi == TextApi.DEEPSEEK) o.llm else o.chat.access.key
        if (activeKey.isNotEmpty()) data.put("text", o.textApi.name)
        if (o.usesFish && data.has("fish")) data.put("speech", "fish")
        else if (o.usesMimo && data.has("mimo")) data.put("speech", "mimo")
        else if (o.usesCustom && data.has("custom")) data.put("speech", "custom")
        else if (o.provider === MossSpeech && data.has("moss")) data.put("speech", "moss")

        // A saved HTTP key may be dormant while the system reader is selected.
        val cfg = engine.load()
        if (engine.hasKey(cfg)) {
            data.put(
                "reader",
                JSONObject()
                    .put("key", engine.token(cfg.copy(http = true)))
                    .put("http", cfg.http)
                    .put("url", cfg.url)
                    .put("auth", cfg.auth)
                    .put("model", cfg.model)
                    .put("apiVoice", cfg.apiVoice)
                    .put("template", cfg.template)
                    .put("response", cfg.response)
                    .put("language", cfg.language)
                    .put("speed", cfg.speed.toDouble())
                    .put("pitch", cfg.pitch.toDouble())
                    .put("chunk", cfg.chunk)
                    .put("metering", cfg.metering.name)
                    .put("unitPrice", cfg.unitPrice)
                    .put("billingLabel", cfg.billingLabel),
            )
        }
        return data.takeIf { it.length() > 0 }
    }

    private fun JSONObject.credential(field: String): String {
        val value = get(field)
        require(value is String && value.isNotBlank() && value.trim() == value) { "备份中的密钥格式有误" }
        return value
    }

    private fun JSONObject.access() =
        ApiAccess.decode(this).copy(key = credential("key")).also {
            it.fields()
            if (it.url.isNotBlank()) apiEndpoint(it.url)
        }

    // Validate and re-encrypt before changing any preferences. A missing service never
    // receives an existing local key, even if the archive contains a different endpoint.
    fun prepare(data: JSONObject): List<SharedPreferences.Editor> {
        val names = setOf("ds", "moss", "fish", "mimo", "openAi", "anthropic", "custom", "text", "speech", "reader", "samples")
        require(data.keys().asSequence().all { it in names }) { "备份包含未知服务" }
        fun official(name: String): String {
            if (!data.has(name)) return ""
            return data.credential(name).also { key -> require(key.all { it.code in 33..126 }) }
        }
        fun profile(name: String) = if (data.has(name)) data.getJSONObject(name) else null
        val text = if (data.has("text")) TextApi.valueOf(data.getString("text")) else null
        val speech =
            when (if (data.has("speech")) data.getString("speech") else null) {
                null -> null
                "moss" -> MossSpeech
                "fish" -> FishSpeech
                "mimo" -> MiMoSpeech
                "custom" -> CustomSpeech
                else -> error("备份中的语音服务无效")
            }
        val options =
            Options(
                llm = official("ds"),
                moss = official("moss"),
                mimo = profile("mimo")?.let { MiMoSettings.decode(it, it.credential("key")) } ?: MiMoSettings(),
                fish = profile("fish")?.let { FishSettings.decode(it, it.credential("key")) }
                    ?: FishSettings(),
                openAi =
                    profile("openAi")?.let { ChatEndpoint.decode(it, it.access()) }
                        ?: ChatEndpoint(),
                anthropic =
                    profile("anthropic")?.let { ChatEndpoint.decode(it, it.access()) }
                        ?: ChatEndpoint(),
                custom =
                    profile("custom")?.let { CustomTts.decode(it, it.access()) } ?: CustomTts(),
                samples = profile("samples")?.let { s ->
                    val h = s.getJSONObject("http")
                    val access = if (h.has("key")) h.access() else ApiAccess.decode(h)
                    SampleSettings.decode(s, CustomTts.decode(h, access))
                } ?: SampleSettings(),
                textApi = text ?: TextApi.DEEPSEEK,
                provider = speech ?: MossSpeech,
            )
        options.validateApiSecrets()
        options.samples.validate(options)
        if (text == TextApi.DEEPSEEK) require(options.llm.isNotEmpty())
        else if (text != null) options.chat.validate(text)
        if (text == TextApi.MIMO) options.mimo.validate(true)
        if (speech === MossSpeech) require(options.moss.isNotEmpty())
        if (speech === FishSpeech) require(options.fish.key.isNotEmpty())
        if (speech === MiMoSpeech) options.mimo.validate(true)
        if (speech === CustomSpeech) options.custom.validate()

        return buildList {
            if (options.secrets.isNotEmpty() || data.has("samples"))
                add(vault.serviceEditor(options, merge = true, text = text, speech = speech,
                    restoreSamples = data.has("samples")))
            profile("reader")?.let { r ->
                val cfg =
                    engine
                        .load()
                        .copy(
                            http = r.getBoolean("http"),
                            url = r.getString("url"),
                            auth = r.getString("auth"),
                            model = r.getString("model"),
                            apiVoice = r.getString("apiVoice"),
                            template = r.getString("template"),
                            response = r.getString("response"),
                            language = r.getString("language"),
                            speed = r.getDouble("speed").toFloat(),
                            pitch = r.getDouble("pitch").toFloat(),
                            chunk = r.getInt("chunk"),
                            metering = EngineMeter.valueOf(r.getString("metering")),
                            unitPrice = r.getString("unitPrice"),
                            billingLabel = r.getString("billingLabel"),
                        )
                cfg.endpoint()
                add(engine.prepare(cfg, r.credential("key"), options.secrets))
            }
            require(isNotEmpty()) { "备份中缺少服务密钥" }
        }
    }
}
