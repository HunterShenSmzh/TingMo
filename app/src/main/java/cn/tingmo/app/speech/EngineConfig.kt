package cn.tingmo.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val ENGINE_TEMPLATE =
    """{
  "model": "{{model}}",
  "input": "{{input}}",
  "voice": "{{voice}}",
  "speed": "{{speed}}",
  "response_format": "mp3"
}"""
internal val engineAuth = listOf("Bearer", "X-API-Key", "api-key", "Authorization")

/** Optional local accounting only. Endpoint, model and voice fields never enter the ledger. */
internal enum class EngineMeter(
    val title: String,
    val label: String,
    val unit: String,
    val per: Long,
) {
    NONE("关闭", "", "", 1),
    TEXT("字符", "每万字符", "字符", 10000),
    AUDIO("时长", "每分钟音频", "毫秒", 60000),
    CALL("次数", "每次请求", "次", 1);

    fun receipt(cfg: EngineConfig, text: String, at: Long, duration: () -> Long): Charge? {
        if (this == NONE || !cfg.http) return null
        val meter =
            Meter(ServiceKind.TTS, "自定义 HTTP", cfg.billingLabel.trim().ifBlank { "朗读引擎" }, unit)
        val units =
            when (this) {
                NONE -> return null
                TEXT -> text.characters().toLong()
                AUDIO -> duration()
                CALL -> 1L
            }
        if (this == AUDIO && units <= 0)
            return Charge(meter, 0, 0.0, origin = UsageOrigin.UNKNOWN, sentAt = at)
        return UnitPrice(checkNotNull(rateValue(cfg.unitPrice)), per)
            .charge(meter, units, UsageOrigin.LOCAL, at)
    }
}

internal data class EngineConfig(
    val http: Boolean = false,
    val engine: String = "",
    val voice: String = "",
    val language: String = "zh-CN",
    val speed: Float = 1f,
    val pitch: Float = 1f,
    val chunk: Int = 200,
    val url: String = "",
    val auth: String = engineAuth.first(),
    val model: String = "",
    val apiVoice: String = "",
    val template: String = ENGINE_TEMPLATE,
    val response: String = "",
    val metering: EngineMeter = EngineMeter.NONE,
    val unitPrice: String = "",
    val billingLabel: String = "",
) {
    fun endpoint(): HttpUrl {
        val address = url.toHttpUrlOrNull()
        require(
            address != null &&
                address.isHttps &&
                url.startsWith("https://", ignoreCase = true) &&
                url.length <= 2048 &&
                url.none { it.isWhitespace() || it == '\\' } &&
                address.username.isEmpty() &&
                address.password.isEmpty() &&
                address.query == null &&
                address.fragment == null
        ) {
            "请填写 HTTPS 接口完整地址，勿带账号、密钥、查询参数或片段"
        }
        return address
    }

    fun validate(forbidden: List<String> = emptyList(), credential: String = "") {
        require(speed in .5f..2f && pitch in .5f..2f && chunk in 40..1000) { "语速、音高或分段长度超出范围" }
        require(language.length <= 32 && Locale.forLanguageTag(language).language.isNotBlank()) {
            "请使用语言代码，例如 zh-CN"
        }
        require(credential.length <= 2048 && credential.all { it.code in 33..126 }) {
            "密钥只能含可见英文字符，不带空格"
        }
        val exposed =
            listOf(url, model, apiVoice, template, response, language, engine, voice, billingLabel)
        require(
            forbidden
                .filter { it.isNotBlank() }
                .none { key ->
                    credential.contains(key) || exposed.any { it.contains(key) }
                }
        ) {
            "不可使用 MOSS 或 DeepSeek 密钥，请为这个接口单独配置"
        }
        require(credential.isBlank() || exposed.none { it.contains(credential) }) { "请只在专用密钥栏填写凭据" }
        if (!http && url.isBlank()) return
        endpoint()
        if (metering != EngineMeter.NONE) {
            require(rateValue(unitPrice) != null) { "请填写有效的朗读单价" }
            require(
                billingLabel.length <= 40 &&
                    billingLabel.none { it.isISOControl() } &&
                    "://" !in billingLabel
            ) {
                "统计名称请使用简短名称，不要填写链接"
            }
        }
        require(auth in engineAuth) { "请选择有效的鉴权方式" }
        require(model.length <= 200 && apiVoice.length <= 200) { "模型名和音色名限 200 字符" }
        require(
            response.isEmpty() ||
                (response.length <= 128 &&
                    response.split('.').all { it.matches(Regex("[A-Za-z0-9_-]+")) })
        ) {
            "音频字段路径示例为 data.audio，直接返回二进制音频时请留空"
        }
        renderEngineJson(this, "测试")
    }
}

/** Credentials never enter the normal options, request template, backup or a saved UI state. */
internal class EngineStore(context: Context) {
    private val prefs = context.getSharedPreferences("speech-engine", Context.MODE_PRIVATE)

