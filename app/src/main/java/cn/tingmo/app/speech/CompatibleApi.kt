package cn.tingmo.app

import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import org.json.JSONObject

enum class TextApi(val label: String) {
    DEEPSEEK("DeepSeek"),
    OPENAI("OpenAI"),
    ANTHROPIC("Anthropic"),
    MIMO("MiMo"),
}

// Private HTTP endpoints use a dedicated Android network-security exception.
// Use a separate connection pool for each IP, even if two servers share a port.
private const val API_HOST = "custom-api.tingmo.invalid"

internal fun apiEndpoint(raw: String): HttpUrl {
    val url = raw.trim().toHttpUrlOrNull()
    require(
        url != null &&
            raw.length <= 2048 &&
            raw.none { it.isWhitespace() || it == '\\' || it == '@' } &&
            url.username.isEmpty() &&
            url.password.isEmpty() &&
            url.fragment == null &&
            url.query == null &&
            url.host != API_HOST &&
            url.host != "audio-hub.tingmo.invalid"
    ) {
        "填写完整 HTTP(S) 地址，不要带账号、密钥、查询参数或片段"
    }
    if (!url.isHttps) {
        require(
            runCatching { hubEndpoint(url.newBuilder().encodedPath("/").build().toString()) }
                .isSuccess
        ) {
            "公网接口需要 HTTPS，明文 HTTP 仅限局域网 IPv4 或 127.0.0.1"
        }
    }
    return url
}

internal val apiAuth = listOf("Bearer", "x-api-key", "api-key", "Authorization", "自定请求头")
private val headerPattern = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
private val reservedHeaders =
    setOf(
        "host",
        "content-length",
        "content-type",
        "transfer-encoding",
        "connection",
        "cookie",
        "proxy-authorization",
        "proxy-connection",
        "upgrade",
        "expect",
        "te",
        "trailer",
        "accept-encoding",
        "anthropic-version",
    )

data class ApiAccess(
    val url: String = "",
    val key: String = "",
    val auth: String = "Bearer",
    val header: String = "",
    val headers: String = "",
) {
    val keyHeader
        get() =
            when (auth) {
                "Bearer" -> "Authorization"
                "自定请求头" -> header
                else -> auth
            }

    fun scope() = listOf(url, auth, keyHeader).joinToString("\n")

    fun address(value: String) = if (value == url) this else copy(url = value, key = "")

    fun method(value: String) = if (value == auth) this else copy(auth = value, key = "")

    fun fields(): Map<String, String> {
        require(
            auth in apiAuth &&
                (key.isEmpty() && auth == "自定请求头" ||
                    headerPattern.matches(keyHeader) && keyHeader.lowercase() !in reservedHeaders)
        ) {
            "请检查密钥请求头名称"
        }
        require(
            key.length <= 4096 &&
                key.all { it.code in 32..126 } &&
                (auth != "Bearer" || ' ' !in key)
        ) {
            "密钥格式有误"
        }
        if (headers.isBlank()) return emptyMap()
        val obj =
            try {
                require(headers.length <= 4096)
                parseEngineObject(headers, 1)
            } catch (_: Exception) {
                error("额外请求头请填写单层 JSON 对象")
            }
        val out = linkedMapOf<String, String>()
        for (k in obj.keys()) {
            val v = obj.get(k)
            val name = k.lowercase()
            require(
                headerPattern.matches(k) &&
                    name !in reservedHeaders &&
                    name !in
                        setOf("authorization", "api-key", "x-api-key", keyHeader.lowercase()) &&
                    !name.contains("token") &&
                    !name.contains("secret") &&
                    !name.contains("apikey") &&
                    out.keys.none { it.equals(name, true) } &&
                    v is String &&
                    v.length <= 1024 &&
                    v.all { it.code in 32..126 }
            ) {
                "额外请求头只接受普通英文键值，鉴权请使用专用密钥栏"
            }
            out[k] = v
        }
        return out
    }

    fun encode() =
        JSONObject().put("url", url).put("auth", auth).put("header", header).put("headers", headers)

    override fun toString() = "ApiAccess(auth=$auth)"

    companion object {
        fun decode(o: JSONObject) =
            ApiAccess(
                url = o.optString("url"),
                auth = o.optString("auth", "Bearer"),
                header = o.optString("header"),
                headers = o.optString("headers"),
            )
    }
}

