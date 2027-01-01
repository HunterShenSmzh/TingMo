package cn.tingmo.app

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

private const val SAMPLES_PER_MS = ArchiveAudio.RATE / 1000
private const val BLOCK = 8192

/** One active take. Loops advance through pauses. A shot stops after one pass. */
private class MixingTrack(val span: MixSpan, val samples: TrackSamples) {
    private val start = span.start * SAMPLES_PER_MS
    private val stop = span.end * SAMPLES_PER_MS
    private val duration = stop - start
    private val once = span.layer == SoundPack.EFFECTS
    private val length = if (once) minOf(duration, samples.size.toLong()) else duration
    private val attack = minOf(span.attack * SAMPLES_PER_MS, length / 3)
    private val release = minOf(span.release * SAMPLES_PER_MS, length / 3)
    private val overlap = if (span.layer == SoundPack.MUSIC && samples.size > ArchiveAudio.RATE * 3)
        minOf(1200 * SAMPLES_PER_MS, samples.size / 3) else 0
    private val repeat = samples.size - overlap
    private var cursor = 0

    fun add(output: FloatArray, offset: Long, size: Int, duck: FloatArray?): Boolean {
        val first = maxOf(0L, start - offset).toInt()
        val last = minOf(size.toLong(), start + length - offset).toInt()
        for (i in first until last) {
            val pos = offset + i - start
            var value = samples[cursor].toFloat()
            if (cursor >= repeat) {
                val incoming = cursor - repeat
                value += (samples[incoming] - value) * (incoming.toFloat() / overlap)
            }
            val scale = when {
                pos < attack -> pos.toFloat() / attack
                length - pos < release -> (length - pos).toFloat() / release
                else -> 1f
            }
            output[i] += value * span.gain * scale * (if (once || duck == null) 1f else duck[i])
            if (++cursor == samples.size) cursor = overlap
        }
        return offset + size < start + length
    }
}

// Leave ordinary samples untouched. Round off peaks instead of wrapping or clipping loud syllables.
private fun peak(value: Float): Short {
    val excess = abs(value) - 29000f
    if (excess <= 0f) return value.toInt().toShort()
    val result = (29000f + 3767f * excess / (3767f + excess)).toInt()
    return (if (value < 0) -result else result).toShort()
}

/** Mix into the temporary 48 kHz narration WAV only. Never load an entire chapter into memory. */
internal fun mixWave(
    voice: File, spans: List<MixSpan>, tick: () -> Unit, load: (String) -> ShortArray,
) = mixTracks(voice, spans, tick, 0) { TrackSamples(load(it)) }

/** Keep the loop head and one moving page. File handles never outlive a page read. */
internal class TrackSamples(private val pcm: ShortArray, private val wav: File? = null) {
    constructor(file: File) : this(ShortArray(0), file)
    val size = if (wav == null) pcm.size else {
        val bytes = wav.length() - 44
        require(bytes in 2L..57600000L && bytes % 2 == 0L)
        (bytes / 2).toInt()
    }
    private val head = if (wav == null) null else page(0, ByteArray(minOf(size, 65536) * 2))
    private val block = if (size > 65536 && wav != null) ByteArray(131072) else ByteArray(0)
    val storage = pcm.size * 2 + block.size + (head?.capacity() ?: 0) * 2
    private var current = head
    private var start = 0

    private fun page(offset: Int, bytes: ByteArray): java.nio.ShortBuffer {
        RandomAccessFile(checkNotNull(wav), "r").use {
            it.seek(44 + offset * 2L)
            it.readFully(bytes, 0, minOf(bytes.size, (size - offset) * 2))
        }
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    }

    operator fun get(index: Int): Short {
        if (head == null) return pcm[index]
        if (index < head.capacity()) return head[index]
        if (index < start || index >= start + 65536) {
            start = index / 65536 * 65536
            current = page(start, block)
        }
        return checkNotNull(current)[index - start]
    }
}

internal fun mixTracks(
    voice: File, spans: List<MixSpan>, tick: () -> Unit, depth: Int, load: (String) -> TrackSamples,
) {
    val bytes = ByteArray(BLOCK * 2)
    val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    val mix = FloatArray(BLOCK)
    val envelope = DuckEnvelope()
    val duck = if (depth > 0 && spans.any { it.layer != SoundPack.EFFECTS }) FloatArray(BLOCK) else null
    val playing = mutableListOf<MixingTrack>()
    val cache = object : android.util.LruCache<String, TrackSamples>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: TrackSamples) = value.storage
    }
    var next = 0
    RandomAccessFile(voice, "rw").use { file ->
        val frames = (file.length() - 44) / 2
        var pos = 0L
        while (pos < frames) {
            if (pos % (BLOCK * 32) == 0L) tick()
            val n = minOf(BLOCK.toLong(), frames - pos).toInt()
            while (next < spans.size && spans[next].start * SAMPLES_PER_MS < pos + n) {
                val span = spans[next++]
                val track = cache.get(span.id) ?: load(span.id).also {
                    check(it.size > 0) { "音效素材无法解码" }
                    cache.put(span.id, it)
                }
                playing += MixingTrack(span, track)
            }
            if (playing.isNotEmpty() || duck != null) {
                val address = 44 + pos * 2
                file.seek(address)
                file.readFully(bytes, 0, n * 2)
                if (duck != null) {
                    var start = 0
                    while (start < n) {
                        val end = minOf(start + SAMPLES_PER_MS * 10, n)
                        var hits = 0
                        for (i in start until end step 12) {
                            if (pcm[i].toInt() !in -512..511 && ++hits == 2) break
                        }
                        val before = envelope.gain
                        val after = envelope.step(hits >= 2, depth, ((end - start + 24) / 48).coerceAtLeast(1))
                        val delta = (after - before) / (end - start)
                        for (i in start until end) duck[i] = before + delta * (i - start)
                        start = end
                    }
                }
                mix.fill(0f)
                playing.removeAll { !it.add(mix, pos, n, duck) }
                for (i in 0 until n) if (mix[i] != 0f) pcm.put(i, peak(pcm[i] + mix[i]))
                file.seek(address)
                file.write(bytes, 0, n * 2)
            }
            pos += n
        }
    }
}
