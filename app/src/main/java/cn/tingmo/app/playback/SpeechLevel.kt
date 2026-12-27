package cn.tingmo.app

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/**
 * Measure each utterance once at the shared 48 kHz mono output. BS.1770 K-weighting, 400 ms windows
 * with 75% overlap. For a shorter utterance use its actual duration. No pumping between words, and
 * pauses inserted by the player never enter the meter.
 */
internal class SpeechLevel {
    private class Stage(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double,
    ) {
        var u = 0.0
        var v = 0.0

        fun filter(x: Double): Double {
            val y = b0 * x + u
            u = b1 * x - a1 * y + v
            v = b2 * x - a2 * y
            return y
        }
    }

    private val shelf =
        Stage(
            1.53512485958697,
            -2.69169618940638,
            1.19839281085285,
            -1.69065929318241,
            0.73248077421585,
        )
    private val highPass = Stage(1.0, -2.0, 1.0, -1.99004745483398, 0.99007225036621)
    private val powers = ArrayList<Double>()
    private val recent = DoubleArray(4)
    private var count = 0
    private var sum = 0.0

    fun add(pcm: Int) {
        val v = highPass.filter(shelf.filter(pcm / 32768.0))
        sum += v * v
        if (++count % 4800 == 0) {
            recent[count / 4800 % 4] = sum
            sum = 0.0
            if (count >= 19200) powers.add(recent.sum() / 19200)
        }
    }

    fun loudness(): Double {
        if (count == 0) return Double.NEGATIVE_INFINITY
        if (powers.isEmpty()) return db((recent.sum() + sum) / count)
        val floor = 10.0.pow((-70.0 + .691) / 10)
        val gated = powers.filter { it >= floor }
        if (gated.isEmpty()) return Double.NEGATIVE_INFINITY
        val cutoff = gated.average() * .1
        return db(gated.filter { it >= cutoff }.average())
    }

    private fun db(energy: Double) = -.691 + 10 * log10(energy)

    fun gain(): Double {
        val level = loudness()
        if (level < -54 || count < 1920) return 1.0
        return 10.0.pow((TARGET - level).coerceIn(-20.0, 12.0) / 20)
    }

    companion object {
        const val TARGET = -19.0

        // Soft saturation only on unusually tall transients, below -1 dBFS sample peak.
        fun scale(sample: Int, gain: Double): Int {
            val y = sample * gain
            val over = abs(y) - 25000
            return if (over <= 0) y.roundToInt()
            else (sign(y) * (25000 + 4000 * tanh(over / 4000))).roundToInt()
        }

        fun apply(file: RandomAccessFile, start: Long, end: Long, gain: Double) {
            if (gain == 1.0) return
            val block = ByteBuffer.allocate(65536).order(ByteOrder.LITTLE_ENDIAN)
            file.seek(start)
            while (file.filePointer < end) {
                val pos = file.filePointer
                val size = minOf(end - pos, block.capacity().toLong()).toInt()
                file.readFully(block.array(), 0, size)
                for (i in 0 until size step 2) block.putShort(
                    i,
                    scale(block.getShort(i).toInt(), gain).toShort(),
                )
                file.seek(pos)
                file.write(block.array(), 0, size)
            }
        }
    }
}

/**
 * Media3 opens this on its loader thread only for the clips it is about to play. Everything,
 * including seek offsets, refers to a stable WAV until close. Unlink the temporary file after open
 * so even a killed player leaves no persistent audio copy.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RecordingSource(
    private val clip: Recording,
    private val source: FileDataSource = FileDataSource(),
) : DataSource by source {
    override fun open(dataSpec: DataSpec): Long {
        val left = clip.size - dataSpec.position
        if (left < 0) throw java.io.EOFException("超出本句长度")
        val length = if (dataSpec.length < 0) left else minOf(left, dataSpec.length)
        if (length == 0L) return 0L
        return source.open(
            dataSpec.buildUpon().setUri(Uri.fromFile(clip.file))
                .setPosition(clip.start + dataSpec.position).setLength(length).build()
        )
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class LevelSource(
    private val original: Recording,
    private val cache: File,
    private val source: FileDataSource = FileDataSource(),
) : DataSource by source {
    constructor(original: File, cache: File) : this(Recording(original), cache)
    private var temp: File? = null

    override fun open(dataSpec: DataSpec): Long {
        val f =
            try {
                File.createTempFile("voice-", ".wav", cache).also {
                    temp = it
                    ArchiveAudio.levelClip(original, it)
                }
            } catch (_: Exception) {
                discard()
                return RecordingSource(original, source).open(dataSpec)
            }
        return try {
            source.open(dataSpec.withUri(Uri.fromFile(f)))
        } finally {
            discard()
        }
    }

    private fun discard() {
        if (temp?.delete() == true) temp = null
    }

    override fun close() {
        try {
            source.close()
        } finally {
            discard()
        }
    }
}
