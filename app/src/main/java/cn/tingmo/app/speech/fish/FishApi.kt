package cn.tingmo.app

import java.io.IOException
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal data class FishPage(val voices: List<Voice>, val more: Boolean)

internal fun validateFishDesign(brief: String, sample: String, count: Int) {
    require(brief.isNotBlank() && brief.length <= 2000 && sample.isNotBlank() && sample.length <= 150 &&
        count in 1..2) { "请填写音色描述和不超过 150 字的试听文本" }
}

/** Never follow redirects with an API key. Audio previews are synthesized through the same route. */
internal class FishApi(client: OkHttpClient) {
    private val http = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    private suspend fun send(
        builder: Request.Builder, key: String, format: String = "", timeoutSeconds: Int = 0,
    ): ByteArray {
        val token = key.trim()
        require(token.isNotBlank() && token.all { it.code in 33..126 }) { "请填写 Fish Audio API Key" }
        val request = builder.header("Authorization", "Bearer $token").build()
        val client = http.withModelTimeout(timeoutSeconds)
        val network = currentCoroutineContext()[ProductionNetwork]
        return retryTemporaryLimit {
            waitingToSubmit { network?.awaitReady() }
            if (network == null) attempt(client, request, format)
            else network.textOrLookup(request.method == "GET") { attempt(client, request, format) }
        }
    }

