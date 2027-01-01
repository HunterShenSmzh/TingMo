package cn.tingmo.app

import android.content.Context
import android.graphics.Bitmap
import java.io.*
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject

internal enum class EditionFormat {
    M4B,
    AAC,
    MP3,
}

internal data class EditionVolume(val book: Book, val chapters: List<Chapter>)

internal fun Library.editionVolumes(book: Long, series: Boolean, skip: Boolean = skipExtras(book)): List<EditionVolume> {
    val ids = if (series) checkNotNull(seriesFor(book)) { "系列已变化，请重新选择" }.books else listOf(book)
    val index = books().associateBy { it.id }
    return ids.map { id -> EditionVolume(index.getValue(id), chapters(id).automaticScope(skip).filter { it.chars > 0 }) }
}

internal fun List<EditionVolume>.signature() =
    joinToString("|") { v ->
            v.book.id.toString() +
                "=" +
                v.chapters.joinToString(",") { "${it.id}.${it.ready}.${it.total}" }
        }
        .digest()

internal fun List<Chapter>.audioParts(format: EditionFormat): List<List<Chapter>> {
    if (format != EditionFormat.M4B) return map(::listOf)
    val result = mutableListOf<MutableList<Chapter>>()
    var time = 0L
    for (ch in this) {
        if (result.isEmpty() || result.last().size >= 255 || time + ch.duration > 43200000L) {
            result.add(mutableListOf())
            time = 0
        }
        result.last().add(ch)
        time += ch.duration
    }
    return result
}

private fun ZipOutputStream.entry(name: String, block: () -> Unit) {
    putNextEntry(ZipEntry(name))
    block()
    closeEntry()
}

internal fun srtTime(ms: Long) =
    String.format(
        Locale.ROOT,
        "%02d:%02d:%02d,%03d",
        ms / 3600000,
        ms / 60000 % 60,
        ms / 1000 % 60,
        ms % 1000,
    )

