package cn.tingmo.app

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.Charset

/**
 * Unencrypted BOOKMOBI only. The first flow contains prose, later KF8 flows contain styles or
 * media.
 */
internal object ExtraPalm {
    private const val TEXT_LIMIT = 16 * EXTRA_MB
    private const val RECORD_LIMIT = 65536

    private fun ByteBuffer.u16(offset: Int) = getShort(offset).toInt() and 65535

    private fun ByteArray.u8(i: Int) = this[i].toInt() and 255

    fun read(file: File, book: ExtraBook, encoding: String) {
        RandomAccessFile(file, "r").use { f ->
            require(f.length() >= 94)
            f.seek(60)
            require(f.readLong() == 0x424f4f4b4d4f4249L) { "文件不含有效的 BOOKMOBI 标识" }
            f.seek(76)
            val count = f.readUnsignedShort()
            require(count >= 2 && 78L + 8L * count <= f.length()) { "MOBI 目录残缺" }
            val offsets = IntArray(count + 1)
            var prev = 78 + 8 * count
            for (i in 0 until count) {
                val at = f.readInt()
                f.readInt()
                require(at >= prev && at <= f.length()) { "MOBI 数据位置异常" }
                offsets[i] = at
                prev = at
            }
            offsets[count] = f.length().toInt()
            fun record(i: Int, limit: Int): ByteArray {
                require(i in 0 until count)
                val size = offsets[i + 1] - offsets[i]
                require(size in 1..limit) { "MOBI 记录过大或缺失" }
                f.seek(offsets[i].toLong())
                val bytes = ByteArray(size)
                f.readFully(bytes)
                return bytes
            }
            val header = record(0, 2 * EXTRA_MB)
            val h = ByteBuffer.wrap(header)
            require(header.size >= 40 && h.getInt(16) == 0x4d4f4249) { "缺少 MOBI 文件头" }
            val length = h.getInt(20)
            require(length in 24..header.size - 16)
            require(h.u16(12) == 0 && (length < 164 || h.getInt(172) <= 0)) { "不支持带有 DRM 保护的电子书" }
            val expected = h.getInt(4)
            val blocks = h.u16(8)
            require(expected in 1..TEXT_LIMIT && blocks in 1 until count) {
                "MOBI 仅支持 16 MB 以内的完整正文"
            }
            val charset =
                when {
                    encoding != "自动" -> Charset.forName(encoding)
                    h.getInt(28) == 1252 -> Charset.forName("windows-1252")
                    h.getInt(28) == 65001 -> Charsets.UTF_8
                    else -> error("请为 MOBI 手动指定字符编码")
                }
            if (length >= 76) {
                val start = h.getInt(84)
                val bytes = h.getInt(88)
                if (bytes in 1..2048 && start in 16..header.size - bytes)
                    String(header, start, bytes, charset)
                        .trim(' ', '\u0000')
                        .takeIf { it.isNotEmpty() }
                        ?.let { book.name = it }
            }
            var cover = -1
            var p = length + 16
            if (
                length >= 116 &&
                    h.getInt(128) and 64 != 0 &&
                    p + 12 <= header.size &&
                    h.getInt(p) == 0x45585448
            ) {
                val bytes = h.getInt(p + 4)
                val entries = h.getInt(p + 8)
                require(bytes in 12..header.size - p && entries in 0..16384)
                val end = p + bytes
                p += 12
                repeat(entries) {
                    require(p + 8 <= end)
                    val tag = h.getInt(p)
                    val total = h.getInt(p + 4)
                    require(total in 8..end - p)
                    when {
                        tag == 100 && total <= 2048 && book.author.isBlank() ->
                            book.author = String(header, p + 8, total - 8, charset)
                        tag == 503 && total in 9..2048 ->
                            book.name = String(header, p + 8, total - 8, charset)
                        tag == 201 && total == 12 -> cover = h.getInt(p + 8)
                    }
                    p += total
                }
            }
            val codec = h.u16(0)
            require(codec in listOf(1, 2, 17480)) { "不支持的 MOBI 压缩方式" }
            val dict =
                if (codec == 17480) {
                    require(length >= 104)
                    val start = h.getInt(112)
                    val n = h.getInt(116)
                    require(n in 2..64 && start in 1..count - n)
                    Huffman(record(start, EXTRA_MB)).also { d ->
                        for (i in 1 until n) d.add(record(start + i, EXTRA_MB))
                    }
                } else null
            val flags = if (length >= 228 && h.getInt(36) >= 5) h.u16(242) else 0
            val output = ByteArrayOutputStream(expected)
            for (i in 1..blocks) {
                val data = record(i, EXTRA_MB)
                val size = withoutTrailer(data, flags)
                val decoded =
                    when (codec) {
                        1 -> data.copyOf(size)
                        2 -> palmDoc(data, size)
                        else -> dict!!.expand(data.copyOf(size))
                    }
                require(
                    decoded.size <= RECORD_LIMIT &&
                        output.size() + decoded.size <= expected + RECORD_LIMIT
                ) {
                    "MOBI 文本长度异常"
                }
                output.write(decoded)
            }
            require(output.size() >= expected) { "MOBI 文本不完整" }
            var end = expected
            if (h.getInt(36) >= 8 && length >= 184 && h.getInt(196) > 1) {
                val index = h.getInt(192)
                if (index in 1 until count) {
                    val fdst = ByteBuffer.wrap(record(index, EXTRA_MB))
                    if (
                        fdst.capacity() >= 20 &&
                            fdst.getInt(0) == 0x46445354 &&
                            fdst.getInt(12) == 0
                    )
                        end = fdst.getInt(16).takeIf { it in 1..expected } ?: error("KF8 正文位置无效")
                }
            }
            val firstImage = if (length >= 96) h.getInt(108) else -1
            val found = mutableMapOf<Int, String?>()
            var budget = 10 * EXTRA_MB
            fun image(ordinal: Int): String? {
                if (firstImage !in 1 until count || ordinal !in 0 until count - firstImage)
                    return null
                val i = firstImage + ordinal
                if (i in found) return found[i]
                val bytes = offsets[i + 1] - offsets[i]
                if (bytes !in 1..minOf(budget, 4 * EXTRA_MB)) return null
                budget -= bytes
                val id = book.embed("mobi-$i", record(i, bytes))
                found[i] = id
                return id
            }
            book.cover = image(cover)
            val text = output.toByteArray()
            ExtraDocuments.markup(
                if (text.size == end) text else text.copyOf(end),
                book,
                charset.name(),
            ) { e ->
                val number =
                    e.attr("recindex").toIntOrNull()
                        ?: e.attr("src")
                            .takeIf { it.startsWith("kindle:embed:") }
                            ?.removePrefix("kindle:embed:")
                            ?.substringBefore('?')
                            ?.toIntOrNull(32)
                if (number != null && number > 0) image(number - 1) else null
            }
        }
    }

