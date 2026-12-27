package cn.tingmo.app

import de.sciss.jump3r.mp3.*
import de.sciss.jump3r.mpg.Common
import de.sciss.jump3r.mpg.Interface
import de.sciss.jump3r.mpg.MPGLib
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream

/** Each cue starts on an independent frame. A chapter and its bounded cue views are valid MP3. */
internal object ChapterMp3 {
    const val FRAME = 288 // MPEG-1 Layer III, 96 kbit/s, 48 kHz, 1152 samples
    const val MS = 24L
    data class Slice(val start: Long, val size: Long, val crc: Long) {
        val duration get() = size / FRAME * MS
    }

    // Wire the codec directly. The desktop convenience API requires javax.sound.
    private fun encoder(): Lame {
        val lame = Lame()
        val gain = GainAnalysis()
        val stream = BitStream()
        val presets = Presets()
        val maths = QuantizePVT()
        val quantize = Quantize()
        val tag = VBRTag()
        val version = Version()
        val id3 = ID3Tag()
        val reservoir = Reservoir()
        val tables = Takehiro()
        val mpg = MPGLib()
        val api = Interface()
        val common = Common()
        lame.setModules(gain, stream, presets, maths, quantize, tag, version, id3, mpg)
        stream.setModules(gain, mpg, version, tag)
        id3.setModules(stream, version)
        presets.setModules(lame)
        quantize.setModules(stream, reservoir, maths, tables)
        maths.setModules(tables, reservoir, lame.enc.psy)
        reservoir.setModules(stream)
        tables.setModules(maths)
        tag.setModules(lame, stream, version)
        mpg.setModules(api, common)
        api.setModules(tag, common)
        return lame
    }

    fun encode(wav: File, out: OutputStream, start: Long = 0, tick: () -> Unit = {}): Slice {
        val header = ByteArray(44)
        DataInputStream(wav.inputStream().buffered(65536)).use { input ->
            input.readFully(header)
            val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val rate = b.getInt(24)
            val bytes = b.getInt(40).toLong() and 0xffffffffL
            require(
                header.decodeToString(0, 4) == "RIFF" && header.decodeToString(8, 16) == "WAVEfmt " &&
                    header.decodeToString(36, 40) == "data" && b.getShort(20).toInt() == 1 &&
                    b.getShort(22).toInt() == 1 && b.getShort(34).toInt() == 16 &&
                    rate in 8000..96000 && bytes > 0 && bytes % 2 == 0L && wav.length() == bytes + 44
            ) { "原始 WAV 格式异常" }
            val codec = encoder()
            val flags = codec.lame_init().apply {
                num_channels = 1
                in_samplerate = rate
                out_samplerate = ArchiveAudio.RATE
                mode = MPEGMode.MONO
                brate = 96
                quality = 5
                bWriteVbrTag = false
                write_id3tag_automatic = false
                disable_reservoir = true
            }
            try {
                check(codec.lame_init_params(flags) == 0) { "MP3 编码器初始化失败" }
                val buffer = ByteArray(8192)
                val pcm = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN)
                val samples = IntArray(buffer.size / 2)
                val mp3 = ByteArray(49152)
                val checked = CheckedOutputStream(out, CRC32())
                var size = 0L
                fun write(count: Int) {
                    check(count >= 0) { "MP3 编码失败" }
                    checked.write(mp3, 0, count)
                    size += count
                }
                var left = bytes
                while (left > 0) {
                    tick()
                    val n = minOf(left, buffer.size.toLong()).toInt()
                    input.readFully(buffer, 0, n)
                    for (i in 0 until n / 2) samples[i] = pcm.getShort(2 * i).toInt() shl 16
                    write(codec.lame_encode_buffer_int(flags, samples, samples, n / 2, mp3, 0, mp3.size))
                    left -= n
                }
                write(codec.lame_encode_flush(flags, mp3, 0, mp3.size))
                val slice = Slice(start, size, checked.checksum.value)
                val expected = bytes * 500 / rate
                check(size > 0 && size % FRAME == 0L && slice.duration in expected..expected + 3 * MS) {
                    "MP3 时长校验失败"
                }
                return slice
            } finally {
                codec.lame_close(flags)
            }
        }
    }

    /** Reopen the durable file and check every frame, interval and checksum before switching. */
    fun verify(file: File, slices: List<Slice>) {
        val frame = ByteArray(FRAME)
        val error = "MP3 校验失败，已保留原录音"
        DataInputStream(file.inputStream().buffered(65536)).use { input ->
            var at = 0L
            for (slice in slices) {
                check(slice.start == at && slice.size > 0 && slice.size % FRAME == 0L) { error }
                val crc = CRC32()
                while (at < slice.start + slice.size) {
                    input.readFully(frame)
                    check(frame[0].toInt() == -1 && frame[1].toInt() and 255 == 0xfb &&
                        frame[2].toInt() and 254 == 0x74 && frame[3].toInt() and 192 == 192) { error }
                    crc.update(frame)
                    at += FRAME
                }
                check(crc.value == slice.crc) { error }
            }
            check(at > 0 && input.read() == -1) { error }
        }
    }
}
