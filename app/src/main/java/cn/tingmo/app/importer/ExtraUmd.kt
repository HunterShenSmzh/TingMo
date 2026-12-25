package cn.tingmo.app

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.InflaterInputStream

/** Text UMD uses little-endian metadata, independent zlib chunks and chapter offsets in bytes. */
internal object ExtraUmd {
    private const val LIMIT = 24 * EXTRA_MB

    fun read(file: File, book: ExtraBook) {
        val offsets = mutableListOf<Int>()
        val titles = mutableListOf<String>()
        val body = ByteArrayOutputStream()
        var expected = 0
        var text = false
        var section = 0
        var blocks = 0
        RandomAccessFile(file, "r").use { f ->
            fun number() = Integer.reverseBytes(f.readInt())
            require(number() == 0xde9a9b89.toInt()) { "UMD 文件头不正确" }
            while (f.filePointer < f.length()) {
                require(++blocks <= 100000) { "UMD 数据块过多" }
                when (f.readUnsignedByte()) {
                    0x23 -> {
                        section = f.readUnsignedByte() or (f.readUnsignedByte() shl 8)
                        f.readUnsignedByte()
                        val size = f.readUnsignedByte() - 5
                        require(size >= 0)
                        val data = ByteArray(size)
                        f.readFully(data)
                        when (section) {
                            1 -> {
                                require(data.firstOrNull() == 1.toByte()) { "只支持纯文字 UMD" }
                                text = true
                            }
                            2 ->
                                String(data, Charsets.UTF_16LE)
                                    .trim('\u0000', ' ')
                                    .takeIf { it.isNotEmpty() }
                                    ?.let { book.name = it }
                            3 -> book.author = String(data, Charsets.UTF_16LE).trim('\u0000', ' ')
                            11 -> {
                                require(size == 4)
                                expected = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).int
                                require(expected in 1..LIMIT) { "UMD 正文超过 24 MB" }
                            }
                            12 -> break
                        }
                    }
                    0x24 -> {
                        require(text) { "不支持的 UMD 类型" }
                        number()
                        val len = number() - 9
                        require(len in 0..(8 * EXTRA_MB) && len <= f.length() - f.filePointer) {
                            "UMD 数据长度异常"
                        }
                        val data = ByteArray(len)
                        f.readFully(data)
                        when (section) {
                            0x83 -> {
                                require(len % 4 == 0 && len / 4 <= 30000)
                                val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                                while (buffer.hasRemaining()) offsets += buffer.int
                            }
                            0x84 -> {
                                var p = 0
                                while (p < data.size) {
                                    val bytes = data[p++].toInt() and 255
                                    require(
                                        bytes % 2 == 0 && p + bytes <= len && titles.size < 30000
                                    )
                                    titles +=
                                        String(data, p, bytes, Charsets.UTF_16LE)
                                            .trim('\u0000', ' ')
                                    p += bytes
                                }
                            }
                            0x81,
                            0x87 -> Unit // Optional ordering and pagination tables.
                            0x82 -> book.cover = book.embed("umd-cover", data)
                            else -> {
                                val chunk =
                                    InflaterInputStream(data.inputStream()).use {
                                        it.readLimited(minOf(2 * EXTRA_MB, LIMIT - body.size()))
                                    }
                                body.write(chunk)
                            }
                        }
                        section = 0
                    }
                    else -> error("UMD 数据块标识不正确")
                }
            }
        }
        require(
            body.size() > 0 && body.size() % 2 == 0 && (expected == 0 || expected == body.size())
        ) {
            "UMD 文本长度不匹配"
        }
        val content = String(body.toByteArray(), Charsets.UTF_16LE)
        fun append(start: Int, end: Int) {
            require(start in 0..end && end <= body.size() && start % 2 == 0 && end % 2 == 0) {
                "UMD 章节偏移无效"
            }
            content
                .substring(start / 2, end / 2)
                .replace('\u2029', '\n')
                .replace('\u2028', '\n')
                .lineSequence()
                .forEach { book.newLine(it) }
        }
        append(0, offsets.firstOrNull() ?: body.size())
        offsets.forEachIndexed { i, start ->
            book.heading(titles.getOrNull(i)?.ifBlank { null } ?: "第 ${i+1} 节")
            append(start, offsets.getOrNull(i + 1) ?: body.size())
        }
    }
}