    private fun withoutTrailer(data: ByteArray, flags: Int): Int {
        var end = data.size
        repeat(Integer.bitCount(flags ushr 1)) {
            var start = end
            var length = 0
            do {
                require(start > 0 && end - start < 4)
                val n = data.u8(--start)
                length = length or ((n and 127) shl ((end - start - 1) * 7))
            } while (n and 128 == 0)
            require(length in (end - start)..end)
            end -= length
        }
        if (flags and 1 != 0) {
            require(end > 0)
            end -= 1 + (data.u8(end - 1) and 3)
        }
        require(end >= 0)
        return end
    }

    internal fun palmDoc(data: ByteArray, size: Int = data.size): ByteArray {
        val unpacked = ByteArray(minOf(RECORD_LIMIT, size * 5))
        var cursor = 0
        var out = 0
        fun emit(value: Byte) {
            require(out < unpacked.size) { "MOBI 解压结果过大" }
            unpacked[out++] = value
        }
        while (cursor < size) {
            val n = data.u8(cursor++)
            when {
                n in 1..8 -> {
                    require(cursor + n <= size)
                    repeat(n) { emit(data[cursor++]) }
                }
                n < 128 -> emit(n.toByte())
                n >= 192 -> {
                    emit(32)
                    emit((n xor 128).toByte())
                }
                else -> {
                    require(cursor < size)
                    val token = ((n and 63) shl 8) or data.u8(cursor++)
                    val back = token ushr 3
                    require(back in 1..out)
                    repeat((token and 7) + 3) { emit(unpacked[out - back]) }
                }
            }
        }
        return unpacked.copyOf(out)
    }