    private fun text(key: String, default: String = "") = prefs.getString(key, default) ?: default

    fun load() =
        EngineConfig(
            prefs.getBoolean("http", false),
            text("engine"),
            text("voice"),
            text("language", "zh-CN"),
            prefs.getFloat("speed", 1f),
            prefs.getFloat("pitch", 1f),
            prefs.getInt("chunk", 200),
            text("url"),
            text("auth", engineAuth.first()),
            text("model"),
            text("apiVoice"),
            text("template", ENGINE_TEMPLATE),
            text("response"),
            EngineMeter.entries.firstOrNull { it.name == text("metering") } ?: EngineMeter.NONE,
            text("unitPrice"),
            text("billingLabel"),
        )

    private fun key(): SecretKey {
        val alias = "tingmo-speech-http-v1"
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

    private fun EngineConfig.scope() = (auth + "\n" + endpoint()).toByteArray()

    private fun seal(cfg: EngineConfig, token: String): String {
        if (token.isEmpty()) return ""
        val aes = Cipher.getInstance("AES/GCM/NoPadding")
        aes.init(Cipher.ENCRYPT_MODE, key())
        aes.updateAAD(cfg.scope())
        return Base64.getEncoder().encodeToString(aes.iv + aes.doFinal(token.toByteArray()))
    }

    fun hasKey(cfg: EngineConfig) =
        text("sealed").isNotBlank() && text("url") == cfg.url && text("auth") == cfg.auth

    fun token(cfg: EngineConfig): String {
        if (!cfg.http || !hasKey(cfg)) return ""
        try {
            val bytes = Base64.getDecoder().decode(text("sealed"))
            val aes = Cipher.getInstance("AES/GCM/NoPadding")
            aes.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
            aes.updateAAD(cfg.scope())
            return aes.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8)
        } catch (_: Exception) {
            error("无法解密该接口的凭据，请在朗读设置中重新填写")
        }
    }

    /** null means 'keep' only for exactly the same endpoint and auth scheme. */
    fun save(cfg: EngineConfig, newToken: String?, forbidden: List<String>) {
        val keep = newToken == null && hasKey(cfg)
        val checkToken = if (keep && cfg.http) token(cfg) else newToken.orEmpty()
        cfg.validate(forbidden, checkToken)
        val encrypted =
            if (keep) text("sealed")
            else
                try {
                    seal(cfg, checkToken)
                } catch (_: Exception) {
                    error("无法安全保存密钥，请检查系统密钥库")
                }
        check(
            prefs
                .edit()
                .putBoolean("http", cfg.http)
                .putString("engine", cfg.engine)
                .putString("voice", cfg.voice)
                .putString("language", cfg.language)
                .putFloat("speed", cfg.speed)
                .putFloat("pitch", cfg.pitch)
                .putInt("chunk", cfg.chunk)
                .putString("url", cfg.url)
                .putString("auth", cfg.auth)
                .putString("model", cfg.model)
                .putString("apiVoice", cfg.apiVoice)
                .putString("template", cfg.template)
                .putString("response", cfg.response)
                .putString("sealed", encrypted)
                .putString("metering", cfg.metering.name)
                .putString("unitPrice", cfg.unitPrice)
                .putString("billingLabel", cfg.billingLabel)
                .commit()
        ) {
            "保存朗读配置失败"
        }
    }
}

/** Split after punctuation wherever possible. A surrogate pair is never split at the hard limit. */
internal fun engineRanges(text: String, limit: Int): List<IntRange> {
    require(limit >= 2)
    val parts = ArrayList<IntRange>()
    var start = 0
    while (start < text.length) {
        val hard = minOf(text.length, start + limit)
        var end = hard
        if (end < text.length) {
            val low = start + limit / 2
            var weak = 0
            for (i in hard - 1 downTo low) {
                val ch = text[i]
                if (ch in "\n。！？!?；;…" || ch == '.' && text[i + 1].isWhitespace()) {
                    end = i + 1
                    while (end < hard && (text[end] in "…？！!?。" || text[end] in closingMarks)) end++
                    break
                }
                if (weak == 0 && (ch in "，,、：:" || ch.isWhitespace())) weak = i + 1
                if (i == low && weak > 0) end = weak
            }
            // If the stop is just outside the request limit, keep its preceding word with it.
            if (text[end] in punctuationTail || text[end] in closingMarks) {
                var split = end
                while (
                    split > start &&
                        (text[split - 1] in punctuationTail || text[split - 1] in closingMarks)
                ) split--
                if (split > start + 1) {
                    split--
                    if (text[split].isLowSurrogate()) split--
                    if (split > start) end = split
                }
            }
            if (text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
        }
        var first = start
        var last = end
        while (first < last && text[first].isWhitespace()) first++
        while (last > first && text[last - 1].isWhitespace()) last--
        if (first < last) parts += first until last
        start = end
    }
    return parts
}

internal fun engineParts(text: String, limit: Int) =
    engineRanges(text, limit).map { text.substring(it) }
