package cn.tingmo.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Decode and resample into a single seekable PCM16 WAV, one codec buffer at a time. */
internal object ArchiveAudio {
    const val RATE = 48000
    private const val MAX_BYTES = 0xffffffffL - 36L
    private val illegal = Regex("""[\\/:*?"<>|\p{Cntrl}]""")

    fun title(name: String) = name.replace(illegal, "_").trim(' ', '.').take(58).ifBlank { "听墨" }

    fun filename(ch: Chapter, mp3: Boolean = false) =
        ch.no.toString().padStart(5, '0') + " - " + title(ch.title) + if (mp3) ".mp3" else ".wav"

    fun export(
        context: Context,
        db: Library,
        chapters: List<Chapter>,
        mode: Int,
        out: OutputStream,
        align: Boolean = context.getSharedPreferences("listen", 0).getBoolean("align", true),
        mp3: Boolean = false,
        mix: ExportMix? = null,
        report: (String) -> Unit = {},
    ) {
        require(chapters.isNotEmpty() && chapters.all { it.done }) { "请选择已经合成完整的章节" }
        val temp = File.createTempFile("chapter-", ".wav", context.cacheDir)
        try {
            fun chapter(i: Int, ch: Chapter, target: OutputStream) {
                val line = "第 ${i+1}/${chapters.size} 章"
                report("正在导出 $line")
                fun progress(at: Int, n: Int) {
                    if (at % 5 == 0 || at == n) report("$line · $at/$n 句")
                }
                // Reuse compressed frames in script order, including after a single-sentence retake.
                if (mp3 && mode == 0 && !align && mix == null) {
                    val clips = db.exportClips(ch)
                    if (clips.all { it.packed || it.file.extension == "wav" }) {
                        clips.forEachIndexed { n, clip ->
                            if (clip.packed) clip.copyTo(target)
                            else ChapterMp3.encode(clip.file, target)
                            progress(n + 1, clips.size)
                        }
                        return
                    }
                }
                render(db, ch, mode, temp, align, mix = mix, report = ::progress)
                if (mp3) {
                    var blocks = 0
                    ChapterMp3.encode(temp, target) {
                        if (blocks++ % 48 == 0) report("$line · 正在编码 MP3")
                    }
                } else temp.inputStream().use { it.copyTo(target, 65536) }
            }
            if (chapters.size == 1) chapter(0, chapters.single(), out)
            else ZipOutputStream(out.buffered(65536)).use { zip ->
                zip.setLevel(if (mp3) 0 else 1)
                chapters.forEachIndexed { i, ch ->
                    zip.putNextEntry(ZipEntry(filename(ch, mp3)))
                    chapter(i, ch, zip)
                    zip.closeEntry()
                }
            }
        } finally {
            temp.delete()
        }
    }

    fun render(
        db: Library,
        ch: Chapter,
        mode: Int,
        destination: File,
        align: Boolean = true,
        timing: (Cue, Long, Long) -> Unit = { _, _, _ -> },
        mix: ExportMix? = null,
        report: (Int, Int) -> Unit = { _, _ -> },
    ) {
        val lines = db.lines(ch.id)
        require(ch.done && lines.size == ch.total && mode in Pacing.labels.indices) { "请先完成本章合成" }
        val starts = ArrayList<Long>()
        val rendered = ArrayList<Cue>()
        output(destination) { f ->
            var previous: Edges? = null
            val zeros = ByteArray(65536)
            for ((i, cue) in lines.withIndex()) {
                require(cue.clip.isNotBlank()) { "第 ${i+1} 句尚未合成" }
                val file = db.recording(cue.clip)
                require(file.size > 0 && file.size == cue.size) { "第 ${i+1} 句音频缺失，请重新合成" }
                val edges =
                    if (mode == 0) null
                    else file.edges(System.nanoTime() + 1_500_000_000L)
                if (i > 0) {
                    val pause = Pacing.padding(lines[i - 1], cue, previous, edges, mode)
                    var bytes = (pause * RATE / 1000L * 2).toInt()
                    while (bytes > 0) {
                        val part = minOf(bytes, zeros.size)
                        f.write(zeros, 0, part)
                        bytes -= part
                    }
                }
                previous = edges
                val start = f.filePointer
                try {
                    append(file, f, align)
                } catch (e: Exception) {
                    throw IOException("第 ${i+1} 句无法导出，请检查音频和剩余空间", e)
                }
                val begin = (start - 44) / 96
                val end = (f.filePointer - 44) / 96
                timing(cue, begin, end)
                if (mix != null) {
                    starts.add(begin)
                    rendered.add(cue.copy(duration = end - begin))
                }
                report(i + 1, lines.size)
            }
        }
        if (mix != null) {
            starts.add((destination.length() - 44) / 96)
            mix.render(db, ch, rendered, starts, destination) { report(lines.size, lines.size) }
        }
    }