data class ChatEndpoint(
    val access: ApiAccess = ApiAccess(),
    val model: String = "",
    val jsonMode: Boolean = true,
    val modernLimit: Boolean = false,
    val temperature: Boolean = false,
    val limit: String = "",
    val version: String = "2023-06-01",
    val input: String = "",
    val output: String = "",
    val cached: String = "",
    val write: String = "",
) {
    fun endpoint(type: TextApi): HttpUrl {
        require(type != TextApi.DEEPSEEK)
        val base = apiEndpoint(access.url)
        val suffix = if (type != TextApi.ANTHROPIC) "chat/completions" else "messages"
        val path = base.encodedPath.trimEnd('/')
        val target =
            when {
                path.endsWith("/$suffix") -> path
                path.isEmpty() -> "/v1/$suffix"
                else -> "$path/$suffix"
            }
        return base.newBuilder().encodedPath(target).build()
    }

    fun validate(type: TextApi) {
        if (type == TextApi.MIMO) require(access.key.isNotBlank() && model in mimoTextModels) {
            "请先填写小米 MiMo 密钥并选择文字模型"
        }
        endpoint(type)
        access.fields()
        require(
            model.isNotBlank() &&
                model.length <= 160 &&
                "://" !in model &&
                model.none(Char::isISOControl)
        ) {
            "请填写模型 ID，最多 160 字"
        }
        require(limit.isBlank() || (limit.toIntOrNull() ?: 0) in 64..131072) {
            "输出上限应为 64–131072，或留空"
        }
        if (type == TextApi.ANTHROPIC)
            require(version.length in 1..64 && version.all { it.code in 33..126 }) {
                "请填写 Anthropic 版本"
            }
        require(
            listOf(input, output, cached, write).all { it.isBlank() || rateValue(it) != null }
        ) {
            "请检查语言模型单价"
        }
    }

    fun encode() =
        access
            .encode()
            .put("model", model)
            .put("jsonMode", jsonMode)
            .put("modern", modernLimit)
            .put("temperature", temperature)
            .put("limit", limit)
            .put("version", version)
            .put("input", input)
            .put("output", output)
            .put("cached", cached)
            .put("write", write)

    companion object {
        fun decode(o: JSONObject, access: ApiAccess) =
            ChatEndpoint(
                access,
                o.optString("model"),
                o.optBoolean("jsonMode", true),
                o.optBoolean("modern"),
                o.optBoolean("temperature"),
                o.optString("limit"),
                o.optString("version", "2023-06-01"),
                o.optString("input"),
                o.optString("output"),
                o.optString("cached"),
                o.optString("write"),
            )
    }
}

internal val Options.chat
    get() =
        when (textApi) {
            TextApi.MIMO -> mimo.chat.let { base ->
                fun rate(name: String, default: String) =
                    prices.rates["${mimo.textModel}.$name"]?.decimal() ?: default
                base.copy(input = rate("input", base.input), cached = rate("cached", base.cached),
                    output = rate("output", base.output))
            }
            TextApi.OPENAI -> openAi
            TextApi.ANTHROPIC -> anthropic
            else -> error("DeepSeek 使用独立设置")
        }
internal val Options.llmReady
    get() =
        if (textApi == TextApi.DEEPSEEK) llm.isNotBlank()
        else runCatching { chat.validate(textApi) }.isSuccess
internal val Options.llmName
    get() = textApi.label
internal val Options.llmTarget
    get() =
        if (textApi == TextApi.DEEPSEEK) llmName
        else
            "$llmName · ${chat.model} · ${runCatching { chat.endpoint(textApi).host }.getOrDefault("未配置")}"
internal val Options.secrets
    get() =
        listOf(llm, moss, fish.key, mimo.key, openAi.access.key, anthropic.access.key, custom.access.key, samples.custom.access.key)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
internal val Reader.apiSecrets
    get() = (options.secrets + draft.secrets).distinct()

internal fun Options.validateApiSecrets() {
    validateSampleSecrets()
    val fields =
        listOf(
            template,
            dict,
            direction,
            casting.direction,
            hub.address,
            hub.instance,
            hub.narration,
            hub.extra,
            hub.profiles,
            custom.template,
            custom.model,
            custom.voice,
            custom.prompt,
            custom.response,
            custom.price,
            fish.title,
            fish.voice,
            fish.exchange,
            mimo.direction,
            mimo.textModel,
        ) +
            listOf(openAi, anthropic).flatMap {
                listOf(it.model, it.version, it.limit, it.input, it.output, it.cached, it.write)
            } +
            listOf(openAi.access, anthropic.access, custom.access).flatMap {
                listOf(it.url, it.headers, it.header)
            }
    require(secrets.none { key -> fields.any { it == key || key.length >= 6 && key in it } }) {
        "请仅在密钥栏中填写密钥"
    }
}

