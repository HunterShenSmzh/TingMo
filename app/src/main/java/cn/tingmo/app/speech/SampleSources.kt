package cn.tingmo.app

import android.media.MediaDataSource
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class SampleSource(val label: String, val designer: String = "") {
    HUB("AudiocppHub自动匹配"),
    MOSS("MOSS 声音设计"),
    BREEZE("BreezeTTS 2", BREEZE_MODEL),
    QWEN("Qwen3 VoiceDesign", "qwen3_tts_voicedesign"),
    OMNI("OmniVoice", "omnivoice"),
    QWEN_PRESET("Qwen3 预置音色", "qwen3_tts_customvoice"),
    IRODORI("Irodori TTS · 日语", "irodori_tts"),
    FISH("Fish 免费"),
    CUSTOM("自定义免费"),
    MIMO("MiMo 设计"),
}

internal val helperModels = listOf("qwen3_tts_voicedesign", BREEZE_MODEL, "omnivoice", "qwen3_tts_customvoice")
internal const val SAMPLE_TEMPLATE =
    """{"model":"{{model}}","input":"{{input}}","voice":"{{voice}}","instructions":"{{prompt}}","language":"{{lang}}","response_format":"wav"}"""

/** The prose provider and the optional sample provider never inherit each other's endpoint or model. */
data class SampleSettings(
    val primary: SampleSource = SampleSource.HUB,
    val fallback: SampleSource? = null,
    val hubModel: String = "",
    val designerAddress: String = "",
    val narrators: Map<String, String> = emptyMap(),
    val fishModel: FishModel = FishModel.S3_FREE,
    val fishIds: String = "",
    val custom: CustomTts = CustomTts(template = SAMPLE_TEMPLATE, price = "0"),
    val choices: Map<String, String> = emptyMap(),
) {
    val sources get() = listOfNotNull(primary, fallback).distinct()

    internal fun address(cfg: Options) = designerAddress.ifBlank { cfg.hub.address }

    internal fun validate(cfg: Options) {
        require(narrators.size <= 64 && narrators.all { (scope, ref) ->
            customScopePattern.matches(scope) && ref.matches(Regex("[a-f0-9]{64}"))
        }) { "旁白样音设置异常" }
        require(hubModel.isEmpty() || hubModel in helperModels) { "请选择支持制样的 Hub 模型" }
        require(fishModel.free) { "Fish 制样请选择免费模型" }
        if (fallback != null) {
            require(fallback != primary) { "备用样音来源不能与首选相同" }
        }
        require(fishIds.length <= 8000 && fishIds.voiceIds().all { fishId.matches(it) }) {
            "Fish 样音 ID 应为 32 位十六进制字符，每行一个"
        }
        require(choices.size <= 64 && choices.all { (k, v) ->
            k.matches(Regex("[a-zA-Z0-9_:-]{1,100}")) &&
                v.split(':').let { ids -> ids.size in 1..2 && ids.all { id -> SampleSource.entries.any { it.name == id } } }
        }) { "请重新选择样音来源" }
        if (SampleSource.FISH in sources && !cfg.usesFish)
            require(cfg.fish.key.isNotBlank()) { "请先填写 Fish Audio 密钥" }
        if (SampleSource.MIMO in sources) cfg.mimo.validate(true)
        if (SampleSource.MOSS in sources && cfg.provider !== MossSpeech) require(cfg.moss.isNotBlank()) { "请填写 MOSS 密钥" }
        if (designerAddress.isNotBlank() || !cfg.usesNativeHub && sources.any { it.designer.isNotEmpty() } ||
            SampleSource.HUB in sources && !cfg.usesHub && cfg.explicitSamples) hubEndpoint(address(cfg))
        if (SampleSource.CUSTOM in sources) {
            custom.validate()
            require(!custom.requiresAudio && rateValue(custom.price) == 0.0) {
                "样音接口必须是免费服务，不能再请求参考音"
            }
            require(custom.dynamicVoice || custom.hasVoiceId && custom.availableIds.isNotEmpty()) {
                "样音模板需要描述或可用的音色 ID 列表"
            }
        }
    }

    internal fun encode() = JSONObject()
        .put("primary", primary.name).put("fallback", fallback?.name.orEmpty())
        .apply { if (designerAddress.isNotEmpty()) put("designerAddress", designerAddress) }
        .apply { if (choices.isNotEmpty()) put("choices", JSONObject(choices)) }
        .apply { if (narrators.isNotEmpty()) put("narrators", JSONObject(narrators)) }
        .put("hubModel", hubModel).put("fishModel", fishModel.id).put("fishIds", fishIds)

    internal fun sourceKey(cfg: Options): String {
        val key = encode().apply { remove("choices") }
        if (SampleSource.MOSS in sources) key.put("mossAccount", cfg.moss.digest())
        if (sources.any { it.designer.isNotEmpty() || it == SampleSource.HUB && cfg.explicitSamples }) key.put("hub", address(cfg))
        if (SampleSource.FISH in sources && !cfg.usesFish) key.put("fishAccount", cfg.fish.key.digest())
        if (SampleSource.MIMO in sources) key.put("mimoAccount", cfg.mimo.key.digest())
        if (SampleSource.CUSTOM in sources)
            key.put("http", custom.encode()).put("account", custom.access.key.digest())
        return key.toString().digest()
    }

    companion object {
        internal fun decode(o: JSONObject, custom: CustomTts? = null) = SampleSettings(
            primary = SampleSource.valueOf(o.getString("primary")),
            fallback = o.optString("fallback").takeIf { it.isNotEmpty() }?.let(SampleSource::valueOf),
            hubModel = o.optString("hubModel"),
            designerAddress = o.optString("designerAddress"),
            choices = o.optJSONObject("choices")?.let { saved ->
                saved.keys().asSequence().associateWith { saved.getString(it) }
            }.orEmpty(),
            narrators = o.optJSONObject("narrators")?.let { refs ->
                refs.keys().asSequence().associateWith { refs.getString(it) }
            }.orEmpty(),
            fishModel = FishModel.entries.single { it.free && it.id == o.getString("fishModel") },
            fishIds = o.optString("fishIds"),
            custom = custom ?: SampleSettings().custom,
        )
    }
}

