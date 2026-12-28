package cn.tingmo.app

import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject

const val PRO_MODEL = "deepseek-v4-pro"
const val DESIGN_MODEL = "moss-voice-design-2.0"

internal fun String.characters() = codePointCount(0, length)

internal fun rateValue(raw: String): Double? {
    val value = raw.trim()
    if (
        value.isEmpty() ||
            value.any { it != '.' && it !in '0'..'9' } ||
            value.substringAfter('.', "").length > 8
    )
        return null
    return value.toDoubleOrNull()?.takeIf { it in 0.0..1_000_000.0 }
}

internal fun Double.decimal() =
    java.math.BigDecimal.valueOf(this).stripTrailingZeros().toPlainString()

/** Cost in CNY. Keep fractional units until reporting, including tiny cache hits. */
data class UnitPrice(val price: Double, val per: Long) {
    init {
        require(price in 0.0..1_000_000.0 && per > 0)
    }

    fun amount(units: Long): Double {
        require(units >= 0)
        return price * units / per
    }

    fun charge(
        meter: Meter,
        units: Long,
        origin: UsageOrigin,
        at: Long = System.currentTimeMillis(),
    ) = Charge(meter, units, amount(units), origin = origin, sentAt = at)
}

data class Tokens(val cached: Long, val input: Long, val output: Long) {
    init {
        require(listOf(cached, input, output).all { it in 0..Int.MAX_VALUE.toLong() })
    }

    val total
        get() = cached + input + output
}

/** Input excludes cached input. Output includes reasoning tokens when the API counts them. */
data class TokenRate(val cached: Double, val input: Double, val output: Double) {
    init {
        require(listOf(cached, input, output).all { it in 0.0..1_000_000.0 })
    }

    fun amount(u: Tokens) = (u.cached * cached + u.input * input + u.output * output) / 1_000_000.0
}

data class TokenPlan(val offPeak: TokenRate, val peak: TokenRate = offPeak) {
    fun price(usage: Tokens, band: RateBand) =
        when (band) {
            RateBand.PEAK,
            RateBand.WEEKDAY -> peak
            else -> offPeak
        }.amount(usage)

    fun upperBound(inputBytes: Long, maxOutput: Long): Double {
        fun limit(rate: TokenRate) =
            (maxOf(rate.input, rate.cached) * inputBytes + rate.output * maxOutput) / 1_000_000.0
        return maxOf(limit(peak), limit(offPeak))
    }
}

/**
 * Settings are a snapshot for one production batch and never enter the API payload or cache key.
 */
data class PriceBook(
    val flash: TokenPlan = TokenPlan(TokenRate(.02, 1.0, 4.0), TokenRate(.04, 2.0, 8.0)),
    val pro: TokenPlan = TokenPlan(TokenRate(.15, 4.5, 13.5), TokenRate(.30, 9.0, 27.0)),
    val speech: UnitPrice = UnitPrice(.20, 10000),
    val design: UnitPrice = UnitPrice(.20, 10000),
    val rates: Map<String, Double> = emptyMap(),
) {
    init {
        require(speech.per == 10000L && design.per == 10000L)
        require(rates.size <= 256 && rates.all { (k,v) ->
            k.matches(Regex("[a-zA-Z0-9._:-]{1,120}")) && v in 0.0..1_000_000.0
        })
    }

    fun encode(): String {
        fun TokenRate.json() =
            JSONObject().put("cached", cached).put("input", input).put("output", output)
        fun TokenPlan.json() = JSONObject().put("off", offPeak.json()).put("peak", peak.json())
        return JSONObject()
            .put("flash", flash.json())
            .put("pro", pro.json())
            .put("speech", speech.price)
            .put("design", design.price)
            .put("rates", JSONObject(rates))
            .toString()
    }

    companion object {
        val defaults = PriceBook()

        fun decode(raw: String): PriceBook {
            if (raw.isEmpty()) return defaults
            require(raw.length <= 32768)
            val root = JSONObject(raw)
            fun JSONObject.rate() =
                TokenRate(getDouble("cached"), getDouble("input"), getDouble("output"))
            fun JSONObject.plan() =
                TokenPlan(getJSONObject("off").rate(), getJSONObject("peak").rate())
            return PriceBook(
                root.getJSONObject("flash").plan(),
                root.getJSONObject("pro").plan(),
                UnitPrice(root.getDouble("speech"), 10000),
                UnitPrice(root.getDouble("design"), 10000),
                root.optJSONObject("rates")?.let { o ->
                    o.keys().asSequence().associateWith { o.getDouble(it) }
                }.orEmpty(),
            )
        }
    }
}

