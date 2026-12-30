package cn.tingmo.desktop

import org.json.JSONArray
import org.json.JSONObject

private val languages =
    mapOf(
        "zh" to "Chinese",
        "en" to "English",
        "ja" to "Japanese",
        "ko" to "Korean",
        "fr" to "French",
        "de" to "German",
        "es" to "Spanish",
        "ru" to "Russian",
    )
private val spelling = Regex("[A-Za-züÜvV]+[0-5]?( [A-Za-züÜvV]+[0-5]?)*")

// Both editions use UTF-16 offsets. Android stores pauses as tenths of a second.
// A handwritten translation may bear no relation to those offsets; never attach
// the source's pronunciation to a replacement string merely by line number.
internal fun mobileDelivery(
    language: String,
    raw: String,
    source: String,
    speech: String,
): String? {
    val languageName = languages[language] ?: language.takeIf { it in languages.values }.orEmpty()
    val spec = JSONObject().put("language", languageName)
    val hints = if (raw.length in 2..65536) runCatching { JSONObject(raw) }.getOrNull() else null
    val rate = hints?.optInt("rate", 100) ?: 100
    if (rate in 80..120 && rate != 100) spec.put("lineRate", rate)
    if (hints != null && source.length in 1..8500 && (speech.isEmpty() || speech == source)) {
        val pauses = JSONArray()
        val readings = JSONArray()
        val gaps = hints.optJSONArray("p")
        var previous = 0
        if (gaps != null)
            for (i in 0 until minOf(32, gaps.length())) {
                val row = gaps.optJSONArray(i) ?: continue
                val at = row.optInt(0, -1)
                val ticks = row.optInt(1, -1)
                if (
                    at <= previous ||
                        at >= source.length ||
                        source[at].isLowSurrogate() ||
                        ticks !in 1..9
                )
                    continue
                previous = at
                pauses.put(JSONObject().put("offset", at).put("ms", ticks * 100))
            }
        val words = hints.optJSONArray("d")
        val used = mutableSetOf<String>()
        if (words != null)
            for (i in 0 until minOf(10, words.length())) {
                val row = words.optJSONArray(i) ?: continue
                val word = row.opt(0) as? String ?: continue
                val pinyin = row.opt(1) as? String ?: continue
                if (
                    word.isBlank() ||
                        word.length > 32 ||
                        !source.contains(word) ||
                        pinyin.length > 128 ||
                        !spelling.matches(pinyin) ||
                        !used.add(word)
                )
                    continue
                readings.put(JSONObject().put("word", word).put("pinyin", pinyin))
            }
        if (!pauses.isEmpty || !readings.isEmpty)
            spec.put("text", source).put("pauses", pauses).put("readings", readings)
    }
    if (languageName.isEmpty() && spec.length() == 1) return null
    return JSONObject().put("delivery", spec).delivery()
}
