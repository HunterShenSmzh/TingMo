package cn.tingmo.desktop

import java.io.Writer
import java.sql.Connection
import java.time.LocalDate
import kotlin.math.roundToLong
import org.json.JSONObject

// Collapse the Android request ledger to daily public counters before writing.
// No timestamps, batch IDs, input texts, accounts or request details are exported.
internal fun Connection.writeMobileCharges(out: Writer): Int {
    var count = 0
    createStatement().use { s ->
        s.executeQuery(
                """SELECT l.book,day,kind,provider,model,unit,origin,band,
 count(*),sum(quantity),sum(minimum),sum(maximum),sum(hit),sum(miss),sum(output)
 FROM m_ledger l WHERE l.book=0 OR EXISTS (SELECT 1 FROM books b WHERE b.id=l.book)
 GROUP BY l.book,day,kind,provider,model,unit,origin,band
 ORDER BY day DESC, l.book"""
            )
            .use { r ->
                while (r.next()) {
                    val day = r.getString(2)
                    require(day.length == 10 && LocalDate.parse(day).toString() == day)
                    val kind = r.getString(3)
                    require(kind == "TTS" || kind == "LLM")
                    val provider =
                        when (r.getString(4)) {
                            "MOSS" -> "moss"
                            "DeepSeek" -> "deepseek"
                            "小米 MiMo",
                            "MiMo" -> if (kind == "TTS") "mimo" else "mimo-chat"
                            "Fish Audio" -> "fish"
                            "自定义 TTS",
                            "自定义 HTTP" -> "custom"
                            "AudioCppHub" -> "hub"
                            "OpenAI",
                            "OpenAI 兼容" -> "openai"
                            "Anthropic",
                            "Anthropic 兼容" -> "anthropic"
                            else -> if (kind == "TTS") "mobileTts" else "mobileChat"
                        }
                    val unit =
                        when (r.getString(6)) {
                            "Token",
                            "token" -> "tokens"
                            "字符",
                            "字" -> "characters"
                            "字节",
                            "UTF-8 字节" -> "bytes"
                            "次" -> "requests"
                            "毫秒" -> "milliseconds"
                            else -> "units"
                        }
                    val origin = r.getString(7)
                    val band =
                        when (r.getString(8)) {
                            "PEAK" -> "peak"
                            "OFF_PEAK" -> "off"
                            "WEEKDAY" -> "weekday"
                            else -> "flat"
                        }
                    val calls = r.getLong(9)
                    val units = r.getLong(10)
                    val low = r.getDouble(11)
                    val high = r.getDouble(12)
                    require(low.isFinite() && high.isFinite() && low >= 0 && high >= low)
                    val cached = r.getLong(13)
                    val unknown = origin == "UNKNOWN" || origin == "UNPRICED"
                    val reported = origin == "API" || origin == "SETTLED"
                    val name = r.getString(5)
                    val model =
                        if (
                            name.length in 1..160 &&
                                name.all { it.isLetterOrDigit() || it in " .()_-+" } &&
                                !name.contains("sk-", true) &&
                                !name.contains("Bearer ", true)
                        )
                            name
                        else "手机模型"
                    val data =
                        JSONObject()
                            .put("book", r.getLong(1))
                            .put("day", day)
                            .put("kind", if (kind == "LLM") "mobileChat" else "mobileTts")
                            .put("protocol", provider)
                            .put("model", model)
                            .put("unit", unit)
                            .put("band", band)
                            .put("calls", calls)
                            .put("units", units)
                            .put("characters", if (unit == "characters") units else 0L)
                            .put("input", Math.addExact(cached, r.getLong(14)))
                            .put("output", r.getLong(15))
                            .put("cached", cached)
                            .put("written", 0)
                            .put("minimum", (low * 1e6).roundToLong())
                            .put("spend", (high * 1e6).roundToLong())
                            .put("reported", if (reported) calls else 0L)
                            .put("local", if (!reported && !unknown) calls else 0L)
                            .put("unknown", if (unknown) calls else 0L)
                            .put("pending", if (unknown) (high * 1e6).roundToLong() else 0L)
                    require(++count <= 100000)
                    if (count > 1) out.write(",")
                    out.write(data.toString())
                }
            }
    }
    return count
}