    /** The optional tracks use the same stereo downmix and resampler as speech, without levelling. */
    internal fun samples(source: File, directory: File?): ShortArray {
        val temp = File.createTempFile("sound-", ".wav", directory)
        try {
            output(temp) { append(Recording(source), it, false) }
            val count = (temp.length() - 44) / 2
            require(count in 1L..RATE * 241L) { "音效素材长度异常" }
            val track = ShortArray(count.toInt())
            val data = ByteArray(65536)
            val pcm = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            RandomAccessFile(temp, "r").use { file ->
                file.seek(44)
                var pos = 0
                while (pos < track.size) {
                    val size = minOf(track.size - pos, data.size / 2)
                    file.readFully(data, 0, size * 2)
                    pcm.rewind()
                    pcm.get(track, pos, size)
                    pos += size
                }
            }
            return track
        } finally {
            temp.delete()
        }
    }

    fun levelClip(file: File, destination: File) = levelClip(Recording(file), destination)

    fun levelClip(clip: Recording, destination: File) = output(destination) { append(clip, it, true) }

    private fun append(clip: Recording, f: RandomAccessFile, align: Boolean) {
        val start = f.filePointer
        val meter = if (align) SpeechLevel() else null
        decode(clip, Sink(f, meter))
        if (meter != null) SpeechLevel.apply(f, start, f.filePointer, meter.gain())
    }

    /** Read the original take without playback gaps, normalization, overlays or a temporary WAV. */
    fun inspect(clip: Recording, read: (ByteBuffer) -> Unit) = decode(clip, Sink(null, null, read))

    private fun decode(clip: Recording, sink: Sink) {
        val file = clip.file
        // System and HTTP read-aloud segments have no format suffix.
        val wave =
            file.extension == "wav" ||
                file.extension == "clip" &&
                    DataInputStream(file.inputStream()).use { it.readInt() == 0x52494646 }
        if (wave) wav(file, sink) else compressed(clip, sink)
        sink.finish()
    }

    private fun output(destination: File, write: (RandomAccessFile) -> Unit) {
        RandomAccessFile(destination, "rw").use { f ->
            f.setLength(0)
            val header = Pcm(RATE, ByteArray(0), 0).wav()
            f.write(header)
            write(f)
            val size = f.filePointer - 44
            require(size in 2..MAX_BYTES) { "单章导出超出 WAV 上限" }
            ByteBuffer.wrap(header)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(4, (size + 36).toInt())
                .putInt(40, size.toInt())
            f.seek(0)
            f.write(header)
        }
    }

    private class Sink(
        private val file: RandomAccessFile?,
        private val meter: SpeechLevel?,
        private val read: ((ByteBuffer) -> Unit)? = null,
    ) {
        private val buffer = ByteBuffer.allocate(65536).order(ByteOrder.LITTLE_ENDIAN)
        private var rate = 0
        private var last = 0
        private var frames = 0L
        private var cursor = 0L

        private fun flush() {
            if (file == null) {
                buffer.flip()
                checkNotNull(read)(buffer)
            } else {
                check(file.filePointer + buffer.position() <= MAX_BYTES + 44)
                file.write(buffer.array(), 0, buffer.position())
            }
            buffer.clear()
        }

        private fun emit(value: Int) {
            if (!buffer.hasRemaining()) flush()
            meter?.add(value)
            buffer.putShort(value.toShort())
            cursor += rate
        }

        // Keep interpolation phase and the last frame across buffer boundaries.
        fun accept(data: ByteBuffer, hz: Int, channels: Int) {
            require(hz in 8000..96000 && (rate == 0 || hz == rate) && channels in 1..2)
            rate = hz
            data.order(ByteOrder.LITTLE_ENDIAN)
            require(data.remaining() % (2 * channels) == 0)
            while (data.hasRemaining()) {
                val a = data.short.toInt()
                val value = if (channels == 1) a else (a + data.short.toInt()) / 2
                val end = frames * RATE
                while (cursor <= end) {
                    val offset = end - cursor
                    emit(value + ((last - value) * offset / RATE).toInt())
                }
                last = value
                frames++
            }
            require(frames <= rate * 1200L)
        }

        fun finish() {
            require(frames > 0)
            val count = (frames * RATE + rate / 2) / rate
            while (cursor / rate < count) emit(last)
            flush()
        }
    }

