package cn.tingmo.app

import java.io.*

internal data class ChapterTime(val title: String, val ms: Long)

internal data class AudioTags(val title: String, val author: String, val cover: ByteArray? = null)

// Single AAC-LC track, 48 kHz mono. One chunk of raw access units followed by the index.
// Limit a part to 255 chapter markers. The caller starts another file for longer novels.
internal object M4b {
    private fun DataOutputStream.box(tag: String, body: DataOutputStream.() -> Unit) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use(body)
        writeInt(bytes.size() + 8)
        writeBytes(tag)
        bytes.writeTo(this)
    }

    private fun DataOutputStream.matrix() {
        for (x in intArrayOf(65536, 0, 0, 0, 65536, 0, 0, 0, 0x40000000)) writeInt(x)
    }

    private fun DataOutputStream.track(count: Int) {
        box("stsd") {
            writeInt(0)
            writeInt(1)
            box("mp4a") {
                writeLong(1)
                writeLong(0)
                writeShort(1)
                writeShort(16)
                writeInt(0)
                writeInt(48000 shl 16)
                box("esds") {
                    writeInt(0)
                    // ES, DecoderConfig (MPEG-4 audio), AudioSpecificConfig, SLConfig.
                    write(byteArrayOf(3, 25, 0, 1, 0, 4, 17, 0x40, 0x15, 0, 32, 0))
                    writeInt(128000)
                    writeInt(64000)
                    write(byteArrayOf(5, 2, 0x11, 0x88.toByte(), 6, 1, 2))
                }
            }
        }
        box("stts") {
            writeInt(0)
            writeInt(1)
            writeInt(count)
            writeInt(1024)
        }
        box("stsc") {
            writeInt(0)
            writeInt(1)
            writeInt(1)
            writeInt(count)
            writeInt(1)
        }
        box("stco") {
            writeInt(0)
            writeInt(1)
            writeInt(36)
        }
    }

    private fun DataOutputStream.metadata(tags: AudioTags, marks: List<ChapterTime>) {
        box("udta") {
            box("chpl") {
                writeInt(1 shl 24)
                writeInt(0)
                writeByte(marks.size)
                for (mark in marks) {
                    writeLong(mark.ms * 10000)
                    var text = mark.title.take(255)
                    while (text.toByteArray().size > 255) text = text.dropLast(1)
                    val title = text.toByteArray()
                    writeByte(title.size)
                    write(title)
                }
            }
            box("meta") {
                writeInt(0)
                box("hdlr") {
                    writeLong(0)
                    writeBytes("mdirappl")
                    writeLong(0)
                    writeByte(0)
                }
                box("ilst") {
                    fun field(name: String, type: Int, bytes: ByteArray) {
                        box(name) {
                            box("data") {
                                writeInt(type)
                                writeInt(0)
                                write(bytes)
                            }
                        }
                    }
                    field("©nam", 1, tags.title.toByteArray())
                    if (tags.author.isNotBlank()) field("©ART", 1, tags.author.toByteArray())
                    field("©alb", 1, tags.title.toByteArray())
                    field("stik", 21, byteArrayOf(2))
                    tags.cover?.let { field("covr", 13, it) }
                }
            }
        }
    }

    // Sample sizes live on disk. Only the fixed-size boxes and cover are held in memory.
    fun write(
        output: OutputStream,
        audio: File,
        sizes: File,
        tags: AudioTags,
        marks: List<ChapterTime>,
    ) {
        val count = (sizes.length() / 4).toInt()
        require(
            count in 1..4000000 && audio.length() in 1..0xffffff00L && sizes.length() == count * 4L
        )
        require(marks.size in 1..255 && marks.first().ms == 0L)
        val samples = count * 1024L
        val duration = (samples / 48L).toInt()
        val out = DataOutputStream(output)
        out.box("ftyp") {
            writeBytes("M4B ")
            writeInt(0)
            writeBytes("M4B isommp42")
        }
        out.writeInt((audio.length() + 8).toInt())
        out.writeBytes("mdat")
        audio.inputStream().use { it.copyTo(out, 65536) }
        val meta = ByteArrayOutputStream().also { DataOutputStream(it).metadata(tags, marks) }
        val prefix = ByteArrayOutputStream()
        val p = DataOutputStream(prefix)
        val sizesToPatch = mutableListOf<Int>()
        fun start(tag: String) {
            sizesToPatch += prefix.size()
            p.writeInt(0)
            p.writeBytes(tag)
        }
        start("moov")
        p.box("mvhd") {
            writeInt(0)
            writeLong(0)
            writeInt(1000)
            writeInt(duration)
            writeInt(65536)
            writeShort(256)
            write(ByteArray(10))
            matrix()
            write(ByteArray(24))
            writeInt(2)
        }
        start("trak")
        p.box("tkhd") {
            writeInt(7)
            writeLong(0)
            writeInt(1)
            writeInt(0)
            writeInt(duration)
            writeLong(0)
            writeInt(0)
            writeShort(256)
            writeShort(0)
            matrix()
            writeLong(0)
        }
        start("mdia")
        p.box("mdhd") {
            writeInt(0)
            writeLong(0)
            writeInt(48000)
            writeInt(samples.toInt())
            writeShort(0x55c4)
            writeShort(0)
        }
        p.box("hdlr") {
            writeLong(0)
            writeBytes("soun")
            write(ByteArray(13))
        }
        start("minf")
        p.box("smhd") { writeLong(0) }
        p.box("dinf") {
            box("dref") {
                writeInt(0)
                writeInt(1)
                box("url ") { writeInt(1) }
            }
        }
        start("stbl")
        p.track(count)
        start("stsz")
        p.writeLong(0)
        p.writeInt(count)
        val bytes = prefix.toByteArray()
        val data = java.nio.ByteBuffer.wrap(bytes)
        for (pos in sizesToPatch) data.putInt(
            pos,
            bytes.size + sizes.length().toInt() - pos + if (pos == 0) meta.size() else 0,
        )
        out.write(bytes)
        sizes.inputStream().use { it.copyTo(out, 65536) }
        meta.writeTo(out)
    }
}
