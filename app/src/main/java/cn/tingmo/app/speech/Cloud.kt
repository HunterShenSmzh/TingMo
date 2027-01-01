package cn.tingmo.app

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject

class ServiceError(
    val code: Int,
    detail: String,
    val retryAfterMs: Long = 0,
    val temporaryLimit: Boolean = false,
) : IOException(detail)

// retryOnConnectionFailure(false) does not prevent OkHttp from replaying a
// repeatable body after 503 + Retry-After: 0. Cover both JSON and multipart.
internal class SubmitOnce(val body: RequestBody) : RequestBody() {
    @Volatile private var started = false

    override fun contentType() = body.contentType()
    override fun contentLength() = body.contentLength()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) {
        started = true
        body.writeTo(sink)
    }

    // A socket can time out during connect or TLS negotiation after screen-off.
    // Once writing starts even a partial POST must be treated as possibly billable.
    val beforeBody get() = !started
}

internal fun Request.networkFailure(provider: String, error: IOException) =
    NetworkDrop(provider, error, beforeBody = (body as? SubmitOnce)?.beforeBody)

internal fun Response.retryAfterMs(): Long? =
    header("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0L }?.coerceAtMost(121L)?.times(1000L)
        ?: headers.getDate("Retry-After")?.let { (it.time - System.currentTimeMillis()).coerceAtLeast(0) }

// Recreate a call only for a known refusal. Unmarked quota exhaustion
// and a delay longer than two minutes should surface directly to the user.
internal suspend fun <T> retryTemporaryLimit(block: suspend () -> T): T {
    var tries = 0
    while (true) {
        try {
            return block()
        } catch (e: ServiceError) {
            if (!e.temporaryLimit || e.code != 429 || tries == 2 || e.retryAfterMs > 120000) throw e
            waitingToSubmit {
                currentCoroutineContext()[ProductionNetwork]?.event?.invoke("HTTP 429 · 第 ${tries + 1} 次重试")
                delay(maxOf(e.retryAfterMs, if (tries++ == 0) 1000L else 3000L))
            }
        }
    }
}

class Cloud(
    private val http: OkHttpClient = client,
    private val ds: String = "https://api.deepseek.com",
    private val moss: String = "https://api.moss.cn/v1/audio",
    private val billing: TextBilling = DeepSeekBilling,
    internal val mimoEndpoint: String = MIMO_ENDPOINT,
) {
    init {
        require(mimoEndpoint == MIMO_ENDPOINT ||
            BuildConfig.DEBUG && apiEndpoint(mimoEndpoint).host == "127.0.0.1")
    }

    internal val fish by lazy { FishApi(http) }

    companion object {
        private val client by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .callTimeout(150, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }
    }

    private suspend fun fetch(
        url: String,
        key: String,
        body: JSONObject? = null,
        binary: Boolean = false,
        multipart: MultipartBody? = null,
        pipe: ((Response) -> ByteArray)? = null,
        retryRateLimit: Boolean = true,
        onSent: ((Long) -> Unit)? = null,
        retryBeforeSend: Boolean = false,
        timeoutSeconds: Int = 0,
    ): ByteArray {
        require(key.isNotBlank()) { "请先在设置中填写 API Key" }
        val builder = Request.Builder().url(url).header("Authorization", "Bearer $key")
        body?.let {
            builder.post(
                SubmitOnce(it.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            )
        }
        multipart?.let { builder.post(SubmitOnce(it)) }
        val request = builder.build()
        val provider = if (url.startsWith(moss)) "MOSS" else "DeepSeek"
        val client = http.withModelTimeout(timeoutSeconds)
        val network = currentCoroutineContext()[ProductionNetwork]
        suspend fun attempt(): ByteArray {
            waitingToSubmit { network?.awaitReady() }
            try {
                return suspendCancellableCoroutine { cont ->
                    val attemptAt = System.currentTimeMillis()
                    val call = client.newCall(request)
                    cont.invokeOnCancellation { call.cancel() }
                    call.enqueue(
                        object : Callback {
                            override fun onFailure(call: Call, e: IOException) {
                                cont.resumeWithException(request.networkFailure(provider, e))
                            }

                            override fun onResponse(call: Call, response: Response) {
                                try {
                                    val data = response.use { r ->
                                        if (!r.isSuccessful) {
                                            val msg =
                                                when (r.code) {
                                                    401,
                                                    403 -> "密钥无效或缺少权限"
                                                    402 -> "余额不足"
                                                    404 -> "未找到音色或模型，请同步音色后重新选择"
                                                    429 -> "请求频率已达上限，请稍后再试"
                                                    in 500..599 -> "服务暂时不可用"
                                                    else -> "请求被拒绝，请检查音色、模型和文本"
                                                }
                                            throw ServiceError(
                                                r.code,
                                                "$provider · ${r.code} $msg",
                                                r.retryAfterMs() ?: 0L,
                                            )
                                        }
                                        onSent?.invoke(
                                            r.sentRequestAtMillis.takeIf { it > 0 } ?: attemptAt
                                        )
                                        if (pipe != null) return@use pipe(r)
                                        val data =
                                            r.body
                                                ?.byteStream()
                                                ?.readLimited((if (binary) 16 else 4) * 1024 * 1024)
                                                ?: error("$provider 没有返回数据")
                                        if (binary) {
                                            val mp3 =
                                                data.size > 100 &&
                                                    (String(data, 0, 3, Charsets.US_ASCII) ==
                                                        "ID3" ||
                                                        (data[0].toInt() and 255 == 255 &&
                                                            data[1].toInt() and 224 == 224))
                                            require(mp3) { "MOSS 返回的不是有效 MP3" }
                                        }
                                        data
                                    }
                                    cont.resume(data)
                                } catch (e: Exception) {
                                    val error =
                                        when (e) {
                                            is java.io.EOFException,
                                            is java.io.InterruptedIOException,
                                            is java.net.ProtocolException,
                                            is java.net.SocketException -> NetworkDrop(provider, e as IOException)
                                            else -> e
                                        }
                                    cont.resumeWithException(error)
                                }
                            }
                        }
                    )
                }
            } catch (e: NetworkDrop) {
                network?.event("$provider · " + if (e.uncertain) "连接中断，提交结果未知" else "未连接到服务")
                throw e
            } catch (e: ServiceError) {
                network?.event("$provider · HTTP ${e.code}")
                throw e
            }
        }
        var rateRetries = 0
        suspend fun limited(): ByteArray {
            while (true) {
                try {
                    return attempt()
                } catch (e: ServiceError) {
                    if (!retryRateLimit || rateRetries == 2 || e.code != 429 || e.retryAfterMs > 120000) throw e
                    waitingToSubmit {
                        delay(maxOf(e.retryAfterMs, if (rateRetries++ == 0) 3000L else 10000L))
                    }
                }
            }
        }
        // Keep both counters for the entire request, even across mixed HTTP/network errors.
        // A lost response to voice creation is never replayed.
        return if (network != null && (retryBeforeSend || request.method == "GET"))
            network.textOrLookup(request.method == "GET", ::limited)
        else limited()
    }

    // A signed asset URL authenticates itself. Never forward API credentials to the CDN.
    internal suspend fun sampleAudio(link: String): ByteArray {
        val url = link.toHttpUrl()
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty())
        val call = http.newCall(Request.Builder().url(url).build())
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        cont.resumeWithException(IOException("无法读取试听样音"))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val audio = response.use { r ->
                                check(r.isSuccessful)
                                checkNotNull(r.body).byteStream().readLimited(12 * 1024 * 1024)
                            }
                            check(audio.isNotEmpty())
                            cont.resume(audio)
                        } catch (_: Exception) {
                            cont.resumeWithException(IOException("样音不可用"))
                        }
                    }
                }
            )
        }
    }

    suspend fun balance(key: String): String {
        val result = JSONObject(String(fetch("$ds/user/balance", key)))
        val currency = result.optJSONArray("balance_infos")?.optJSONObject(0)
        return if (!result.optBoolean("is_available")) "DeepSeek 余额不足"
        else if (currency == null) "DeepSeek 已连接"
        else "DeepSeek 余额 ${currency.optString("total_balance")} ${currency.optString("currency")}"
    }

    suspend fun voices(key: String, personal: Boolean = false, keyword: String = ""): List<Voice> {
        val results = linkedMapOf<String, Voice>()
        val seen = mutableSetOf<String>()
        var after = ""
        do {
            val path = if (personal) "private" else "public"
            val url =
                "$moss/voices/$path"
                    .toHttpUrl()
                    .newBuilder()
                    .apply { if (!personal) addQueryParameter("language", "zh-CN") }
                    .addQueryParameter("limit", "150")
            if (keyword.isNotBlank()) url.addQueryParameter("keyword", keyword)
            if (after.isNotEmpty()) url.addQueryParameter("after", after)
            val page = JSONObject(String(fetch(url.build().toString(), key)))
            val entries = page.getJSONArray("data")
            for (i in 0 until entries.length()) {
                val entry = entries.getJSONObject(i)
                val id =
                    entry.optString("id").takeUnless { it.isBlank() || it == "null" }
                        ?: entry.optString("voice_id").takeUnless { it == "null" }.orEmpty()
                if (id.isBlank()) continue
                fun field(k: String) =
                    entry.optString(k).takeUnless { it.isBlank() || it == "null" }
                        ?: entry.optJSONObject("characteristics")?.optString(k).orEmpty()
                val tags = mutableSetOf(field("tone"))
                entry.optJSONArray("tags")?.let { a ->
                    for (j in 0 until a.length()) tags += a.optString(j)
                }
                entry.optJSONArray("voice_tags")?.let { a ->
                    for (j in 0 until a.length()) {
                        val t = a.optJSONObject(j) ?: continue
                        tags += t.optString("tag_key")
                        tags += t.optString("label_zh")
                    }
                }
                val assets = entry.optJSONObject("display_assets")
                val samples =
                    listOf("preview_audio_url", "audio_sample_url")
                        .flatMap { field ->
                            listOf(entry.optString(field), assets?.optString(field).orEmpty())
                        }
                        .map { it.trim() }
                        .filter { it.startsWith("https://") }
                        .distinct()
                results[id] =
                    Voice(
                        id,
                        field("name").ifBlank { field("voice_name").ifBlank { id } },
                        field("gender"),
                        field("age_range"),
                        tags.filter { it.isNotBlank() }.joinToString(" "),
                        field("accent"),
                        samples.firstOrNull().orEmpty(),
                        personal,
                        field("status")
                            .ifBlank { if (personal) "UNKNOWN" else "ACTIVE" }
                            .uppercase(),
                        alternateSamples = samples.drop(1),
                    )
            }
            if (!page.optBoolean("has_more")) break
            after = page.optString("next_cursor")
            require(after.isNotBlank() && seen.add(after) && seen.size <= 60) { "音色列表分页异常" }
        } while (true)
        // The public cache stores no status column. Exclude inactive voices before persisting.
        return results.values.filter { personal || it.available }
            .also { require(personal || it.isNotEmpty()) { "没有可用的中文音色" } }
    }

    suspend fun design(
        key: String,
        description: String,
        line: String,
        save: Boolean,
        timeoutSeconds: Int = 0,
    ): DesignResult {
        require(description.trim().length in 1..800 && line.trim().length in 1..300) {
            "请填写声音描述和试听文本"
        }
        val request =
            JSONObject()
                .put("model", DESIGN_MODEL)
                .put("input", line.trim())
                .put("instruction", description.trim())
                .put("response_format", "mp3")
                .put("delivery_method", "url")
                .put("create_voice", save)
        val obj =
            JSONObject(
                String(fetch("$moss/voice/generations", key, request, retryRateLimit = false,
                    retryBeforeSend = true, timeoutSeconds = timeoutSeconds))
            )
        require(obj.optString("status") == "SUCCESS") { "没有收到设计结果，请先同步私有音色后再试" }
        val id = obj.optString("voice_id").takeUnless { it.isBlank() || it == "null" }
        val link = obj.optString("url").takeIf { it.startsWith("https://") }.orEmpty()
        require(if (save) id != null else link.isNotEmpty()) { "未返回试听或音色，请先同步私有音色后再试" }
        return DesignResult(
            link,
            if (save && id != null) Voice(id, privateName(id, ""), sample = link, personal = true)
            else null,
        )
    }

    suspend fun register(key: String, name: String, file: VoiceSample, timeoutSeconds: Int = 0): Voice {
        val type =
            mapOf(
                "wav" to "audio/wav",
                "mp3" to "audio/mpeg",
                "flac" to "audio/flac",
                "m4a" to "audio/mp4",
            )
        val mime = type[file.ext] ?: error("请选择 WAV、MP3、FLAC 或 M4A")
        require(file.ms in 1..30000 && file.bytes.size in 1..10_000_000) { "参考音频须在 30 秒和 10 MB 内" }
        val form =
            MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "audio_sample",
                    "sample." + file.ext,
                    file.bytes.toRequestBody(mime.toMediaType()),
                )
        if (name.isNotBlank()) form.addFormDataPart("name", name.trim().take(50))
        val obj =
            JSONObject(
                String(fetch("$moss/voices", key, multipart = form.build(), retryRateLimit = false,
                    retryBeforeSend = true, timeoutSeconds = timeoutSeconds))
            )
        val id = obj.getString("id")
        require(id.isNotBlank() && id != "null") { "请先同步私有音色，检查是否已注册" }
        return Voice(id, privateName(id, name.ifBlank { obj.optString("name") }), personal = true)
    }

    suspend fun stream(
        body: JSONObject,
        key: String,
        gate: RequestGate? = null,
        timeoutSeconds: Int = 0,
        onFirst: () -> Unit = {},
    ): Pcm {
        var result: Pcm? = null
        // With a queue, the shared gate owns all retries, including 429.
        fetch(
            "$moss/speech",
            key,
            body,
            retryRateLimit = gate == null,
            timeoutSeconds = timeoutSeconds,
            pipe = { response ->
                result = SpeechStream.read(response.body!!.source(), onFirst)
                byteArrayOf()
            },
        )
        return checkNotNull(result)
    }

    internal suspend fun complete(
        request: JSONObject,
        cfg: Options,
        record: (Charge) -> Unit,
    ): String {
        val network = currentCoroutineContext()[ProductionNetwork]
        val label = "语言模型 · " + cfg.textApi.label
        network?.event("$label · 准备请求")
        val result = try {
            if (cfg.textApi == TextApi.DEEPSEEK) deepSeek(request, cfg, record)
            else ChatCompatibility.complete(request, cfg, mimoEndpoint, record)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            network?.event("$label · " + e.productionReason())
            throw e
        }
        network?.event("$label · 已收到回复")
        return result
    }

    private suspend fun deepSeek(
        request: JSONObject,
        cfg: Options,
        record: (Charge) -> Unit,
    ): String {
        val limit = billing.reservation(cfg.model, cfg.prices, request)
        val deposit = cfg.allowance?.reserve(limit)
        var sentAt = 0L
        val result = try {
            JSONObject(
                String(
                    fetch(
                        "$ds/chat/completions",
                        cfg.llm,
                        request,
                        onSent = { sentAt = it },
                        retryBeforeSend = true,
                        timeoutSeconds = cfg.llmTimeoutSeconds,
                    )
                )
            )
        } catch (e: Exception) {
            if (deposit != null && e.notSubmitted()) cfg.allowance?.settle(deposit, 0.0)
            throw e
        }
        // Bill a response with usage even when its content needs another pass.
        val receipt = billing.receipt(cfg.model, cfg.prices, result, sentAt)
        record(receipt)
        if (deposit != null && !receipt.incomplete) cfg.allowance?.settle(deposit, receipt.high)
        val choice = result.optJSONArray("choices")?.optJSONObject(0)
        if (choice?.optString("finish_reason") != "stop") throw MarkError("模型返回被截断或拒绝")
        val content = choice.optJSONObject("message")?.optString("content").orEmpty().trim()
        if (content.isEmpty()) throw MarkError("模型返回空标记")
        return content
    }

    suspend fun describe(
        batch: List<VoiceContext>,
        others: List<Actor>,
        cfg: Options,
        record: (Charge) -> Unit,
    ): Map<String, String> {
        val req = VoiceDirector.request(batch, others, cfg)
        return VoiceDirector.decode(complete(req, cfg, record), batch)
    }

    suspend fun mark(
        batch: List<Segment>,
        cast: List<Actor>,
        before: List<Cue>,
        cfg: Options,
        ctx: Continuity = Continuity(),
        onReview: () -> Unit = {},
        onRepair: (Int) -> Unit = {},
        record: (Charge) -> Unit,
    ): Page {
        val request = Script.request(batch, cast, before, cfg, ctx)
        val original = complete(request, cfg, record)
        val page =
            try {
                Script.decode(original, batch, cast, cfg)
            } catch (gap: MissingQuotes) {
                onRepair(gap.ids.size)
                val retry =
                    ChapterDirector.request(batch, gap.people, before, cfg, ctx, only = gap.ids)
                ChapterDirector.repair(
                    original,
                    complete(retry, cfg, record),
                    gap,
                    batch,
                    cast,
                    cfg,
                )
            }
        val review = SpeakerReview.plan(page, batch, before, ctx.following) ?: return page
        onReview()
        // A missing optional verdict must not trigger Studio's split-and-retry of a valid script.
        val verdict =
            try {
                complete(review.request(cfg.model), cfg, record)
            } catch (_: MarkError) {
                return page
            }
        return review.applyTo(page, verdict)
    }

    suspend fun survey(
        units: List<Segment>,
        cast: List<Actor>,
        before: List<Cue>,
        cfg: Options,
        ctx: Continuity,
        record: (Charge) -> Unit,
    ): Survey {
        val request = Script.request(units, cast, before, cfg, ctx.copy(survey = true))
        return ChapterDirector.survey(complete(request, cfg, record), cast, cfg.identifyLeads)
    }

    suspend fun audio(body: JSONObject, key: String, gate: RequestGate? = null, timeoutSeconds: Int = 0) =
        fetch("$moss/speech", key, body, true, retryRateLimit = gate == null, timeoutSeconds = timeoutSeconds)
}