    /** Validate once on import. Keep a local PCM copy usable by playback and offline mixing. */
    fun importSound(source: File, destination: File, seconds: Int) = output(destination) { file ->
        val sink = Sink(file, null)
        val header = ByteArray(44)
        DataInputStream(source.inputStream()).use { it.readFully(header) }
        val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val plain = b.getInt(0) == 0x46464952 && b.getInt(8) == 0x45564157 &&
            b.getInt(12) == 0x20746d66 && b.getInt(36) == 0x61746164 &&
            b.getShort(20).toInt() == 1 && b.getShort(34).toInt() == 16
        if (plain) {
            require(b.getInt(40).toLong() + 44 == source.length())
            val rate = b.getInt(24)
            val channels = b.getShort(22).toInt()
            require(channels in 1..2 && source.length() - 44 <= rate.toLong() * seconds * channels * 2)
            wav(source, sink, channels)
        } else {
            var frames = 0L
            decodeCompressed(true, { extractor ->
                source.inputStream().use { extractor.setDataSource(it.fd) }
                require(extractor.trackCount == 1)
                val format = extractor.getTrackFormat(0)
                require(format.getString(MediaFormat.KEY_MIME) in
                    setOf("audio/mpeg", "audio/mp4a-latm", "audio/raw", "audio/flac", "audio/opus", "audio/vorbis"))
            }) { data, hz, channels ->
                require(channels in 1..2)
                frames += data.remaining() / (2 * channels)
                require(frames <= hz.toLong() * seconds)
                sink.accept(data, hz, channels)
            }
        }
        sink.finish()
        require(file.filePointer >= 44 + RATE / 10)
    }

    private fun wav(file: File, sink: Sink, channels: Int = 1) {
        DataInputStream(file.inputStream().buffered()).use { input ->
            val header = ByteArray(44)
            input.readFully(header)
            val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val rate = b.getInt(24)
            val pcm = b.getInt(40)
            require(
                pcm > 0 &&
                    pcm + 44L == file.length() &&
                    b.getShort(20).toInt() == 1 &&
                    b.getShort(22).toInt() == channels &&
                    b.getShort(34).toInt() == 16
            )
            val bytes = ByteArray(65536)
            var left = pcm
            while (left > 0) {
                val size = minOf(left, bytes.size)
                input.readFully(bytes, 0, size)
                sink.accept(ByteBuffer.wrap(bytes, 0, size), rate, channels)
                left -= size
            }
        }
    }

    private fun compressed(clip: Recording, sink: Sink) =
        decodeCompressed(clip.file.extension == "clip", { source ->
            if (clip.packed)
                clip.file.inputStream().use { source.setDataSource(it.fd, clip.start, clip.size) }
            else source.setDataSource(clip.file.path)
        }, sink::accept)

    // The same bounded decoder is used for in-memory MP3 reference samples.
    internal fun decodeCompressed(
        allowOther: Boolean,
        open: (MediaExtractor) -> Unit,
        consume: (ByteBuffer, Int, Int) -> Unit,
    ) {
        val source = MediaExtractor()
        try {
            open(source)
            require(source.trackCount > 0)
            val format = source.getTrackFormat(0)
            val mime = format.getString(MediaFormat.KEY_MIME)
            require(
                mime != null &&
                    (mime == "audio/mpeg" || allowOther && mime.startsWith("audio/"))
            )
            source.selectTrack(0)
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                var eof = false
                val info = MediaCodec.BufferInfo()
                var deadline = System.nanoTime() + 10_000_000_000L
                while (true) {
                    check(System.nanoTime() < deadline) { "解码超时" }
                    if (!eof) {
                        val slot = codec.dequeueInputBuffer(2000)
                        if (slot >= 0) {
                            val bytes =
                                source.readSampleData(checkNotNull(codec.getInputBuffer(slot)), 0)
                            if (bytes < 0) {
                                codec.queueInputBuffer(
                                    slot,
                                    0,
                                    0,
                                    0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                eof = true
                            } else {
                                codec.queueInputBuffer(slot, 0, bytes, source.sampleTime, 0)
                                source.advance()
                            }
                        }
                    }
                    val slot = codec.dequeueOutputBuffer(info, 2000)
                    if (slot < 0) continue
                    try {
                        if (
                            info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            val raw = codec.outputFormat
                            require(
                                !raw.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                                    raw.getInteger(MediaFormat.KEY_PCM_ENCODING) ==
                                        AudioFormat.ENCODING_PCM_16BIT
                            )
                            val data = checkNotNull(codec.getOutputBuffer(slot))
                            data.position(info.offset)
                            data.limit(info.offset + info.size)
                            consume(
                                data,
                                raw.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                                raw.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                            )
                            deadline = System.nanoTime() + 10_000_000_000L
                        }
                    } finally {
                        codec.releaseOutputBuffer(slot, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            } finally {
                codec.release()
            }
        } finally {
            source.release()
        }
    }
}