internal fun String.voiceIds() = split('\n', ',', '，').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

internal fun Options.validateSampleSecrets() {
    val fields = listOf(custom.voicePool, samples.designerAddress, samples.fishIds, samples.custom.encode().toString()) +
        with(samples.custom) {
            listOf(access.url, access.header, access.headers, model, voice, prompt, voicePool, template, response)
        }
    require(secrets.none { key -> fields.any { it == key || key.length >= 6 && key in it } }) {
        "样音设置只能在密钥栏填写密钥"
    }
}

internal data class GeneratedSample(val pcm: Pcm, val text: String, val sourceId: String)

private val timbres = listOf("沉稳温润", "清朗明亮", "温和平实", "利落有力", "细腻柔和", "饱满浑厚")
private val registers = listOf("中音", "偏低音", "偏高音")
internal val voiceVariations = timbres.size * registers.size

internal fun voiceTone(actor: Actor, offset: Int): String {
    val number = (actor.name.hashCode() + offset) and Int.MAX_VALUE
    return timbres[number % timbres.size] + "，" + registers[number / timbres.size % registers.size]
}

internal fun sampleProfile(actor: Actor, language: String, offset: Int): String {
    val tone = voiceTone(actor, offset)
    val role = if (actor.name == NARRATOR) "有声书旁白" else "自然对白"
    return "${language.zh()}，$role，${actor.age.zh()}，${actor.gender.zh()}声，$tone，语速适中，吐字清楚。"
}