    /**
     * Prefix lookup plus per-bit bounds for codes longer than eight bits. All dictionaries are
     * local.
     */
    private class Huffman(raw: ByteArray) {
        private val first = IntArray(256)
        private val minimum = LongArray(33)
        private val maximum = LongArray(33)

        private class Phrase(
            var bytes: ByteArray,
            var literal: Boolean,
            var active: Boolean = false,
        )

        private val words = mutableListOf<Phrase>()
        private var budget = 12 * EXTRA_MB

        init {
            val table = ByteBuffer.wrap(raw)
            require(raw.size >= 24 && table.getInt(0) == 0x48554646 && table.getInt(4) == 24)
            val fast = table.getInt(8)
            val slow = table.getInt(12)
            require(fast in 24..raw.size - 1024 && slow in 24..raw.size - 256)
            for (i in first.indices) first[i] = table.getInt(fast + i * 4)
            for (k in 1..32) {
                minimum[k] = table.getInt(slow + (k - 1) * 8).toLong() and 0xffffffffL
                maximum[k] = table.getInt(slow + (k - 1) * 8 + 4).toLong() and 0xffffffffL
            }
        }

        fun add(data: ByteArray) {
            val dic = ByteBuffer.wrap(data)
            require(data.size >= 16 && dic.getInt(0) == 0x43444943 && dic.getInt(4) == 16)
            val total = dic.getInt(8)
            val width = dic.getInt(12)
            require(total in 1..131072 && width in 0..16 && words.size < total)
            val count = minOf(1 shl width, total - words.size)
            require(16 + 2 * count <= data.size)
            repeat(count) { i ->
                val start = 16 + dic.u16(16 + 2 * i)
                require(start + 2 <= data.size)
                val flags = dic.u16(start)
                val length = flags and 0x7fff
                budget -= length
                require(budget >= 0 && start + 2 + length <= data.size)
                words +=
                    Phrase(data.copyOfRange(start + 2, start + 2 + length), flags and 0x8000 != 0)
            }
        }

        fun expand(data: ByteArray, depth: Int = 0): ByteArray {
            require(depth <= 24 && data.size <= RECORD_LIMIT)
            var bits = 0
            var index = 0
            var value = 0L
            val result = ByteArrayOutputStream()
            while (index < data.size || bits > 0) {
                while (bits < 32 && index < data.size) {
                    value = (value shl 8) or data.u8(index++).toLong()
                    bits += 8
                }
                val code =
                    (if (bits < 32) value shl (32 - bits) else value ushr (bits - 32)) and
                        0xffffffffL
                val entry = first[(code ushr 24).toInt()]
                var n = entry and 31
                require(n > 0)
                var top = (entry ushr 8).toLong()
                if (entry and 128 == 0) {
                    while (n <= 32 && (code ushr (32 - n)) < minimum[n]) n++
                    require(n <= 32)
                    top = maximum[n]
                }
                if (n > bits) break
                bits -= n
                val id = top - (code ushr (32 - n))
                require(id >= 0 && id < words.size)
                val word = words[id.toInt()]
                if (!word.literal) {
                    require(!word.active)
                    word.active = true
                    word.bytes = expand(word.bytes, depth + 1)
                    budget -= word.bytes.size
                    require(budget >= 0)
                    word.active = false
                    word.literal = true
                }
                require(word.bytes.isNotEmpty() && result.size() + word.bytes.size <= RECORD_LIMIT)
                result.write(word.bytes)
            }
            return result.toByteArray()
        }
    }
}
