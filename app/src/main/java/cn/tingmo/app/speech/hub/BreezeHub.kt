package cn.tingmo.app

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject

private const val VIRTUAL_HOST = "audio-hub.tingmo.invalid"
internal const val BREEZE_MODEL = "breeze-tts"
private const val MAX_HUB_FILE = 32 * 1024 * 1024
private val identifier = Regex("[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,127}")

private fun requireIdentifier(value: String) {
    require(identifier.matches(value)) { "Hub 返回的标识符无效" }
}

private fun validAudioPath(path: String): Boolean {
    if (path.isBlank() || path.length > 2048 || path.any(Char::isISOControl)) return false
    val normalized = path.replace('\\', '/')
    return !normalized.startsWith("//") && "://" !in normalized && ".." !in normalized.split('/')
}

// A POST may create a task or persistent upload even if the response was lost.
// OkHttp can otherwise replay a request on a 503 carrying Retry-After: 0.
private class HubPost(private val data: ByteArray, private val wav: Boolean) : RequestBody() {
    override fun contentType() =
        (if (wav) "audio/wav" else "application/json; charset=utf-8").toMediaType()

    override fun contentLength() = data.size.toLong()

    override fun isOneShot() = true

    override fun writeTo(sink: BufferedSink) {
        sink.write(data)
    }
}

/**
 * No system DNS, proxy, credentials, redirects or automatic retries. The Android cleartext
 * exception is scoped to this client's synthetic authority. Each IP has its own connection pool.
 */
internal fun hubEndpoint(raw: String): HttpUrl {
    val url = raw.trim().let { if ("://" in it) it else "http://" + it }.toHttpUrlOrNull()
    require(
        url != null &&
            url.encodedPath == "/" &&
            url.username.isEmpty() &&
            url.password.isEmpty() &&
            url.query == null &&
            url.fragment == null &&
            raw.length <= 128 &&
            raw.none { it == '@' || it == '\\' }
    ) {
        "请填写局域网 IPv4 和端口，不要带路径、账号或参数"
    }
    val parts = url.host.split('.').mapNotNull { it.toIntOrNull() }
    require(
        parts.size == 4 &&
            parts.joinToString(".") == url.host &&
            parts.all { it in 0..255 } &&
            (parts[0] == 10 ||
                parts[0] == 192 && parts[1] == 168 ||
                parts[0] == 172 && parts[1] in 16..31 ||
                url.host == "127.0.0.1")
    ) {
        "仅支持局域网 IPv4 或本机回环地址"
    }
    return url
}

internal data class HubInstance(
    val id: String,
    val name: String,
    val backend: String,
    val modelId: String = BREEZE_MODEL,
)

internal data class HubCatalog(val models: JSONArray, val instances: List<HubInstance>)

internal data class HubLibraryVoice(
    val id: String,
    val name: String,
    val path: String,
    val transcript: String = "",
) {
    override fun toString() = "HubLibraryVoice(id=$id)"
}

