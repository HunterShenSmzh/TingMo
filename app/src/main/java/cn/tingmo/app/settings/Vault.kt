package cn.tingmo.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal fun deviceKey(alias: String): SecretKey {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(alias, null) as? SecretKey)?.let {
        return it
    }
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(
        KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
    )
    return generator.generateKey()
}

class Vault internal constructor(context: Context, private val secret: () -> SecretKey) {
    constructor(context: Context) : this(context, { deviceKey("tingmo-api-v1") })

    private val prefs = context.getSharedPreferences("options", Context.MODE_PRIVATE)
    private val shelf = VoiceShelf(context)

    private fun encrypt(value: String, scope: String = ""): String {
        if (value.isBlank()) return ""
        val aes = Cipher.getInstance("AES/GCM/NoPadding")
        aes.init(Cipher.ENCRYPT_MODE, secret())
        if (scope.isNotEmpty()) aes.updateAAD(scope.toByteArray())
        return Base64.encodeToString(
            aes.iv + aes.doFinal(value.trim().toByteArray()),
            Base64.NO_WRAP,
        )
    }

    private fun value(key: String) = prefs.getString(key, "").orEmpty()

    private fun decrypt(key: String, scope: String = ""): String {
        if (value(key).isEmpty()) return ""
        val raw = Base64.decode(value(key), Base64.NO_WRAP)
        val aes = Cipher.getInstance("AES/GCM/NoPadding")
        aes.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, raw, 0, 12))
        if (scope.isNotEmpty()) aes.updateAAD(scope.toByteArray())
        return String(aes.doFinal(raw, 12, raw.size - 12))
    }

    private fun profile(name: String): Pair<JSONObject, ApiAccess>? {
        val obj = value(name).takeIf { it.isNotEmpty() }?.let { JSONObject(it) } ?: return null
        val a = ApiAccess.decode(obj)
        return obj to a.copy(key = decrypt(name + "Key", name + a.scope()))
    }

    private fun timeout(key: String) =
        prefs.getInt(key, 0).takeIf { it in 0..MAX_MODEL_TIMEOUT_SECONDS } ?: 0

    internal val ttsTimeoutSeconds get() = timeout("ttsTimeoutSeconds")

    @Synchronized
    fun read() =
        Options(
            value("model").ifBlank { FLASH },
            value("direction"),
            prefs.getBoolean("rhythm", true),
            prefs.getBoolean("language", true),
            value("dict"),
            decrypt("ds"),
            decrypt("moss"),
            value("template"),
            prefs.getBoolean("pronunciation", true),
            prefs.getBoolean("freeDialogue", false),
            provider =
                when {
                    prefs.getBoolean("useMimo", false) -> MiMoSpeech
                    prefs.getBoolean("useFish", false) -> FishSpeech
                    prefs.getBoolean("useCustom", false) -> CustomSpeech
                    prefs.getBoolean("useHub", false) -> HubSpeech
                    else -> MossSpeech
                },
            textApi =
                TextApi.entries.firstOrNull { it.name == value("textApi") } ?: TextApi.DEEPSEEK,
            openAi =
                profile("openAi")?.let { (o, a) -> ChatEndpoint.decode(o, a) } ?: ChatEndpoint(),
            anthropic =
                profile("anthropic")?.let { (o, a) -> ChatEndpoint.decode(o, a) }
                    ?: ChatEndpoint(ApiAccess(auth = "x-api-key")),
            custom = profile("custom")?.let { (o, a) -> CustomTts.decode(o, a) } ?: CustomTts(),
            mimo = value("mimo").takeIf { it.isNotBlank() }?.let {
                MiMoSettings.decode(JSONObject(it), decrypt("mimoKey", MIMO_ENDPOINT))
            } ?: MiMoSettings(),
            samples = value("samples").takeIf { it.isNotBlank() }?.let { raw ->
                SampleSettings.decode(JSONObject(raw),
                    profile("sampleHttp")?.let { (o, a) -> CustomTts.decode(o, a) })
            } ?: SampleSettings(),
            fish = value("fish").takeIf { it.isNotBlank() }?.let {
                FishSettings.decode(JSONObject(it), decrypt("fishKey", "fish.audio"))
            } ?: FishSettings(),
            hub =
                HubSettings(
                    value("hubAddress"),
                    value("hubInstance"),
                    value("hubNarration").ifBlank { HubSettings.DEFAULT_NARRATION },
                    prefs.getInt("hubSeed", 0),
                    value("hubGuidance").toDoubleOrNull() ?: 1.0,
                    value("hubExtra"),
                    prefs.getBoolean("hubPin", true),
                    prefs.getBoolean("hubDescribe", false),
                    value("hubRef"),
                    value("hubModel").ifBlank { BREEZE_MODEL },
                    value("hubSpeaker"),
                    value("hubProfiles"),
                    value("hubEmotionRef"),
                ),
            merge = prefs.getBoolean("mergeShortV2", true),
            streaming = prefs.getBoolean("streaming", false),
            autoMp3 = prefs.getBoolean("autoMp3", false),
            llmTimeoutSeconds = timeout("llmTimeoutSeconds"),
            ttsTimeoutSeconds = ttsTimeoutSeconds,
            parallelism = prefs.getInt("parallelism", 2).coerceIn(1, 4),
            prices = PriceBook.decode(value("prices")),
            casting =
                VoicePolicy(
                    enabled = prefs.getBoolean("voiceDesign", false),
                    publicWhenOff = prefs.getBoolean("publicWhenOff", true),
                    narrator = voiceMode("narratorVoice"),
                    support = voiceMode("supportVoice"),
                    guest = voiceMode("guestVoice"),
                    direction = value("voiceStyle"),
                    limit = prefs.getInt("designLimit", 10).coerceIn(1, 50),
                ),
        )

    internal fun activeOptions() = read().restoreSource()

    private fun voiceMode(key: String) =
        VoiceMode.entries.firstOrNull { it.name == value(key) } ?: VoiceMode.CUSTOM

    // When restoring, only touch the services actually carried by the archive.
    internal fun serviceEditor(
        o: Options,
        merge: Boolean = false,
        text: TextApi? = o.textApi,
        speech: SpeechProvider? = o.provider,
        restoreSamples: Boolean = false,
    ) =
        prefs.edit().apply {
            fun profile(name: String, config: JSONObject, access: ApiAccess) {
                if (merge && access.key.isBlank()) return
                putString(name, config.toString())
                putString(name + "Key", encrypt(access.key, name + access.scope()))
            }
            if (!merge || o.llm.isNotEmpty()) putString("ds", encrypt(o.llm))
            if (!merge || o.moss.isNotEmpty()) putString("moss", encrypt(o.moss))
            if (!merge || o.mimo.key.isNotEmpty()) {
                putString("mimo", o.mimo.encode().toString())
                putString("mimoKey", encrypt(o.mimo.key, MIMO_ENDPOINT))
            }
            if (!merge || o.fish.key.isNotEmpty()) {
                putString("fish", o.fish.encode().toString())
                putString("fishKey", encrypt(o.fish.key, "fish.audio"))
            }
            profile("custom", o.custom.encode(), o.custom.access)
            if (!merge || restoreSamples) {
                putString("samples", o.samples.encode().toString())
                val c = o.samples.custom
                putString("sampleHttp", c.encode().toString())
                putString("sampleHttpKey", encrypt(c.access.key, "sampleHttp" + c.access.scope()))
            }
            profile("anthropic", o.anthropic.encode(), o.anthropic.access)
            profile("openAi", o.openAi.encode(), o.openAi.access)
            if (text != null) putString("textApi", text.name)
            if (speech != null) {
                putBoolean("useFish", speech === FishSpeech)
                putBoolean("useMimo", speech === MiMoSpeech)
                putBoolean("useCustom", speech === CustomSpeech)
                putBoolean("useHub", speech === HubSpeech)
            }
        }

    @Synchronized
    fun save(o: Options) {
        require(o.llmTimeoutSeconds in 0..MAX_MODEL_TIMEOUT_SECONDS &&
            o.ttsTimeoutSeconds in 0..MAX_MODEL_TIMEOUT_SECONDS) { "请求超时时间无效" }
        Script.dictionary(o.dict)
        o.fish.validate()
        o.mimo.validate(o.usesMimo || o.textApi == TextApi.MIMO)
        o.samples.validate(o)
        if (o.narratorRef.isNotEmpty()) {
            require(o.shelfNarrator(shelf) != null) { "请重新选择旁白样音" }
        } else if (o.usesCustom && o.tts.requiresAudio)
            require(o.referenceSources.isNotEmpty()) { "克隆或参考音模板需要指定样音来源" }
        if (o.usesCustom) o.tts.validate()
        if (o.textApi != TextApi.DEEPSEEK) o.chat.validate(o.textApi)
        o.validateApiSecrets()
        require(
            listOf(o.llm, o.moss).none { it.isNotBlank() && o.casting.direction.contains(it) }
        ) {
            "请勿在音色偏好中填写密钥"
        }
        require(listOf(o.llm, o.moss).none { it.isNotBlank() && o.template.contains(it) }) {
            "请勿在模板中填写密钥"
        }
        MossSpeech.preview(o.template)
        if (o.usesHub) o.hub.validate()
        require(
            listOf(o.llm, o.moss).none { key ->
                key.isNotBlank() &&
                    with(o.hub) {
                        listOf(address, narration, extra, instance, profiles).any { key in it }
                    }
            }
        ) {
            "请勿在 Hub 参数中填写密钥"
        }
        require(listOf(o.moss, o.llm).all { key -> key.all { it.code in 33..126 } }) {
            "密钥中有空格或无效字符"
        }
        check(
            serviceEditor(o)
                .putString("model", o.model)
                .putString("direction", o.direction)
                .putBoolean("rhythm", o.rhythm)
                .putBoolean("language", o.language)
                .putString("dict", o.dict)
                .putString("template", o.template)
                .putString("hubAddress", o.hub.address.trim())
                .putString("hubInstance", o.hub.instance.trim())
                .putString("hubNarration", o.hub.narration)
                .putInt("hubSeed", o.hub.seed)
                .putString("hubGuidance", o.hub.guidance.toString())
                .putString("hubExtra", o.hub.extra)
                .putBoolean("hubPin", o.hub.pin)
                .putBoolean("hubDescribe", o.hub.describe)
                .putString("hubRef", o.hub.reference)
                .putString("hubModel", o.hub.modelId)
                .putString("hubSpeaker", o.hub.speaker)
                .putString("hubProfiles", o.hub.profiles)
                .putString("hubEmotionRef", o.hub.emotionRef)
                .putString("prices", if (o.prices == PriceBook.defaults) "" else o.prices.encode())
                .putBoolean("pronunciation", o.pronunciation)
                .putBoolean("freeDialogue", o.freeDialogue)
                .putBoolean("mergeShortV2", o.merge)
                .putBoolean("streaming", o.streaming)
                .putBoolean("autoMp3", o.autoMp3)
                .putInt("llmTimeoutSeconds", o.llmTimeoutSeconds)
                .putInt("ttsTimeoutSeconds", o.ttsTimeoutSeconds)
                .putBoolean("voiceDesign", o.casting.enabled)
                .putBoolean("publicWhenOff", o.casting.publicWhenOff)
                .putString("narratorVoice", o.casting.narrator.name)
                .putString("supportVoice", o.casting.support.name)
                .putString("guestVoice", o.casting.guest.name)
                .putString("voiceStyle", o.casting.direction.take(400))
                .putInt("designLimit", o.casting.limit.coerceIn(1, 50))
                .putInt("parallelism", o.parallelism.coerceIn(1, 4))
                .commit()
        ) {
            "配置保存失败"
        }
    }
}