internal data class ApiReply(val bytes: ByteArray, val sentAt: Long)

internal object CompatibleHttp {
    private val base =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .callTimeout(210, TimeUnit.SECONDS)
            .build()
    private val local =
        object : LinkedHashMap<String, OkHttpClient>(8, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OkHttpClient>?) =
                size > 8
        }

    private fun client(url: HttpUrl): OkHttpClient {
        if (url.isHttps) return base
        return synchronized(local) {
            local.getOrPut(url.host) {
                base
                    .newBuilder()
                    .connectionPool(ConnectionPool())
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> {
                                require(hostname == API_HOST)
                                return listOf(
                                    InetAddress.getByAddress(
                                        url.host
                                            .split('.')
                                            .map { it.toInt().toByte() }
                                            .toByteArray()
                                    )
                                )
                            }
                        }
                    )
                    .build()
            }
        }
    }

    suspend fun post(
        access: ApiAccess,
        url: HttpUrl,
        body: JSONObject,
        label: String,
        version: String? = null,
        max: Int = 4 * 1024 * 1024,
        timeoutSeconds: Int = 0,
    ): ApiReply {
        val endpoint = apiEndpoint(access.url)
        require(
            endpoint.host == url.host && endpoint.port == url.port && endpoint.scheme == url.scheme
        )
        val target = if (url.isHttps) url else url.newBuilder().host(API_HOST).build()
        val payload = body.toString().toByteArray()
        val builder =
            Request.Builder()
                .url(target)
                .post(
                    object : RequestBody() {
                        override fun contentType() = "application/json; charset=utf-8".toMediaType()

                        override fun contentLength() = payload.size.toLong()

                        override fun isOneShot() = true

                        override fun writeTo(sink: BufferedSink) {
                            sink.write(payload)
                        }
                    }
                )
        if (!url.isHttps) builder.header("Host", url.host + ":" + url.port)
        access.fields().forEach { (k, v) -> builder.header(k, v) }
        if (access.key.isNotEmpty())
            builder.header(
                access.keyHeader,
                if (access.auth == "Bearer") "Bearer " + access.key else access.key,
            )
        if (version != null) builder.header("anthropic-version", version)
        val network = currentCoroutineContext()[ProductionNetwork]
        val request = builder.build()
        val http = client(url).withModelTimeout(timeoutSeconds)
        return retryTemporaryLimit {
            waitingToSubmit { network?.awaitReady() }
            if (network == null) send(request, http, label, max)
            else network.textOrLookup(false) { send(request, http, label, max) }
        }
    }

    private suspend fun send(request: Request, http: OkHttpClient, label: String, max: Int): ApiReply {
        val call = http.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        cont.resumeWithException(NetworkDrop(label, e))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val reply = response.use { r ->
                                if (!r.isSuccessful)
                                    throw ServiceError(
                                        r.code,
                                        label +
                                            " · HTTP " +
                                            r.code +
                                            " " +
                                            when (r.code) {
                                                in 300..399 -> "请使用最终地址，不支持重定向"
                                                401,
                                                403 -> "请检查鉴权方式和密钥"
                                                404 -> "请检查接口路径和模型 ID"
                                                429 -> "已限流或额度不足"
                                                else -> "请检查服务状态、请求字段和模型"
                                            },
                                        retryAfterMs = r.retryAfterMs() ?: 0L,
                                        temporaryLimit = r.retryAfterMs() != null,
                                    )
                                val stream = checkNotNull(r.body) { "$label 没有返回数据" }
                                require(stream.contentLength() <= max) { "$label 响应过大" }
                                ApiReply(
                                    stream.byteStream().readLimited(max),
                                    r.sentRequestAtMillis.coerceAtLeast(0),
                                )
                            }
                            cont.resume(reply)
                        } catch (e: Exception) {
                            cont.resumeWithException(
                                when (e) {
                                    is ServiceError -> e
                                    is InterruptedIOException -> NetworkDrop(label, e)
                                    else -> IOException("$label 响应过大或接收失败")
                                }
                            )
                        }
                    }
                }
            )
        }
    }
}
