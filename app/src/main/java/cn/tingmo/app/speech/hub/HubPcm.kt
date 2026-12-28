package cn.tingmo.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

private const val TARGET_HZ = 24000
private const val MAX_SAMPLES = 8 * 1024 * 1024

// Reject empty, constant (including non-zero DC), and near-silent automatic samples before
// storing a binding. This is a signal sanity check, not a speaker or transcription classifier.
internal fun Pcm.checkSample() {
    require(rate == TARGET_HZ && bytes.size % 2 == 0 && samples in rate * 2..rate * 20) {
        "样音需为 2–20 秒的 24 kHz 单声道 PCM16"
    }
    val signal = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    val frame = rate / 50
    var active = 0
    while (signal.remaining() >= frame) {
        var sum = 0L
        var squares = 0L
        repeat(frame) {
            val x = signal.get().toLong()
            sum += x
            squares += x * x
        }
        // At least 100 ms of AC energy above roughly -64 dBFS.
        if (squares * frame - sum * sum > 20L * 20 * frame * frame && ++active >= 5) return
    }
    throw IllegalArgumentException("样音没有足够的有效语音")
}

private fun waveCheck(condition: Boolean) {
    require(condition) { "Hub WAV 音频损坏或不支持，请检查格式和采样率" }
}

private data class HubWave(
    val audio: Int,
    val audioSize: Int,
    val format: Int,
    val bits: Int,
    val channels: Int,
    val rate: Int,
) {
    val stride = bits / 8
    val frameSize = stride * channels
}

private fun readHubWave(data: ByteArray): HubWave {
    val wave = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    fun tag(at: Int) = data.decodeToString(at, at + 4)
    fun u16(at: Int) = wave.getShort(at).toInt() and 0xffff
    waveCheck(
        data.size >= 44 && tag(0) == "RIFF" && tag(8) == "WAVE" && wave.getInt(4) == data.size - 8
    )
    var cursor = 12
    var fmt = -1
    var fmtSize = 0
    var audio = -1
    var audioSize = 0
    while (cursor <= data.size - 8) {
        val name = tag(cursor)
        val size = wave.getInt(cursor + 4)
        cursor += 8
        waveCheck(size in 0..(data.size - cursor))
        when (name) {
            "fmt " -> {
                waveCheck(fmt == -1 && size >= 16)
                fmt = cursor
                fmtSize = size
            }
            "data" -> {
                waveCheck(audio == -1 && size > 0)
                audio = cursor
                audioSize = size
            }
        }
        cursor += size
        if (size and 1 != 0 && cursor < data.size) cursor++ // RIFF chunk padding
    }
    waveCheck(cursor == data.size && fmt >= 0 && audio >= 0)
    var format = u16(fmt)
    val channels = u16(fmt + 2)
    val rate = wave.getInt(fmt + 4)
    val frameSize = u16(fmt + 12)
    val bits = u16(fmt + 14)
    if (format == 0xfffe) {
        // WAVE_FORMAT_EXTENSIBLE. Subtype must be PCM or IEEE float.
        waveCheck(fmtSize >= 40 && u16(fmt + 16) in 22..fmtSize - 18 && u16(fmt + 18) <= bits)
        format = wave.getInt(fmt + 24)
        waveCheck(
            wave.getInt(fmt + 28) == 0x00100000 &&
                wave.getInt(fmt + 32) == 0xaa000080.toInt() &&
                wave.getInt(fmt + 36) == 0x719b3800
        )
    }
    waveCheck(rate in 8000..192000 && channels in 1..8)
    waveCheck(
        when (format) {
            1 -> bits in listOf(8, 16, 24, 32)
            3 -> bits == 32 || bits == 64
            else -> false
        }
    )
    val stride = bits / 8
    waveCheck(
        frameSize == channels * stride &&
            audioSize % frameSize == 0 &&
            wave.getInt(fmt + 8) == frameSize * rate
    )
    return HubWave(audio, audioSize, format, bits, channels, rate)
}

/**
 * Audio separation and transcription take the original file, preserving channel layout and sampling
 * rate. Reject corrupt floating-point samples.
 */