/** No paragraphs, user dialogue, actor names, model-authored briefs or production settings cross this boundary. */
internal suspend fun Cloud.externalSample(
    cfg: Options,
    source: SampleSource,
    actor: Actor,
    language: String,
    used: Set<String>,
    context: android.content.Context? = null,
): GeneratedSample {
    val s = cfg.samples
    check(source in s.sources) { "未启用该样音来源" }
    cfg.validateApiSecrets()
    val lang = language.takeIf { it in languages } ?: "Chinese"
    val sentence = stockVoiceSample(lang, actor.name == NARRATOR)
    if (source == SampleSource.HUB)
        return autoHubSample(checkNotNull(context), cfg, actor, lang, used)
    if (source.designer.isNotEmpty()) {
        val sampleLanguage = if (source == SampleSource.IRODORI) "Japanese" else lang
        return hubSample(checkNotNull(context), cfg.copy(hub = HubSettings(address = s.address(cfg))),
            source.designer, actor, sampleLanguage, used)
    }
    val (pcm, id) = when (source) {
        SampleSource.MOSS -> {
            require(cfg.moss.isNotBlank()) { "请先配置 MOSS 服务" }
            val profile = (0 until voiceVariations).map { sampleProfile(actor, lang, it) }
                .first { "moss:" + it.digest() !in used }
            val cost = MossSpeech.charge(sentence.characters(), design = true, prices = cfg.prices)
            val result = cfg.meterSample(cost) {
                design(cfg.moss, profile, sentence, false, cfg.ttsTimeoutSeconds)
            }
            samplePcm(sampleAudio(result.sample)) to ("moss:" + profile.digest())
        }
        SampleSource.FISH -> {
            require(s.fishModel.free && cfg.fish.key.isNotBlank()) { "仅允许使用 Fish 免费朗读模型制样" }
            val taken = used.filter { it.startsWith("fish:") }.map { it.removePrefix("fish:") }.toSet()
            val selected = if (s.fishIds.isBlank()) {
                fish.publicVoice(cfg.fish.key, actor, fishLanguage(lang), taken)?.id
            } else s.fishIds.voiceIds().firstOrNull { it.lowercase() !in taken }
            require(selected != null && fishId.matches(selected) && selected.lowercase() !in taken) {
                "Fish 没有更多可用音色，请补充 ID 或配置备用来源"
            }
            val free = FishSettings(key = cfg.fish.key, model = s.fishModel, voice = selected, design = false, auto = false)
            val body = JSONObject().put("text", sentence).put("reference_id", selected)
                .put("format", "pcm").put("sample_rate", 24000)
            Pcm(24000, cfg.meterSample(cfg.fish.copy(model = s.fishModel).charge(sentence.toByteArray().size)) {
                fish.synthesize(free, body, timeoutSeconds = cfg.ttsTimeoutSeconds)
            }, -1) to ("fish:" + selected.lowercase())
        }
        SampleSource.CUSTOM, SampleSource.MIMO -> {
            val sampleConfig = Options(ttsTimeoutSeconds = cfg.ttsTimeoutSeconds)
            val options = if (source == SampleSource.MIMO) {
                cfg.mimo.validate(true)
                sampleConfig.copy(provider = MiMoSpeech, mimo = cfg.mimo.copy(mode = MiMoMode.DESIGN))
            } else sampleConfig.copy(provider = CustomSpeech, custom = s.custom)
            val c = options.tts
            require(rateValue(c.price) == 0.0 && !c.requiresAudio) { "请为制样选择免费接口" }
            c.validate()
            val tag = if (actor.name == NARRATOR) NARRATOR else "speaker-" + actor.name.digest().take(12)
            val line = Cue(1, sentence, tag, lang = lang)
            // Compare actual template fields, excluding the changing sample sentence.
            val pool = if (c.hasVoiceId) c.availableIds else emptyList()
            val attempts = when {
                pool.isNotEmpty() -> pool.size
                "{{prompt}}" in c.template || "{{style}}" in c.template -> voiceVariations
                else -> 1
            }
            val selected = (0 until attempts).firstNotNullOfOrNull { i ->
                val voice = pool.getOrNull(i) ?: c.voice
                val profile = sampleProfile(actor, lang, i)
                val v = CustomVoice(voice, profile, profile, actor.age, actor.gender)
                // With an explicit voice list a different prompt cannot make a used ID available again.
                val selector = if (pool.isNotEmpty()) "id:$voice" else
                    CustomSpeech.render(line.copy(text = "sample", lang = "Chinese"), v.encode(), options).body.toString()
                val key = (if (source == SampleSource.MIMO) "mimo:" else "custom:") + (c.scope + "|" + selector).digest()
                if (key in used) null else v to key
            } ?: error("样音接口没有更多可用音色，请补充音色或配置备用来源")
            val request = options.provider.render(line, selected.first.encode(), options)
            val bytes = cfg.meterSample(options.copy(prices = cfg.prices).speechCharge(request.characters)) {
                options.provider.synthesize(this, request, options)
            }
            withContext(Dispatchers.Default) { samplePcm(bytes) } to selected.second
        }
        else -> error("请使用本地样音")
    }
    pcm.checkSample()
    return GeneratedSample(pcm, sentence, id)
}

/** Use the same Android MP3 decoder as export, bounded to 20 seconds of PCM16. */
internal fun samplePcm(bytes: ByteArray): Pcm {
    if (bytes.decodeToString(0, 4) == "RIFF") return hubPcm(bytes)
    val input = object : MediaDataSource() {
        override fun close() = Unit
        override fun getSize() = bytes.size.toLong()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position !in 0L until bytes.size.toLong()) return -1
            val n = minOf(size, bytes.size - position.toInt())
            bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
            return n
        }
    }
    var hz = 0
    val mono = ByteArrayOutputStream()
    input.use {
        ArchiveAudio.decodeCompressed(false, { source -> source.setDataSource(input) }) { data, rate, channels ->
            require(rate in 8000..96000 && (hz == 0 || hz == rate) && channels in 1..2)
            hz = rate
            require(data.remaining() % (channels * 2) == 0 && mono.size() + data.remaining() / channels <= hz * 40)
            data.order(ByteOrder.LITTLE_ENDIAN)
            val chunk = ByteBuffer.allocate(data.remaining() / channels).order(ByteOrder.LITTLE_ENDIAN)
            while (data.hasRemaining()) {
                val a = data.short
                chunk.putShort(if (channels == 1) a else ((a.toInt() + data.short.toInt()) / 2).toShort())
            }
            mono.write(chunk.array())
        }
    }
    require(hz > 0 && mono.size() > 0) { "未解码出语音，请改用 WAV 格式" }
    return hubPcm(Pcm(hz, mono.toByteArray(), -1).wav())
}
