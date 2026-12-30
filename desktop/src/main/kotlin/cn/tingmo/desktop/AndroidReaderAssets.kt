package cn.tingmo.desktop

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.util.HexFormat
import org.json.JSONObject

// Imported fonts are never installed or registered on the host. Bound the sfnt directory and
// each referenced table before making the bytes available to Chromium's font sanitizer.
internal fun portableFont(bytes: ByteArray): Boolean {
    val buffer = ByteBuffer.wrap(bytes)
    val size = bytes.size
    if (size !in 12..(32 * MOBILE_MB)) return false

    fun face(start: Int): Boolean {
        if (start !in 0..(size - 12)) return false
        val magic = buffer.getInt(start)
        if (magic !in listOf(0x00010000, 0x4f54544f, 0x74727565)) return false
        val count = buffer.getShort(start + 4).toInt()
        if (count !in 1..256 || start + 12 + 16 * count > size) return false
        val tags = mutableSetOf<String>()
        for (i in 0 until count) {
            val p = start + 12 + 16 * i
            val tag = String(bytes, p, 4, Charsets.US_ASCII)
            val at = buffer.getInt(p + 8)
            val length = buffer.getInt(p + 12)
            if (at !in 0..size || length !in 0..(size - at) || !tags.add(tag)) return false
            if (tag == "head" && (length < 54 || buffer.getInt(at + 12) != 0x5f0f3cf5)) return false
        }
        return tags.containsAll(listOf("head", "name", "cmap", "hhea", "hmtx", "maxp")) &&
            ("glyf" in tags && "loca" in tags || "CFF " in tags || "CFF2" in tags)
    }

    if (buffer.getInt(0) != 0x74746366) return face(0)
    val count = buffer.getInt(8)
    return count in 1..128 &&
        12 + count * 4 <= size &&
        (0 until count).all { face(buffer.getInt(12 + it * 4)) }
}

internal class AndroidReaderAssets {
    val ids = JSONObject()
    var skipped = 0
        private set

    fun add(directory: File, kind: String, bytes: ByteArray) {
        require(kind in setOf("font", "paper"))
        val font = kind == "font"
        val data =
            if (font) bytes.takeIf(::portableFont)
            else
                try {
                    BookImages.readerPaper(bytes)
                } catch (_: Exception) {
                    null
                }
        if (data == null) {
            skipped++
            return
        }
        val id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))
        val root = directory.toPath().resolve("reader-assets")
        if (ids.isEmpty) Files.createDirectory(root)
        require(Files.isDirectory(root, NOFOLLOW_LINKS))
        val filename = id + if (font) ".font" else ".jpg"
        Files.write(root.resolve(filename), data, CREATE_NEW)
        ids.put(kind, id)
    }
}