internal class AudioCppHub(address: String, private val pollMs: Long = 1200) {
    val origin = hubEndpoint(address)
    private val base =
        if (origin.isHttps) origin else origin.newBuilder().host(VIRTUAL_HOST).build()
    private val client =
        OkHttpClient.Builder()
            .apply {
                if (!origin.isHttps)
                    dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> {
                                check(hostname == VIRTUAL_HOST)
                                return listOf(
                                    InetAddress.getByAddress(
                                        origin.host
                                            .split('.')
                                            .map { it.toInt().toByte() }
                                            .toByteArray()
                                    )
                                )
                            }
                        }
                    )
            }
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()

    private suspend fun fetch(
        path: String,
        data: ByteArray? = null,
        wav: Boolean = false,
        limit: Int = 1024 * 1024,
        timeoutSeconds: Int = 0,
    ): ByteArray = suspendCancellableCoroutine { cont ->
        val request =
            Request.Builder()
                .url(base.newBuilder().addPathSegments("api/" + path).build())
                .header("Host", origin.host + ":" + origin.port)
        if (data != null) request.post(HubPost(data, wav))
        val call = client.withModelTimeout(timeoutSeconds).newCall(request.build())
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(
                        IOException(
                            if (data != null) "Hub 提交中断，请先核对服务器任务"
                            else "无法连接 audio.cpp Hub，请检查同一局域网、地址和端口",
                            e,
                        )
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    val result =
                        try {
                            response.use {
                                if (!it.isSuccessful)
                                    throw ServiceError(
                                        it.code,
                                        when (it.code) {
                                            401,
                                            403 -> "Hub 拒绝访问，请检查服务器权限"
                                            404 -> "Hub 找不到接口或记录，请核对实例与历史"
                                            in 300..399 -> "Hub 不允许重定向，请使用最终地址"
                                            else -> "Hub 返回 HTTP " + it.code + "，请检查实例与参数"
                                        },
                                    )
                                val body = checkNotNull(it.body) { "Hub 没有返回数据" }
                                require(body.contentLength() <= limit) { "Hub 返回数据过大" }
                                val source = body.source()
                                require(!source.request(limit + 1L)) { "Hub 返回数据过大" }
                                source.readByteArray()
                            }
                        } catch (e: Exception) {
                            cont.resumeWithException(e)
                            return
                        }
                    cont.resume(result)
                }
            }
        )
    }

    suspend fun models(): JSONArray {
        val list = JSONArray(fetch("models", limit = 4 * 1024 * 1024).decodeToString())
        val ids = mutableSetOf<String>()
        for (i in 0 until list.length()) {
            val id = list.getJSONObject(i).opt("id") as? String ?: ""
            requireIdentifier(id)
            require(ids.add(id)) { "Hub 的模型编号重复" }
        }
        return list
    }

    // Discovery never starts a model, loads weights, or submits an audio task.
    suspend fun catalog() = HubCatalog(models(), instances())

    /**
     * The server's path is an opaque value for this Hub's request only, not a download URL.
     * Re-resolve a saved voice ID against its original Hub.
     */
    suspend fun voices(): List<HubLibraryVoice> {
        val records = JSONArray(fetch("voices", limit = 4 * 1024 * 1024).decodeToString())
        val ids = mutableSetOf<String>()
        return buildList {
            for (i in 0 until records.length()) {
                val item = records.optJSONObject(i) ?: continue
                val id =
                    when (val vid = item.opt("vid")) {
                        is String,
                        is Int,
                        is Long -> vid.toString()
                        else -> continue
                    }
                val path = item.opt("path") as? String ?: continue
                if (!identifier.matches(id) || !validAudioPath(path)) continue
                check(ids.add(id)) { "Hub 音色编号重复，无法核对参考音" }
                val name =
                    (item.opt("name") as? String)
                        .orEmpty()
                        .filterNot(Char::isISOControl)
                        .trim()
                        .take(80)
                // The Go Hub stores "text". Older builds may omit a transcript entirely.
                val transcript =
                    listOf("reference_text", "text").firstNotNullOfOrNull { field ->
                        (item.opt(field) as? String)?.trim()?.takeIf { it.length in 1..400 }
                    }.orEmpty()
                add(HubLibraryVoice(id, name.ifBlank { id }, path, transcript))
            }
        }
    }

    suspend fun voiceAudio(id: String): ByteArray {
        requireIdentifier(id)
        return fetch("voices/$id/audio", limit = MAX_HUB_FILE)
    }

    suspend fun instances(): List<HubInstance> {
        val list = JSONArray(fetch("instances").decodeToString())
        val ids = mutableSetOf<String>()
        return buildList {
            for (i in 0 until list.length()) {
                val item = list.getJSONObject(i)
                if (item.optString("status") != "READY") continue
                val id = item.opt("id") as? String ?: continue
                val modelId = item.opt("modelId") as? String ?: continue
                if (!identifier.matches(id) || !identifier.matches(modelId)) continue
                check(ids.add(id)) { "Hub 的实例编号重复，无法安全选取实例" }
                fun label(key: String, max: Int) =
                    (item.opt(key) as? String).orEmpty().filterNot(Char::isISOControl).take(max)
                add(HubInstance(id, label("instanceName", 80), label("backend", 20), modelId))
            }
        }
    }

    suspend fun ready(wanted: String, modelId: String = BREEZE_MODEL): HubInstance {
        requireIdentifier(modelId)
        return readyIn(instances(), wanted, modelId)
    }

    fun readyIn(available: List<HubInstance>, wanted: String, modelId: String): HubInstance {
        requireIdentifier(modelId)
        val list = available.filter { it.modelId == modelId }
        check(list.isNotEmpty()) { "Hub 已连接，$modelId 暂无就绪实例" }
        val selected = wanted.trim()
        if (selected.isEmpty()) return list.first()
        list
            .firstOrNull { it.id == selected }
            ?.let {
                return it
            }
        val named = list.filter { it.name == selected }
        check(named.size <= 1) { "同一模型有多个同名实例，请改用实例 ID" }
        return named.singleOrNull() ?: error("指定的 $modelId 实例未就绪，请检查实例名称或留空自动选择")
    }

    suspend fun upload(bytes: ByteArray): String {
        require(bytes.size in 1..MAX_HUB_FILE) { "请检查音频文件，最多可上传 32 MB" }
        val result = JSONObject(fetch("audio/upload", bytes, true).decodeToString())
        return (result.opt("path") as? String).orEmpty().also {
            require(validAudioPath(it)) { "Hub 未返回有效音频路径" }
        }
    }

    suspend fun submit(instance: HubInstance, request: JSONObject): String {
        requireIdentifier(instance.id)
        requireIdentifier(instance.modelId)
        val payload = JSONObject().put("instanceId", instance.id).put("request", request)
        val task = JSONObject(fetch("tasks", payload.toString().toByteArray()).decodeToString())
        check(
            (!task.has("modelId") || task.opt("modelId") == instance.modelId) &&
                (!task.has("instanceId") || task.opt("instanceId") == instance.id)
        ) {
            "Hub 返回了不匹配的任务，请先核对服务器任务"
        }
        return (task.opt("id") as? String).orEmpty().also(::requireIdentifier)
    }

    suspend fun awaitTask(
        id: String, modelId: String, timeoutSeconds: Int = 0, report: (String) -> Unit = {},
    ): JSONObject {
        requireIdentifier(id)
        requireIdentifier(modelId)
        // The Hub acknowledges submissions immediately. Bound the whole queue + inference
        // wait, including a stalled poll, and keep the ticket available for resume.
        val limit = timeoutSeconds.takeIf { it in 1..MAX_MODEL_TIMEOUT_SECONDS } ?: 15 * 60
        return withTimeoutOrNull(limit * 1000L) {
            pollTask(id, modelId, report, timeoutSeconds)
        } ?: error("等待 Hub 超时，可继续制作取回结果")
    }

    private suspend fun pollTask(
        id: String, modelId: String, report: (String) -> Unit, timeoutSeconds: Int,
    ): JSONObject {
        var state = ""
        while (true) {
            currentCoroutineContext().ensureActive()
            val task = JSONObject(fetch("tasks/$id", timeoutSeconds = timeoutSeconds).decodeToString())
            check(
                task.opt("id") == id && (!task.has("modelId") || task.opt("modelId") == modelId)
            ) {
                "Hub 返回了不匹配的任务"
            }
            val label =
                when (task.getString("status")) {
                    "QUEUED" ->
                        "Hub 排队中" +
                            task
                                .optInt("position", 0)
                                .takeIf { it > 0 }
                                ?.let { " · 第 ${it} 位" }
                                .orEmpty()
                    "RUNNING" ->
                        if (modelId == BREEZE_MODEL) "BreezeTTS 正在合成" else "Hub 正在处理 · $modelId"
                    "DONE" -> {
                        check(task.opt("modelId") == modelId) { "Hub 结果未标明所选模型，无法核对任务" }
                        return task
                    }
                    "FAILED",
                    "ERROR",
                    "CANCELLED",
                    "CANCELED" -> throw HubTaskEnded()
                    else -> error("无法识别 Hub 任务状态，请检查服务器版本")
                }
            if (label != state) {
                state = label
                report(label)
            }
            delay(pollMs.coerceAtLeast(1L))
        }
    }

    suspend fun history(modelId: String, id: String, part: String, timeoutSeconds: Int = 0): ByteArray {
        requireIdentifier(modelId)
        requireIdentifier(id)
        requireIdentifier(part)
        return fetch("history/$modelId/$id/$part", limit = MAX_HUB_FILE, timeoutSeconds = timeoutSeconds)
    }

    suspend fun result(id: String, timeoutSeconds: Int = 0): JSONObject {
        requireIdentifier(id)
        // ASR, separation and gen results use JSON (possibly multiple base64 WAVs).
        val raw = fetch("tasks/$id/result", limit = 48 * 1024 * 1024, timeoutSeconds = timeoutSeconds)
        return withContext(Dispatchers.Default) { JSONObject(raw.decodeToString()) }
    }

    suspend fun awaitAudio(id: String, report: (String) -> Unit = {}): Pcm =
        awaitAudio(id, BREEZE_MODEL, report = report)

    suspend fun awaitAudio(
        id: String, modelId: String, timeoutSeconds: Int = 0, report: (String) -> Unit = {},
    ): Pcm {
        awaitTask(id, modelId, timeoutSeconds, report)
        report("下载 Hub 音频")
        // Vevo 2 provides a TTS route but the Hub classifies it as "other".
        // It never creates a TTS history entry, including on zero_shot_tts.
        val bytes =
            if (modelId == "vevo2") {
                val obj = result(id, timeoutSeconds)
                val encoded =
                    (obj.opt("audio") as? String)?.takeIf { it.isNotBlank() }
                        ?: (obj.optJSONArray("named_audio_outputs")?.optJSONObject(0)?.opt("audio")
                            as? String)
                        ?: error("Hub 任务没有返回音频")
                withContext(Dispatchers.Default) { hubDecodeAudio(encoded) }
            } else history(modelId, id, "audio", timeoutSeconds)
        return withContext(Dispatchers.Default) { hubPcm(bytes) }
    }
}

internal class HubTaskEnded(message: String = "Hub 任务失败或已取消，请检查输入、模型和服务器状态后重试") :
    IllegalStateException(message)

internal fun hubDecodeAudio(base64: String): ByteArray {
    val value =
        if (base64.startsWith("data:audio/", ignoreCase = true)) {
            val comma = base64.indexOf(',')
            require(
                comma in 18..96 && base64.substring(0, comma).endsWith(";base64", ignoreCase = true)
            ) {
                "Hub 音频编码不支持"
            }
            base64.substring(comma + 1)
        } else base64
    val data = if (value.any(Char::isWhitespace)) value.filterNot(Char::isWhitespace) else value
    require(data.length in 1..((MAX_HUB_FILE + 2) / 3 * 4)) { "Hub 音频为空或超过 32 MB" }
    val decoded =
        try {
            Base64.getDecoder().decode(data)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Hub 音频编码损坏")
        }
    require(decoded.size in 1..MAX_HUB_FILE) { "Hub 音频为空或超过 32 MB" }
    return decoded
}
