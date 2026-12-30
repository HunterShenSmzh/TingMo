package cn.tingmo.app

import java.io.IOException
import java.io.InterruptedIOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

private val slots = Regex("""\{\{([a-z_]+)\}\}""")
private val prohibited =
    setOf(
        "authorization",
        "token",
        "apikey",
        "key",
        "password",
        "secret",
        "accesstoken",
        "accesskey",
        "headers",
    )

/**
 * Bound recursion before invoking Android's parser. Malformed responses can contain private text.
 */
internal fun parseEngineObject(raw: String, limit: Int): JSONObject {
    var depth = 0
    var entries = 0
    var quoted = false
    var escape = false
    for (c in raw) {
        if (escape) {
            escape = false
            continue
        }
        if (quoted && c == '\\') escape = true
        if (c == '"') quoted = !quoted
        if (quoted) continue
        if (c in "[{,") require(++entries <= 10000)
        require(c !in "'#/")
        if (c in "[{") depth++
        if (c in "]}") depth--
        require(depth in 0..limit)
    }
    require(!quoted && depth == 0)
    val tokenizer = JSONTokener(raw)
    val data = tokenizer.nextValue() as JSONObject
    require(tokenizer.nextClean() == '\u0000')
    return data
}

internal fun renderEngineJson(cfg: EngineConfig, text: String) =
    expandSpeechTemplate(
        cfg.template,
        mapOf(
            "input" to text,
            "text" to text,
            "voice" to cfg.apiVoice,
            "voice_id" to cfg.apiVoice,
            "model" to cfg.model,
            "language" to cfg.language,
            "speed" to cfg.speed.toString().toDouble(),
            "pitch" to cfg.pitch.toString().toDouble(),
        ),
    )

internal fun expandSpeechTemplate(template: String, params: Map<String, Any>): JSONObject {
    require(template.length <= 8000) { "请求体模板最多 8000 字符" }
    val original =
        try {
            parseEngineObject(template, 12)
        } catch (_: Exception) {
            throw IllegalArgumentException("请填写完整 JSON 对象，嵌套最多 12 层")
        }
    var inserted = 0
    fun expand(value: Any): Any =
        when (value) {
            is JSONObject ->
                JSONObject().apply {
                    for (k in value.keys()) {
                        require(
                            k.lowercase().replace("_", "").replace("-", "") !in prohibited &&
                                "{{" !in k
                        ) {
                            "模板中禁止放置凭据、鉴权头或动态字段名"
                        }
                        put(k, expand(value.get(k)))
                    }
                }
            is JSONArray ->
                JSONArray().apply { for (i in 0 until value.length()) put(expand(value.get(i))) }
            is String -> {
                require("{{" !in value.replace(slots, "")) { "占位符格式有误" }
                fun lookup(match: MatchResult): Any {
                    val name = match.groupValues[1]
                    if (name == "input" || name == "text") inserted++
                    return params[name] ?: throw IllegalArgumentException("请求体里有未支持的占位符 {{$name}}")
                }
                slots.matchEntire(value)?.let(::lookup)
                    ?: slots.replace(value) { lookup(it).toString() }
            }
            else -> value
        }
    val result = expand(original) as JSONObject
    require(inserted == 1) { "请在字符串值中使用一次 {{input}} 插入正文" }
    return result
}

internal fun engineRequest(cfg: EngineConfig, text: String, credential: String): Request {
    require(cfg.http)
    val request =
        Request.Builder()
            .url(cfg.endpoint())
            .post(
                SubmitOnce(
                    renderEngineJson(cfg, text)
                        .toString()
                        .toRequestBody("application/json; charset=utf-8".toMediaType())
                )
            )
    if (credential.isNotEmpty()) {
        require(cfg.auth in engineAuth && credential.all { it.code in 33..126 }) { "请检查鉴权方式和密钥" }
        if (cfg.auth == "Bearer") request.header("Authorization", "Bearer $credential")
        else request.header(cfg.auth, credential)
    }
    return request.build()
}

private const val MAX_AUDIO_BYTES = 8 * 1024 * 1024

internal fun engineAudio(bytes: ByteArray, path: String): ByteArray {
    val raw =
        if (path.isEmpty()) bytes
        else
            try {
                var value: Any = parseEngineObject(bytes.toString(Charsets.UTF_8), 24)
                for (k in path.split('.')) {
                    value =
                        when (val v = value) {
                            is JSONObject -> v.get(k)
                            is JSONArray -> v.get(k.toInt())
                            else -> error("missing field")
                        }
                }
                val encoded = (value as String).substringAfter(";base64,")
                Base64.getDecoder().decode(encoded.replace("\n", "").replace("\r", ""))
            } catch (_: Exception) {
                error("响应中没有匹配的 Base64 音频，请检查字段路径和服务端配置")
            }
    require(raw.size in 12..MAX_AUDIO_BYTES) { "音频为空或单段超过 8 MB，请缩短分段后重试" }
    val magic = raw.decodeToString(0, 12)
    val mpeg = (raw[0].toInt() and 255) == 255 && (raw[1].toInt() and 224) == 224
    require(
        mpeg ||
            magic.startsWith("ID3") ||
            magic.startsWith("RIFF") && magic.endsWith("WAVE") ||
            magic.startsWith("OggS") ||
            magic.startsWith("fLaC") ||
            magic.startsWith("ftyp", 4)
    ) {
        "未识别到音频，请检查服务返回的格式或 Base64 字段路径"
    }
    return raw
}

/**
 * Dedicated client with no inherited interceptors, automatic redirects, authenticators or retries.
 */
internal object EngineHttp {
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .build()
    }

    suspend fun synthesize(
        cfg: EngineConfig,
        text: String,
        credential: String,
        timeoutSeconds: Int = 0,
    ): Pair<ByteArray, Long> = suspendCancellableCoroutine { continuation ->
        val call = client.withModelTimeout(timeoutSeconds).newCall(engineRequest(cfg, text, credential))
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    val message =
                        if (e is InterruptedIOException) "接口响应超时，可在「服务 → 语音合成」延长请求超时"
                        else "无法连接语音接口，请检查网络、证书和地址"
                    continuation.resumeWithException(IllegalStateException(message))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result =
                        try {
                            response.use {
                                check(it.isSuccessful) {
                                    when (it.code) {
                                        401,
                                        403 -> "语音接口拒绝访问，请检查鉴权方式和专用密钥"
                                        429 -> "语音接口已限流或额度不足，请稍后重试"
                                        in 300..399 -> "语音接口发生重定向，请填写最终 HTTPS 地址"
                                        else -> "语音接口返回 HTTP ${it.code}，请检查路径与模板"
                                    }
                                }
                                val body = checkNotNull(it.body) { "语音接口未返回音频" }
                                val max =
                                    if (cfg.response.isEmpty()) MAX_AUDIO_BYTES
                                    else 12 * 1024 * 1024
                                require(body.contentLength() <= max) { "响应太大，请调短分段" }
                                engineAudio(
                                    body.byteStream().use { stream -> stream.readLimited(max) },
                                    cfg.response,
                                ) to it.sentRequestAtMillis
                            }
                        } catch (e: Exception) {
                            val safe =
                                when (e) {
                                    is InterruptedIOException -> "音频接收超时，可在「服务 → 语音合成」延长请求超时"
                                    is IllegalStateException,
                                    is IllegalArgumentException -> e.message
                                    else -> null
                                }
                            continuation.resumeWithException(
                                IllegalStateException(safe ?: "音频接收失败，请检查网络")
                            )
                            return
                        }
                    continuation.resume(result)
                }
            }
        )
    }
}
