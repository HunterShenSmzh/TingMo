package cn.tingmo.app

import java.io.*

/** Keep compatible MP3 frames and encode just the new PCM takes in a compressed chapter. */
internal class Mp3Copies(private val out: OutputStream, tags: AudioTags) {
    private var rate = 0
    private var mono = false
    private var samples = 0L
    val elapsed
        get() = if (rate == 0) 0L else samples * 1000L / rate

    init {
        val meta = ByteArrayOutputStream()
        val data = DataOutputStream(meta)
        fun frame(name: String, body: ByteArray) {
            data.writeBytes(name)
            data.writeInt(body.size)
            data.writeShort(0)
            data.write(body)
        }
        frame("TIT2", byteArrayOf(1) + tags.title.toByteArray(Charsets.UTF_16))
        if (tags.author.isNotBlank())
            frame("TPE1", byteArrayOf(1) + tags.author.toByteArray(Charsets.UTF_16))
        tags.cover?.let {
            frame("APIC", byteArrayOf(0) + "image/jpeg".toByteArray() + byteArrayOf(0, 3, 0) + it)
        }
        out.write(byteArrayOf(73, 68, 51, 3, 0, 0))
        for (i in 3 downTo 0) out.write((meta.size() shr (7 * i)) and 127)
        meta.writeTo(out)
    }

    fun append(file: File) = append(Recording(file))

    fun append(clip: Recording) {
        if (clip.file.extension == "wav") {
            check(rate == 0 || rate == ArchiveAudio.RATE && mono) { "本章音频格式不一致" }
            rate = ArchiveAudio.RATE
            mono = true
            samples += ChapterMp3.encode(clip.file, out).size / ChapterMp3.FRAME * 1152
            return
        }
        val before = samples
        val error = "原录音不是兼容的 MP3，请改选 AAC 或 M4B"
        DataInputStream(clip.file.inputStream().buffered()).use { source ->
            require(source.skip(clip.start) == clip.start) { error }
            var left = clip.size
            val buf = ByteArray(2048)
            while (left > 0) {
                require(left >= 4) { error }
                source.readFully(buf, 0, 4)
                if (buf.decodeToString(0, 3) == "TAG" && left == 128L) break
                if (buf.decodeToString(0, 3) == "ID3") {
                    source.readFully(buf, 4, 6)
                    val n =
                        (6..9).fold(0) { n, i -> (n shl 7) or (buf[i].toInt() and 127) } +
                            if (buf[5].toInt() and 16 != 0) 10 else 0
                    require(n <= left - 10 && source.skipBytes(n) == n) { error }
                    left -= 10 + n
                    continue
                }
                val h = buf[1].toInt() and 255
                val v = (h shr 3) and 3
                val p = buf[2].toInt() and 255
                val freq = (p shr 2) and 3
                val bit = p shr 4
                require(
                    buf[0] == (-1).toByte() &&
                        h and 224 == 224 &&
                        h and 6 == 2 &&
                        v != 1 &&
                        freq < 3 &&
                        bit in 1..14
                ) {
                    error
                }
                val hz = frequency[freq] shr (if (v == 3) 0 else if (v == 2) 1 else 2)
                val single = buf[3].toInt() and 192 == 192
                require(rate == 0 || rate == hz && single == mono) { error }
                rate = hz
                mono = single
                val n =
                    (if (v == 3) 144000 * high[bit] else 72000 * low[bit]) / rate +
                        ((p shr 1) and 1)
                require(n in 4..buf.size && n <= left) { error }
                source.readFully(buf, 4, n - 4)
                left -= n
                val info = 4 + (if (v == 3) (if (single) 17 else 32) else (if (single) 9 else 17))
                if (
                    samples == before &&
                        n >= info + 4 &&
                        buf.decodeToString(info, info + 4) in listOf("Info", "Xing")
                )
                    continue
                samples += if (v == 3) 1152 else 576
                out.write(buf, 0, n)
            }
        }
        require(samples > before) { error }
    }

    companion object {
        private val frequency = intArrayOf(44100, 48000, 32000)
        private val high =
            intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
        private val low = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
    }
}
