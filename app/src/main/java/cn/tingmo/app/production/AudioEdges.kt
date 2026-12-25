package cn.tingmo.app

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Derived cache next to the clip. Library.prune removes it with the unreferenced audio. */
object AudioEdges {
    private const val VERSION = 1

    private fun sidecar(file: File) = File(file.parentFile, file.nameWithoutExtension + ".edge")

    fun read(file: File, deadline: Long): Edges? {
        val info = sidecar(file)
        if (info.isFile)
            runCatching {
                DataInputStream(info.inputStream().buffered()).use { input ->
                    if (
                        input.readInt() == VERSION &&
                            input.readLong() == file.length() &&
                            input.readLong() == file.lastModified()
                    ) {
                        val a = input.readInt()
                        val b = input.readInt()
                        if (a >= 0 && b >= 0) return Edges(a, b)
                    }
                }
            }
        // Old books without analysis must still start promptly even on a slow decoder.
        return when {
            file.extension == "wav" -> runCatching { wav(file) }.getOrNull()?.let { save(file, it) }
            System.nanoTime() >= deadline -> null
            else -> analyze(file, null, deadline)
        }
    }

    fun analyze(
        file: File,
        pcm: Pcm?,
        deadline: Long = System.nanoTime() + 1_500_000_000L,
    ): Edges? {
        val edges =
            try {
                if (pcm != null) samples(pcm.rate, pcm.bytes) else compressed(file, deadline)
            } catch (_: Exception) {
                null
            }
        return edges?.let { save(file, it) }
    }

    private fun save(file: File, edges: Edges): Edges {
        try {
            DataOutputStream(sidecar(file).outputStream().buffered()).use { out ->
                out.writeInt(VERSION)
                out.writeLong(file.length())
                out.writeLong(file.lastModified())
                out.writeInt(edges.head)
                out.writeInt(edges.tail)
            }
        } catch (_: IOException) {
            /* The clip remains playable without this cache. */
        }
        return edges
    }

    private fun samples(rate: Int, bytes: ByteArray): Edges {
        val length = minOf(bytes.size, rate * 2)
        val meter = EdgeMeter(rate, 1)
        meter.accept(ByteBuffer.wrap(bytes, 0, length))
        if (bytes.size > length) meter.accept(ByteBuffer.wrap(bytes, bytes.size - length, length))
        return meter.result()
    }

    // WAV files here are exclusively the canonical 44-byte PCM16 files written by Pcm.wav().
    private fun wav(file: File): Edges =
        RandomAccessFile(file, "r").use { f ->
            val header = ByteArray(44)
            f.readFully(header)
            val rate = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(24)
            require(rate in 8000..96000)
            val bytes = ByteArray(minOf((f.length() - 44).toInt(), 4 * rate))
            if (bytes.size <= rate * 2) f.readFully(bytes)
            else {
                f.readFully(bytes, 0, rate * 2)
                f.seek(f.length() - rate * 2)
                f.readFully(bytes, rate * 2, rate * 2)
            }
            samples(rate, bytes)
        }

    private fun compressed(file: File, deadline: Long): Edges? {
        val source = MediaExtractor()
        try {
            source.setDataSource(file.path)
            if (source.trackCount == 0) return null
            source.selectTrack(0)
            val format = source.getTrackFormat(0)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            if (!mime.startsWith("audio/")) return null
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                var meter: EdgeMeter? = null
                var eof = false
                val info = MediaCodec.BufferInfo()
                val length =
                    if (format.containsKey(MediaFormat.KEY_DURATION))
                        format.getLong(MediaFormat.KEY_DURATION)
                    else 0L
                var skipped = false
                while (System.nanoTime() < deadline) {
                    if (!eof) {
                        val index = codec.dequeueInputBuffer(1000L)
                        if (index >= 0) {
                            val buf = codec.getInputBuffer(index) ?: return null
                            val size = source.readSampleData(buf, 0)
                            if (size < 0) {
                                eof = true
                                codec.queueInputBuffer(
                                    index,
                                    0,
                                    0,
                                    0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                            } else {
                                val time = source.sampleTime
                                codec.queueInputBuffer(index, 0, size, time, 0)
                                source.advance()
                                // Only the first and last second can contribute to a join.
                                if (!skipped && length > 3_000_000L && time >= 1_000_000L) {
                                    source.seekTo(
                                        length - 1_400_000L,
                                        MediaExtractor.SEEK_TO_PREVIOUS_SYNC,
                                    )
                                    skipped = true
                                }
                            }
                        }
                    }
                    val index = codec.dequeueOutputBuffer(info, 1000L)
                    if (index < 0) continue
                    try {
                        if (info.size > 0) {
                            if (meter == null) {
                                val decoded = codec.outputFormat
                                if (
                                    decoded.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                        decoded.getInteger(MediaFormat.KEY_PCM_ENCODING) !=
                                            AudioFormat.ENCODING_PCM_16BIT
                                )
                                    return null
                                meter =
                                    EdgeMeter(
                                        decoded.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                                        decoded.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                                    )
                            }
                            val bytes = codec.getOutputBuffer(index) ?: return null
                            meter.accept(bytes)
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0)
                        return meter?.result()
                }
                return null
            } finally {
                codec.release()
            }
        } finally {
            source.release()
        }
    }
}
