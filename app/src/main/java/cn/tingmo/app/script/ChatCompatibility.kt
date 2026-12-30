package cn.tingmo.app

import org.json.JSONArray
import org.json.JSONObject

/** Translate the same internal script, repair, review or voice request at the wire boundary. */
internal object ChatCompatibility {
    fun body(source: JSONObject, type: TextApi, endpoint: ChatEndpoint): JSONObject {
        require(type != TextApi.DEEPSEEK)
        val open = type != TextApi.ANTHROPIC
        val messages = source.getJSONArray("messages")
        val system = mutableListOf<String>()
        val chat = JSONArray()
        for (i in 0 until messages.length()) {
            val message = messages.getJSONObject(i)
            if (!open && message.getString("role") == "system")
                system += message.getString("content")
            else chat.put(message)
        }
        val max =
            source
                .optInt("max_tokens", 6144)
                .coerceAtMost(endpoint.limit.toIntOrNull() ?: Int.MAX_VALUE)
        return JSONObject()
            .put("model", endpoint.model)
            .put("messages", chat)
            .put("stream", false)
            .put(if (open && endpoint.modernLimit) "max_completion_tokens" else "max_tokens", max)
            .apply {
                if (system.isNotEmpty()) put("system", system.joinToString("\n\n"))
                if (type == TextApi.MIMO) {
                    val think = source.optJSONObject("thinking")?.optString("type") == "enabled"
                    put("thinking", JSONObject().put("type", if (think) "enabled" else "disabled"))
                }
                if (open && endpoint.jsonMode)
                    put("response_format", JSONObject().put("type", "json_object"))
                if (endpoint.temperature && source.has("temperature"))
                    put("temperature", source.get("temperature"))
            }
    }

    private fun blocks(content: Any?): String =
        when (content) {
            is String -> content
            is JSONArray ->
                buildString {
                    for (i in 0 until content.length()) {
                        val item = content.optJSONObject(i) ?: continue
                        if (item.optString("type") == "text")
                            append(item.opt("text") as? String ?: "")
                    }
                }
            else -> ""
        }

    fun content(result: JSONObject, type: TextApi): String {
        val answer =
            if (type != TextApi.ANTHROPIC) {
                    val choice =
                        result.optJSONArray("choices")?.optJSONObject(0)
                            ?: throw MarkError("接口未返回 choices")
                    if (choice.optString("finish_reason") != "stop")
                        throw MarkError("模型输出被截断或拒绝，请检查输出上限")
                    val message =
                        choice.optJSONObject("message") ?: throw MarkError("接口未返回 message")
                    if (!message.isNull("refusal") && message.optString("refusal").isNotEmpty())
                        throw MarkError("模型拒绝了本次请求")
                    blocks(message.opt("content"))
                } else {
                    if (result.optString("stop_reason") !in setOf("end_turn", "stop_sequence"))
                        throw MarkError("模型未正常结束，请检查输出上限和接口格式")
                    blocks(result.opt("content"))
                }
                .trim()
        val json =
            if (answer.startsWith("```") && answer.endsWith("```"))
                answer.drop(3).dropLast(3).trim().let {
                    if (it.startsWith("json", true)) it.drop(4).trim() else it
                }
            else answer
        if (!json.startsWith('{') || !json.endsWith('}')) throw MarkError("模型需返回单个 JSON 对象")
        try {
            parseEngineObject(json, 24)
        } catch (_: Exception) {
            throw MarkError("模型需返回单个有效的 JSON 对象")
        }
        return json
    }