internal object AudioEdition {
    fun export(
        ctx: Context,
        db: Library,
        volumes: List<EditionVolume>,
        format: EditionFormat,
        out: OutputStream,
        pacing: Int,
        align: Boolean,
        mix: ExportMix? = null,
        report: (String) -> Unit,
    ) {
        require(
            volumes.isNotEmpty() &&
                volumes.all { it.chapters.isNotEmpty() && it.chapters.all(Chapter::done) }
        ) {
            "请先完成所选范围的配音"
        }
        val temps = mutableListOf<File>()
        fun temp() = File.createTempFile("edition-", ".tmp", ctx.cacheDir).also { temps += it }
        try {
            val wave = temp()
            val audio = temp()
            val sizes = temp()
            val subs = temp()
            ZipOutputStream(out.buffered(65536)).use { zip ->
                zip.setLevel(1)
                for ((v, volume) in volumes.withIndex()) {
                    val b = volume.book
                    val prefix =
                        (v + 1).toString().padStart(3, '0') + " " + ArchiveAudio.title(b.name) + "/"
                    val cover =
                        db.coverImage(b.id)
                            ?.let { ArtBitmaps.decode(ctx, it, 800) }
                            ?.let {
                                val bytes = ByteArrayOutputStream()
                                if (it.compress(Bitmap.CompressFormat.JPEG, 90, bytes))
                                    bytes.toByteArray()
                                else null
                            }
                    zip.entry(prefix + "book.json") {
                        zip.write(
                            JSONObject()
                                .put("title", b.name)
                                .put("author", b.author)
                                .put("chapters", volume.chapters.size)
                                .toString()
                                .toByteArray()
                        )
                    }
                    if (cover != null) zip.entry(prefix + "cover.jpg") { zip.write(cover) }
                    val parts = volume.chapters.audioParts(format)
                    for ((index, part) in parts.withIndex()) {
                        val seq = (index + 1).toString().padStart(4, '0')
                        val title =
                            if (format == EditionFormat.M4B)
                                b.name + if (parts.size > 1) " · $seq" else ""
                            else part.first().title
                        val tags = AudioTags(title, b.author, cover)
                        val file = prefix + seq + " " + ArchiveAudio.title(title)
                        val marks = mutableListOf<ChapterTime>()
                        var line = 0
                        var frames = 0L
                        fun progress(ch: Chapter) =
                            report("${v+1}/${volumes.size} 本 · 第 ${ch.no} 章 · ${format.name}")
                        subs.bufferedWriter().use { srt ->
                            fun timing(c: Cue, begin: Long, end: Long) {
                                if (c.clip == SILENT_CLIP || end <= begin) return
                                val text = c.transcript.replace('\n', ' ').replace('\r', ' ')
                                srt.write(
                                    "${++line}\n${srtTime(begin)} --> ${srtTime(end)}\n$text\n\n"
                                )
                            }
                            if (format == EditionFormat.MP3) {
                                val ch = part.single()
                                marks += ChapterTime(ch.title, 0)
                                zip.entry("$file.mp3") {
                                    val copy = Mp3Copies(zip, tags)
                                    val clips = db.exportClips(ch)
                                    val direct = clips.count { !it.packed && it.file.extension == "mp3" }
                                    if (mix != null || direct in 1 until clips.size) {
                                        // Provider MP3s can have a different sample rate from the packs.
                                        ArchiveAudio.render(db, ch, 0, wave, false, ::timing, mix) { _, _ ->
                                            progress(ch)
                                        }
                                        ChapterMp3.encode(wave, zip)
                                    } else {
                                        for ((c, clip) in db.lines(ch.id).zip(clips)) {
                                            progress(ch)
                                            val start = copy.elapsed
                                            copy.append(clip)
                                            timing(c, start, copy.elapsed)
                                        }
                                    }
                                }
                            } else {
                                audio.outputStream().buffered(65536).use { raw ->
                                    DataOutputStream(sizes.outputStream().buffered()).use { indexOut
                                        ->
                                        AacStream { frame ->
                                            if (format == EditionFormat.AAC)
                                                AacStream.adts(frame, raw)
                                            else {
                                                raw.write(frame)
                                                indexOut.writeInt(frame.size)
                                            }
                                        }
                                            .use { encoder ->
                                                for (ch in part) {
                                                    progress(ch)
                                                    val start = frames / 48
                                                    marks += ChapterTime(ch.title, start)
                                                    ArchiveAudio.render(
                                                        db,
                                                        ch,
                                                        pacing,
                                                        wave,
                                                        align,
                                                        { c, a, z ->
                                                            timing(c, start + a, start + z)
                                                        },
                                                        mix,
                                                    ) { i, total ->
                                                        if (i % 5 == 0 || i == total) progress(ch)
                                                    }
                                                    encoder.append(wave) { progress(ch) }
                                                    frames += (wave.length() - 44) / 2
                                                }
                                                encoder.append(null) { progress(part.last()) }
                                            }
                                    }
                                }
                                check(audio.length() > 0) { "未生成 AAC 数据" }
                                if (format == EditionFormat.AAC)
                                    zip.entry("$file.aac") {
                                        audio.inputStream().use { it.copyTo(zip, 65536) }
                                    }
                                else
                                    zip.entry("$file.m4b") {
                                        M4b.write(zip, audio, sizes, tags, marks)
                                    }
                            }
                        }
                        zip.entry("$file.srt") { subs.inputStream().use { it.copyTo(zip, 65536) } }
                        zip.entry("$file.tsv") {
                            for (mark in marks) {
                                val titleText =
                                    mark.title
                                        .replace('\n', ' ')
                                        .replace('\t', ' ')
                                        .replace('\r', ' ')
                                zip.write("${mark.ms}\t$titleText\n".toByteArray())
                            }
                        }
                    }
                }
            }
        } finally {
            temps.forEach { it.delete() }
        }
    }
}
