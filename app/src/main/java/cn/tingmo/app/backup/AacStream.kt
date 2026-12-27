package cn.tingmo.app

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.*

/** Keep one encoder open across chapter boundaries to avoid repeated priming gaps. */
internal class AacStream(private val send: (ByteArray) -> Unit) : Closeable {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val info = MediaCodec.BufferInfo()
    private var frames = 0L

    init {
        try {
            val fmt =
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, ArchiveAudio.RATE, 1)
            fmt.setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC,
            )
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, 64000)
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    fun append(wave: File?, pulse: () -> Unit) {
        val buffer = ByteArray(8192)
        var left = (wave?.length() ?: 44L) - 44L
        val input = wave?.let { DataInputStream(it.inputStream()) }
        var sent = false
        var deadline = System.nanoTime() + 15000000000L
        var previous = System.nanoTime()
        try {
            input?.readFully(ByteArray(44))
            while (true) {
                val now = System.nanoTime()
                check(now < deadline) { "AAC 编码超时" }
                if (now - previous > 500000000L) {
                    pulse()
                    previous = now
                }
                if (!sent) {
                    val slot = codec.dequeueInputBuffer(2000)
                    if (slot >= 0) {
                        val dst = checkNotNull(codec.getInputBuffer(slot))
                        dst.clear()
                        val n =
                            minOf(left, buffer.size.toLong(), dst.remaining().toLong()).toInt() and
                                -2
                        if (input != null) {
                            check(n > 0)
                            input.readFully(buffer, 0, n)
                            dst.put(buffer, 0, n)
                        }
                        codec.queueInputBuffer(
                            slot,
                            0,
                            n,
                            frames * 1000000L / ArchiveAudio.RATE,
                            if (input == null) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                        )
                        frames += n / 2
                        left -= n
                        sent = left == 0L
                        deadline = now + 15000000000L
                    }
                }
                val slot = codec.dequeueOutputBuffer(info, if (sent && input == null) 5000L else 0L)
                if (slot < 0) {
                    if (sent && input != null) return
                    continue
                }
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val src = checkNotNull(codec.getOutputBuffer(slot))
                        src.position(info.offset)
                        src.limit(info.offset + info.size)
                        val raw = ByteArray(info.size)
                        src.get(raw)
                        send(raw)
                        deadline = System.nanoTime() + 15000000000L
                    }
                } finally {
                    codec.releaseOutputBuffer(slot, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        } finally {
            input?.close()
        }
    }

    override fun close() {
        codec.release()
    }

    companion object {
        fun adts(frame: ByteArray, out: OutputStream) {
            val n = frame.size + 7
            require(n <= 8191)
            out.write(
                byteArrayOf(
                    0xff.toByte(),
                    0xf1.toByte(),
                    0x4c,
                    (0x40 or (n shr 11)).toByte(),
                    (n shr 3).toByte(),
                    ((n shl 5) or 31).toByte(),
                    0xfc.toByte(),
                )
            )
            out.write(frame)
        }
    }
}