    suspend fun complete(source: JSONObject, cfg: Options, mimoEndpoint: String = MIMO_ENDPOINT, record: (Charge) -> Unit): String {
        val type = cfg.textApi
        val config = if (type == TextApi.MIMO) {
            cfg.mimo.validate(true)
            cfg.chat.copy(access = cfg.chat.access.copy(url = mimoEndpoint))
        } else cfg.chat
        config.validate(type)
        val request = body(source, type, config)
        val pricing = CompatibleBilling(type, config)
        check(
            (cfg.allowance?.cap ?: 0.0) == 0.0 ||
                config.input.isNotBlank() && config.output.isNotBlank()
        ) {
            "使用预算时，请先填写 ${cfg.llmName} 输入和输出单价，免费填 0"
        }
        val reserved =
            cfg.allowance?.reserve(pricing.reservation(config.model, cfg.prices, request))
        val reply =
            try {
                CompatibleHttp.post(
                    config.access,
                    config.endpoint(type),
                    request,
                    cfg.llmName,
                    if (type == TextApi.ANTHROPIC) config.version else null,
                    timeoutSeconds = cfg.llmTimeoutSeconds,
                )
            } catch (e: Exception) {
                if (reserved != null && e.notSubmitted()) cfg.allowance?.settle(reserved, 0.0)
                throw e
            }
        val result =
            try {
                parseEngineObject(reply.bytes.decodeToString(), 32)
            } catch (_: Exception) {
                error("请检查 ${cfg.llmName} 接口地址，响应需要是非流式 JSON")
            }
        val cost = pricing.receipt(config.model, cfg.prices, result, reply.sentAt)
        record(cost)
        if (reserved != null && !cost.incomplete) cfg.allowance?.settle(reserved, cost.high)
        return content(result, type)
    }

    suspend fun probe(cfg: Options): String {
        val request =
            JSONObject()
                .put("max_tokens", 128)
                .put(
                    "messages",
                    JSONArray()
                        .put(
                            JSONObject().put("role", "system").put("content", "只返回一个 JSON 对象，不要解释。")
                        )
                        .put(JSONObject().put("role", "user").put("content", "返回 {\"ok\":true}")),
                )
        var cost: Charge? = null
        val raw = complete(request, cfg) { cost = it }
        require(JSONObject(raw).optBoolean("ok")) { "已连接，但模型没有按要求返回 JSON" }
        return "${cfg.llmName} 已连接 · JSON 正常" +
            (cost?.quantity?.takeIf { it > 0 }?.let { " · $it Token" } ?: "")
    }
}

internal class CompatibleBilling(private val type: TextApi, private val config: ChatEndpoint) :
    TextBilling {
    private val input = rateValue(config.input)
    private val cached = rateValue(config.cached) ?: input
    private val write = rateValue(config.write) ?: input
    private val output = rateValue(config.output)

    override fun reservation(model: String, prices: PriceBook, request: JSONObject): Double {
        val limit = request.optInt("max_completion_tokens", request.optInt("max_tokens", 6144))
        return ((request.toString().toByteArray().size + 128L) *
            maxOf(input ?: 0.0, cached ?: 0.0, write ?: 0.0) + limit * (output ?: 0.0)) / 1e6
    }

    override fun receipt(
        model: String,
        prices: PriceBook,
        response: JSONObject,
        sentAt: Long,
    ): Charge {
        val usage = response.optJSONObject("usage")
        var invalid = false
        fun count(key: String, obj: JSONObject? = usage, optional: Boolean = false): Long {
            if (optional && obj?.has(key) != true) return 0
            val n = (obj?.opt(key) as? Number)?.toDouble()
            if (n == null || n !in 0.0..Int.MAX_VALUE.toDouble() || n % 1.0 != 0.0) {
                invalid = true
                return 0
            }
            return n.toLong()
        }
        val open = type != TextApi.ANTHROPIC
        val hit =
            if (open) count("cached_tokens", usage?.optJSONObject("prompt_tokens_details"), true)
            else count("cache_read_input_tokens", optional = true)
        val created = if (open) 0L else count("cache_creation_input_tokens", optional = true)
        val plain = if (open) count("prompt_tokens") - hit else count("input_tokens")
        val out = count(if (open) "completion_tokens" else "output_tokens")
        if (plain < 0) invalid = true
        val origin =
            when {
                invalid -> UsageOrigin.UNKNOWN
                input == null || output == null -> UsageOrigin.UNPRICED
                else -> UsageOrigin.API
            }
        val price =
            if (origin == UsageOrigin.API)
                (hit * (cached ?: 0.0) +
                    created * (write ?: 0.0) +
                    plain * (input ?: 0.0) +
                    out * (output ?: 0.0)) / 1e6
            else 0.0
        val miss = plain.coerceAtLeast(0) + created
        return Charge(
            Meter(ServiceKind.LLM, type.label, model, "Token"),
            hit + miss + out,
            price,
            hit = hit,
            miss = miss,
            output = out,
            origin = origin,
            sentAt = sentAt,
        )
    }
}