internal fun validateHubWave(bytes: ByteArray) {
    val info = readHubWave(bytes)
    if (info.format == 3) {
        val wave = ByteBuffer.wrap(bytes, info.audio, info.audioSize).order(ByteOrder.LITTLE_ENDIAN)
        if (info.bits == 32) while (wave.hasRemaining()) waveCheck(wave.float.isFinite())
        else while (wave.hasRemaining()) waveCheck(wave.double.isFinite())
    }
}

/**
 * Local reference audio and downloaded clips share one representation. The original WAV stays
 * untouched. No Android codec or temporary file is needed.
 */
internal fun hubPcm(data: ByteArray): Pcm {
    val info = readHubWave(data)
    val (audio, audioSize, format, bits, channels, rate) = info
    val frameSize = info.frameSize
    val stride = info.stride
    val wave = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val frames = audioSize / frameSize
    val samples = ((frames.toLong() * TARGET_HZ + rate / 2) / rate).coerceAtLeast(1L)
    require(samples <= MAX_SAMPLES) { "Hub 单段音频过长，请缩短段落" }
    if (format == 1 && channels == 1 && bits == 16 && rate == TARGET_HZ)
        return Pcm(TARGET_HZ, data.copyOfRange(audio, audio + audioSize), -1)

    // Keep sub-sample precision until the final mono PCM16 rounding.
    fun mono(frame: Int): Double {
        var p = audio + frame * frameSize
        var sum = 0.0
        repeat(channels) {
            sum +=
                when {
                    format == 3 -> {
                        val sample =
                            if (bits == 32) wave.getFloat(p).toDouble() else wave.getDouble(p)
                        waveCheck(sample.isFinite())
                        sample.coerceIn(-1.0, 1.0) * 32768.0
                    }
                    bits == 8 -> ((data[p].toInt() and 255) - 128) * 256.0
                    bits == 16 -> wave.getShort(p).toDouble()
                    bits == 24 ->
                        wave.getShort(p + 1).toDouble() + (data[p].toInt() and 255) / 256.0
                    else -> wave.getInt(p) / 65536.0
                }
            p += stride
        }
        return sum / channels
    }
    val target = ByteBuffer.allocate(samples.toInt() * 2).order(ByteOrder.LITTLE_ENDIAN)
    fun emit(value: Double) {
        target.putShort(value.roundToInt().coerceIn(-32768, 32767).toShort())
    }
    if (rate == TARGET_HZ) {
        repeat(frames) { emit(mono(it)) }
    } else {
        val filter = HubResampler(rate)
        // Even at 192 kHz the largest kernel covers fewer than 256 frames.
        val buffer = DoubleArray(256)
        var read = 0
        repeat(samples.toInt()) { i ->
            val time = i.toLong() * rate
            val frame = (time / TARGET_HZ).toInt()
            val end = minOf(frame + filter.radius, frames - 1)
            while (read <= end) {
                buffer[read and 255] = mono(read)
                read++
            }
            val taps = filter.phase((time % TARGET_HZ).toInt())
            val start = frame - filter.radius + 1
            var value = 0.0
            for (k in taps.indices) value +=
                taps[k] * buffer[(start + k).coerceIn(0, frames - 1) and 255]
            emit(value)
        }
    }
    return Pcm(TARGET_HZ, target.array(), -1)
}

/**
 * Polyphase Hann-windowed sinc. Low-pass before downsampling to avoid folding high frequencies into
 * the voice range. The phase uses absolute sample time.
 */
private class HubResampler(inputRate: Int) {
    private val cutoff = .94 * minOf(1.0, TARGET_HZ.toDouble() / inputRate)
    val radius = ceil(12 / cutoff).toInt()
    private val phases = if (inputRate % TARGET_HZ == 0) 1 else 480
    private val kernels = arrayOfNulls<DoubleArray>(phases)

    fun phase(remainder: Int): DoubleArray {
        val index = remainder * phases / TARGET_HZ
        kernels[index]?.let {
            return it
        }
        val kernel =
            DoubleArray(radius * 2) { k ->
                val x = k - radius + 1 - index.toDouble() / phases
                val sinc = if (x == 0.0) cutoff else sin(PI * x * cutoff) / (PI * x)
                sinc * (.5 + .5 * cos(PI * x / radius))
            }
        val gain = kernel.sum()
        for (i in kernel.indices) kernel[i] /= gain
        kernels[index] = kernel
        return kernel
    }
}