    private suspend fun attempt(client: OkHttpClient, request: Request, format: String): ByteArray {
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(NetworkDrop("Fish Audio", e))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val data = response.use { r ->
                            if (!r.isSuccessful) {
                                val design = request.url.encodedPath == "/v1/voice-design"
                                val saving = request.method == "POST" && request.url.encodedPath == "/model"
                                val detail = when (r.code) {
                                    401 -> "密钥无效或已过期"
                                    402 -> if (design || saving) "设计或保存私有音色需要可用的 API 额度" else "API 余额不足或已达消费上限，可在设置中选用免费模型"
                                    403 -> "密钥权限不足，或无权使用此音色"
                                    404 -> "音色不可用，请重新选声"
                                    429 -> "已达使用限制，请稍后重试"
                                    400, 422 -> when {
                                        design -> "请检查音色描述和试听文本"
                                        saving -> "无法保存私有音色，请检查音色名称、样音和账号名额"
                                        else -> "请检查朗读稿、模型和音色 ID"
                                    }
                                    else -> "服务暂时不可用，请稍后重试"
                                }
                                val code = r.header("x-fish-error-code")
                                val after = r.retryAfterMs()
                                throw ServiceError(
                                    r.code, "Fish Audio · " + r.code + " " + detail, after ?: 0L,
                                    temporaryLimit = code == "concurrency_exceeded" || (code == null && after != null),
                                )
                            }
                            val raw = checkNotNull(r.body).byteStream()
                                .readLimited((if (format.isNotEmpty() || request.url.encodedPath == "/v1/voice-design") 16 else 4) * 1024 * 1024)
                            if (format == "pcm") {
                                require(r.body?.contentType()?.subtype in setOf("pcm", "octet-stream") &&
                                    raw.size >= 480 && raw.size % 2 == 0 &&
                                    raw.decodeToString(0, 4) != "RIFF"
                                ) { "Fish Audio 返回的 PCM 不完整或格式不支持" }
                            } else if (format == "mp3") {
                                require(raw.size > 100 &&
                                    (raw.decodeToString(0, 3) == "ID3" ||
                                        raw[0].toInt() == -1 && raw[1].toInt() and 224 == 224)
                                ) { "Fish Audio 未返回有效的 MP3" }
                            }
                            raw
                        }
                        continuation.resume(data)
                    } catch (e: Exception) {
                        continuation.resumeWithException(
                            if (e is IOException && e !is ServiceError) NetworkDrop("Fish Audio", e)
                            else e
                        )
                    }
                }
            })
        }
    }

    // Public search results alone cannot establish that the key can synthesize speech.
    suspend fun connect(settings: FishSettings, externalSamples: Boolean = false): FishSettings {
        settings.validate()
        val info = JSONObject(
            send(Request.Builder().url("https://api.fish.audio/apikey/self"), settings.key)
                .decodeToString()
        )
        val scopes = info.optJSONArray("effective_scopes")
        if (scopes != null) {
            require((0 until scopes.length()).any { scopes.optString(it) in setOf("tts:write", "*") }) {
                "此 Fish Audio 密钥没有语音合成权限（tts:write）"
            }
        }
        if (externalSamples) return settings
        if (settings.design && scopes != null) {
            val permissions = (0 until scopes.length()).map { scopes.optString(it) }
            require("*" in permissions || permissions.containsAll(listOf("voice_design:write", "models:write", "models:read"))) {
                "自动设计需要 Fish Audio 的音色设计和音色库读写权限。只用已有音色时，可在「选声」关闭自动设计后再连接"
            }
        }
        if (scopes != null && (settings.voice.isBlank() || settings.auto)) {
            require((0 until scopes.length()).any { scopes.optString(it) in setOf("models:read", "*") }) {
                "自动匹配公用音色需要 Fish Audio 音色库读取权限（models:read）"
            }
        }
        if (settings.voice.isNotEmpty()) return settings
        suspend fun findNarrator(query: String = "", language: String = ""): Voice? {
            for (page in 1..100) {
                val result = voices(settings.key, query = query, language = language, page = page)
                result.voices.firstOrNull()?.let { return it }
                if (!result.more) break
            }
            return null
        }
        val first = findNarrator("旁白", "zh")
            ?: findNarrator(language = "zh")
            ?: findNarrator()
            ?: error("Fish Audio 暂无可用的公用旁白，请检查音色库权限或选用已有音色")
        return settings.select(first)
    }

    suspend fun voices(
        key: String,
        query: String = "",
        mine: Boolean = false,
        page: Int = 1,
        language: String = "",
        size: Int = 20,
    ): FishPage {
        val url = "https://api.fish.audio/model".toHttpUrl().newBuilder()
            .addQueryParameter("page_size", size.toString())
            .addQueryParameter("page_number", page.toString())
        if (mine) url.addQueryParameter("self", "true")
        else url.addQueryParameter("sort_by", "score")
        if (language.isNotEmpty()) url.addQueryParameter("language", language)
        if (query.isNotBlank()) url.addQueryParameter("title", query.trim())
        val bytes = send(Request.Builder().url(url.build()), key)
        return withContext(Dispatchers.Default) {
            val result = JSONObject(bytes.decodeToString())
            val items = result.getJSONArray("items")
            val voices = buildList {
                for (index in 0 until items.length()) {
                    val item = items.getJSONObject(index)
                    if (item.optString("type") != "tts" || item.optString("state") != "trained" ||
                        item.optBoolean("dmca_taken_down") ||
                        (!mine && item.optString("visibility") != "public")) continue
                    val id = item.optString("_id")
                    if (!fishId.matches(id)) continue
                    val tags = item.optJSONArray("tags")
                    val labels = List(tags?.length() ?: 0) { tags!!.optString(it).lowercase() }
                    add(Voice(
                        id,
                        item.optString("title").filterNot(Char::isISOControl).trim().take(80)
                            .ifBlank { "音色 " + id.takeLast(6) },
                        gender = labels.firstOrNull { it == "female" || it == "male" } ?: "neutral",
                        age = when {
                            "child" in labels -> "child"
                            "young" in labels -> "adult"
                            "old" in labels -> "elder"
                            "middle-aged" in labels -> "middle"
                            else -> "unknown"
                        },
                        tags = labels.take(8).joinToString(" ").take(160),
                        personal = mine,
                    ))
                }
            }.distinctBy { it.id }
            FishPage(voices, result.optBoolean("has_more", items.length() == size))
        }
    }

    suspend fun design(
        key: String, brief: String, sample: String, lang: String, count: Int, timeoutSeconds: Int = 0,
    ): List<VoiceSample> {
        validateFishDesign(brief, sample, count)
        val body = JSONObject().put("instruction", brief.trim()).put("reference_text", sample.trim()).put("n", count)
        if (lang.isNotBlank()) body.put("language", lang)
        val request = Request.Builder().url("https://api.fish.audio/v1/voice-design")
            .header("model", FISH_DESIGN_MODEL)
            .post(SubmitOnce(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())))
        val bytes = send(request, key, timeoutSeconds = timeoutSeconds)
        return withContext(Dispatchers.Default) {
            val rows = JSONObject(bytes.decodeToString()).optJSONArray("candidates")
            require(rows != null && rows.length() in 1..count) { "Fish Audio 没有返回可用样音" }
            List(rows.length()) { i ->
                val item = rows.getJSONObject(i)
                val raw = Base64.getDecoder().decode(item.getString("audio_base64"))
                require(raw.size in 480..10_000_000 && raw.decodeToString(0,4) == "RIFF" &&
                    raw.decodeToString(8,12) == "WAVE") { "Fish Audio 样音格式无效" }
                VoiceSample(raw, "wav", item.optLong("duration_ms"), item.opt("signature") as? String ?: "")
            }
        }
    }

    suspend fun createPrivate(
        key: String, name: String, clips: List<VoiceSample>, receipt: String, timeoutSeconds: Int = 0,
    ): String {
        require(name.isNotBlank() && name.length <= 80 && name.none(Char::isISOControl)) { "请检查音色名称" }
        require(clips.size in 1..20 && clips.sumOf { it.bytes.size.toLong() } <= FISH_CLONE_BYTES) {
            "请选择 1–20 段录音，合计不超过 32 MB"
        }
        val signed = clips.any { it.signature.isNotEmpty() }
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("type", "tts")
            .addFormDataPart("title", name.trim())
            .addFormDataPart("description", receipt)
            .addFormDataPart("visibility", "private")
            .addFormDataPart("train_mode", "fast")
            .apply {
                clips.forEachIndexed { i, sample ->
                    val mime = when (sample.ext) {
                        "wav" -> "audio/wav"
                        "mp3" -> "audio/mpeg"
                        else -> error("请选择 WAV 或 MP3 录音")
                    }
                    require(sample.bytes.isNotEmpty() && sample.signature.isNotEmpty() == signed)
                    addFormDataPart("voices", "voice-$i." + sample.ext, sample.bytes.toRequestBody(mime.toMediaType()))
                    if (signed) addFormDataPart("voice_design_signatures", sample.signature)
                }
            }
            .build()
        val bytes = send(Request.Builder().url("https://api.fish.audio/model").post(SubmitOnce(form)),
            key, timeoutSeconds = timeoutSeconds)
        return privateId(JSONObject(bytes.decodeToString()))
    }

    private fun privateId(item: JSONObject): String {
        val id = item.optString("_id")
        check(fishId.matches(id) && item.optString("type") == "tts" && item.optString("visibility") == "private") {
            "未能确认 Fish Audio 私有音色，请到「我的音色」核对"
        }
        return id
    }

    // A dropped POST may have succeeded. Never match another user's voice or guess by title.
    suspend fun recoverPrivate(key: String, receipt: String): String? {
        var match: String? = null
        val seen = hashSetOf<String>()
        for (page in 1..1000) {
            val url = "https://api.fish.audio/model".toHttpUrl().newBuilder()
                .addQueryParameter("self", "true")
                .addQueryParameter("page_size", "100")
                .addQueryParameter("page_number", page.toString()).build()
            val result = JSONObject(send(Request.Builder().url(url), key).decodeToString())
            val rows = result.getJSONArray("items")
            var fresh = false
            for (i in 0 until rows.length()) {
                val item = rows.getJSONObject(i)
                if (seen.add(item.optString("_id"))) fresh = true
                if (item.optString("description") != receipt) continue
                val id = privateId(item)
                if (match != null && match != id) return null
                match = id
            }
            if (!result.optBoolean("has_more", rows.length() == 100)) return match
            if (!fresh) break
        }
        error("未能核对全部私有音色，请稍后继续，避免重复创建")
    }

    suspend fun readyPrivate(key: String, id: String): CustomVoice {
        require(fishId.matches(id))
        val get = Request.Builder().url("https://api.fish.audio/model/" + id)
        repeat(10) { n ->
            if (n > 0) delay(1500L)
            val item = JSONObject(send(get, key).decodeToString())
            check(privateId(item) == id && !item.optBoolean("dmca_taken_down")) { "Fish Audio 音色暂不可用" }
            when (item.optString("state")) {
                "trained" -> return CustomVoice(id, item.getString("title").take(80))
                "created", "training" -> Unit
                else -> error("Fish Audio 音色创建失败，请在「我的音色」核对")
            }
        }
        error("Fish Audio 正在准备音色，稍后继续即可，无需再次设计")
    }

    suspend fun synthesize(
        cfg: FishSettings, body: JSONObject, reference: ByteArray? = null, words: String = "",
        timeoutSeconds: Int = 0,
    ): ByteArray {
        cfg.validate()
        if (reference == null) require(fishId.matches(body.getString("reference_id"))) { "请先选择 Fish Audio 音色" }
        val format = body.getString("format")
        require(format == "mp3" || format == "pcm" && body.getInt("sample_rate") == 24000)
        val payload = if (reference == null)
            body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        else fishReferenceBody(body.getString("text"), format, reference, words)
            .toRequestBody("application/msgpack".toMediaType())
        val request = Request.Builder()
            .url("https://api.fish.audio/v1/tts")
            .header("model", cfg.model.id)
            .header("Accept", if (format == "mp3") "audio/mpeg" else "audio/pcm")
            .post(SubmitOnce(payload))
        return send(request, cfg.key, format, timeoutSeconds)
    }
}