interface TextBilling {
    fun reservation(model: String, prices: PriceBook, request: JSONObject): Double

    fun receipt(model: String, prices: PriceBook, response: JSONObject, sentAt: Long): Charge
}

/** The service defines peak hours by Beijing weekdays, even on weekend make-up workdays. */
internal object DeepSeekHours {
    private val beijing = ZoneId.of("Asia/Shanghai")
    // State Council holiday notices. See docs/计费.md for the covered years and update procedure.
    private val breaks =
        mapOf(
            2026 to listOf(101..103, 215..223, 404..406, 501..505, 619..621, 925..927, 1001..1007),
            2027 to listOf(101..103, 205..213, 403..405, 501..505, 609..609, 915..915, 1001..1007),
        )

    fun band(sentAt: Long): RateBand {
        val t = Instant.ofEpochMilli(sentAt).atZone(beijing)
        if (t.dayOfWeek.value > 5 || (t.hour !in 9..11 && t.hour !in 14..17))
            return RateBand.OFF_PEAK
        val holidays = breaks[t.year] ?: return RateBand.WEEKDAY
        return if (holidays.any { t.monthValue * 100 + t.dayOfMonth in it }) RateBand.OFF_PEAK
        else RateBand.PEAK
    }
}

object DeepSeekBilling : TextBilling {
    private fun plan(model: String, prices: PriceBook) =
        when (model) {
            FLASH,
            "deepseek-v4-flash",
            "deepseek-v4-flash-vision-exp" -> prices.flash
            PRO_MODEL -> prices.pro
            else -> throw IllegalArgumentException("尚未配置该语言模型的费率，请重新选择模型")
        }

    override fun reservation(model: String, prices: PriceBook, request: JSONObject): Double {
        val bytes = request.toString().toByteArray().size + 128L
        return plan(model, prices)
            .upperBound(bytes, request.optInt("max_tokens", 6144).coerceAtLeast(0).toLong())
    }

    override fun receipt(
        model: String,
        prices: PriceBook,
        response: JSONObject,
        sentAt: Long,
    ): Charge {
        val meter = Meter(ServiceKind.LLM, "DeepSeek", model, "Token")
        val band = DeepSeekHours.band(sentAt)
        val table = plan(model, prices)
        val usage = response.optJSONObject("usage")
        var invalid = false
        fun JSONObject?.count(key: String): Long? {
            if (this == null || !has(key) || isNull(key)) return null
            val n = (opt(key) as? Number)?.toDouble()
            if (n == null || n !in 0.0..Int.MAX_VALUE.toDouble() || n % 1.0 != 0.0) {
                invalid = true
                return null
            }
            return n.toLong()
        }
        val prompt = usage.count("prompt_tokens")
        val cached =
            usage.count("prompt_cache_hit_tokens")
                ?: usage?.optJSONObject("prompt_tokens_details").count("cached_tokens")
        val uncached = usage.count("prompt_cache_miss_tokens")
        val output = usage.count("completion_tokens")
        val hit = cached ?: if (prompt != null && uncached != null) prompt - uncached else 0L
        val miss = uncached ?: if (cached != null || prompt == 0L) prompt?.minus(hit) else null
        // Preserve known counts, but never manufacture a price from contradictory or partial data.
        val units = Tokens(hit.coerceAtLeast(0), miss?.coerceAtLeast(0) ?: 0, output ?: 0)
        if (
            invalid ||
                output == null ||
                miss == null ||
                hit < 0 ||
                miss < 0 ||
                (prompt != null && prompt != hit + miss)
        ) {
            return Charge(
                meter,
                units.total,
                0.0,
                hit = units.cached,
                miss = units.input,
                output = units.output,
                origin = UsageOrigin.UNKNOWN,
                band = band,
                sentAt = sentAt,
            )
        }
        return Charge(
            meter,
            units.total,
            table.price(units, band),
            hit = units.cached,
            miss = units.input,
            output = units.output,
            origin = UsageOrigin.API,
            band = band,
            sentAt = sentAt,
        )
    }
}
