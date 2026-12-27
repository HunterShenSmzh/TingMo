package cn.tingmo.app

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.*
import okio.BufferedSource
import org.json.JSONObject

/** A completed SSE stream. Mono PCM16, including the silence around each sentence. */
class Pcm(val rate: Int, val bytes: ByteArray, val charged: Int) {
    val samples
        get() = bytes.size / 2

    val ms
        get() = 1000L * samples / rate

    fun wav(): ByteArray {
        val b = ByteBuffer.allocate(44 + bytes.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + bytes.size).put("WAVEfmt ".toByteArray()).putInt(16)
        b.putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(bytes.size).put(bytes)
        return b.array()
    }

    // Keep every sample once. Prefer the centre of a quiet interval near the text boundary.
    fun split(weights: List<Int>, continuous: (Int) -> Boolean = { false }): List<Pcm> {
        if (weights.size == 1) return listOf(this)
        require(weights.isNotEmpty() && weights.all { it > 0 } && ms >= weights.size * 80L) {
            "合并音频太短，请关闭合并重试"
        }
        val window = rate / 100
        val signal = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val rms =
            DoubleArray(samples / window) {
                var sum = 0.0
                repeat(window) {
                    val s = signal.get().toInt()
                    sum += s * s
                }
                sqrt(sum / window)
            }
        val threshold = maxOf(55.0, (rms.maxOrNull() ?: 0.0) * 0.018)
        val quiet = mutableListOf<Pair<Int, Int>>()
        var begin = 0
        for (i in 0..rms.size) {
            if (i < rms.size && rms[i] < threshold) continue
            if (i - begin >= 6) quiet.add((i + begin) / 2 to i - begin)
            begin = i + 1
        }
        val totalWeight = weights.sum()
        var p = 0
        var weight = 0
        return weights.mapIndexed { i, w ->
            weight += w
            val end =
                if (i == weights.lastIndex) samples
                else {
                    val low = p / window + 8
                    val high = rms.size - 8 * (weights.lastIndex - i)
                    val target =
                        (rms.size.toDouble() * weight / totalWeight)
                            .roundToInt()
                            .coerceIn(low, high)
                    // A word inside the sentence has no requested gap. A pause much later
                    // (e.g. at the next comma) must not swallow a short intervening term.
                    val inline = continuous(i)
                    val reach = if (inline) 3 else maxOf(15, rms.size / 5)
                    val best =
                        quiet
                            .filter { (it.first in low..high) && abs(it.first - target) <= reach }
                            .minByOrNull { abs(it.first - target) - min(40, it.second) * 2 }
                            ?.first
                    val radius = if (inline) 3 else 10
                    val at =
                        best
                            ?: (max(low, target - radius)..min(high, target + radius)).minBy {
                                rms[it] + abs(it - target) * 0.001
                            }
                    at * window
                }
            Pcm(rate, bytes.copyOfRange(p * 2, end * 2), 0).also { p = end }
        }
    }
}

object SpeechStream {
    fun read(source: BufferedSource, onFirst: () -> Unit = {}): Pcm {
        var channels = 0
        var rate = 0
        var events = 0
        val bytes = ByteArrayOutputStream()
        while (!source.exhausted()) {
            if (++events > 24000) throw IOException("流式事件数量异常")
            val line = source.readUtf8LineStrict(2L * 1024 * 1024)
            if (!line.startsWith("data:")) continue
            val data = line.substring(5).trim()
            if (data == "[DONE]") break
            val frame = JSONObject(data)
            when (val type = frame.optString("type")) {
                "speech.created" -> {
                    check(
                        rate == 0 &&
                            frame.getString("format") == "pcm" &&
                            frame.getInt("bit_depth") == 16
                    ) {
                        "流式音频格式不支持"
                    }
                    channels = frame.getInt("channels")
                    rate = frame.getInt("sample_rate")
                    require(channels in 1..2 && rate in 8000..96000) { "流式音频参数不支持" }
                }
                "speech.audio.delta" -> {
                    val raw = Base64.getDecoder().decode(frame.getString("audio"))
                    check(rate > 0 && raw.isNotEmpty() && raw.size % (channels * 2) == 0) {
                        "流式音频帧损坏"
                    }
                    if (bytes.size() == 0) onFirst()
                    require(bytes.size() + raw.size / channels <= 16 * 1024 * 1024) { "流式音频过长" }
                    if (channels == 1) bytes.write(raw)
                    else {
                        var j = 0
                        for (i in raw.indices step 4) {
                            val left = (raw[i].toInt() and 255) + (raw[i + 1].toInt() shl 8)
                            val right = (raw[i + 2].toInt() and 255) + (raw[i + 3].toInt() shl 8)
                            val value = (left + right) / 2
                            raw[j++] = value.toByte()
                            raw[j++] = (value shr 8).toByte()
                        }
                        bytes.write(raw, 0, j)
                    }
                }
                "speech.audio.done" -> {
                    check(rate > 0 && bytes.size() >= rate / 20) { "没有收到有效流式音频" }
                    return Pcm(
                        rate,
                        bytes.toByteArray(),
                        frame.optJSONObject("usage")?.optInt("input_characters", -1) ?: -1,
                    )
                }
                else ->
                    if ("error" in type || "failed" in type) throw IOException("MOSS 流式合成失败，可继续合成")
            }
        }
        throw java.io.EOFException("流式音频中断，已保留完整句，请继续合成")
    }
}
