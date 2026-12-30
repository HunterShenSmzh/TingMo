package cn.tingmo.desktop

import cn.tingmo.app.BookArt
import cn.tingmo.app.readLimited
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Base64
import java.util.zip.ZipFile
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import org.json.JSONObject

/** Only a bounded, flattened raster enters the book database. Never extract archive paths. */
internal object BookImages {
    private const val limit = 12 * 1024 * 1024

    fun original(file: File, art: BookArt?): ByteArray? =
        try {
            if (art == null) {
                val sidecar =
                    listOf("jpg", "jpeg", "png", "JPG", "JPEG", "PNG")
                        .map { File(file.parentFile, file.nameWithoutExtension + "." + it) }
                        .firstOrNull { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                sidecar?.let { prepare(it, false) }
            } else {
                val path = art.cover
                if (path == null) null
                else if (art.embedded != null)
                    art.embedded[path]
                        ?.takeIf { it.size in 1..limit }
                        ?.inputStream()
                        ?.use { normalize(it, false) }
                else
                    ZipFile(art.file).use { zip ->
                        val entry = zip.getEntry(path) ?: return@use null
                        if (entry.size !in 1..limit.toLong()) return@use null
                        zip.getInputStream(entry).use { normalize(it, false) }
                    }
            }
        } catch (_: Exception) {
            // A missing or unreadable cover must not make readable chapters unavailable.
            null
        }

    fun prepare(file: File, banner: Boolean): ByteArray {
        require(file.isFile && file.length() in 1..limit.toLong()) { "请选择 12 MiB 以内的图片" }
        return try {
            file.inputStream().use { normalize(it, banner) }
        } catch (_: Exception) {
            throw IllegalArgumentException("图片无法读取，请使用有效的 JPG 或 PNG 图片")
        }
    }

    internal data class Raster(val bytes: ByteArray, val width: Int, val height: Int)

    private fun normalize(input: InputStream, banner: Boolean): ByteArray =
        raster(input, limit, if (banner) 2160 else 1280) {}.bytes

    fun illustration(input: InputStream, size: Int, reserve: (Int) -> Unit): Raster {
        require(size in 1..limit)
        return raster(input, size, 1920, reserve)
    }

    fun readerPaper(bytes: ByteArray): ByteArray {
        require(bytes.size in 1..(32 * 1024 * 1024))
        return raster(bytes.inputStream(), bytes.size, 2048) {}.bytes
    }

    private fun raster(
        input: InputStream,
        size: Int,
        edge: Int,
        reserve: (Int) -> Unit,
    ): Raster {
        val image =
            MemoryCacheImageInputStream(input.readLimited(size).inputStream()).use { stream ->
                val reader =
                    ImageIO.getImageReaders(stream).asSequence().firstOrNull()
                        ?: throw IllegalArgumentException("图片格式不支持")
                try {
                    require(reader.formatName.lowercase() in setOf("jpeg", "png", "gif"))
                    reader.setInput(stream, true, true)
                    val w = reader.getWidth(0)
                    val h = reader.getHeight(0)
                    require(w in 1..16384 && h in 1..16384 && w.toLong() * h <= 48_000_000)
                    reserve(w * h)
                    val step = (maxOf(w, h) / edge).coerceAtLeast(1)
                    reader.read(
                        0,
                        reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) },
                    )
                } finally {
                    reader.dispose()
                }
            }
        val scale = minOf(1.0, edge.toDouble() / maxOf(image.width, image.height))
        val w = maxOf(1, (image.width * scale).toInt())
        val h = maxOf(1, (image.height * scale).toInt())
        val rgb = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val graphics = rgb.createGraphics()
        try {
            graphics.setRenderingHint(
                RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BICUBIC,
            )
            graphics.drawImage(image, 0, 0, w, h, Color.WHITE, null)
        } finally {
            graphics.dispose()
        }
        return ByteArrayOutputStream().use { out ->
            MemoryCacheImageOutputStream(out).use { require(ImageIO.write(rgb, "jpg", it)) }
            Raster(out.toByteArray(), w, h)
        }
    }

    fun encode(data: ByteArray?): String? = data?.let { Base64.getEncoder().encodeToString(it) }

    fun changes(params: JSONObject): Map<String, ByteArray?> = buildMap {
        for (slot in listOf("cover", "banner")) {
            if (!params.has(slot)) continue
            if (params.isNull(slot)) put(slot, null)
            else {
                val text = params.getString(slot)
                require(text.length in 1..(limit * 4 / 3))
                val bytes = Base64.getDecoder().decode(text)
                require(bytes.size > 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte())
                put(slot, bytes)
            }
        }
    }
}
