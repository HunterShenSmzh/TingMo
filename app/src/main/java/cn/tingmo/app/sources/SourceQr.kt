package cn.tingmo.app

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.net.URLDecoder

internal sealed interface ScannedSource {
    data class Link(val address: String, val upgraded: Boolean) : ScannedSource

    data class Rules(val batch: SourceImport) : ScannedSource
}

private const val LEGADO_SOURCE = "legado://import/bookSource?src="

// Treat the code as data. Never launch a URI or fetch a URL during recognition.
internal fun parseSourceQr(text: String, secrets: List<String>): ScannedSource {
    val value = text.trim().removePrefix("\uFEFF").trim()
    require(value.length in 1..16384) { "二维码内容为空或过长" }
    val content =
        if (value.startsWith(LEGADO_SOURCE, ignoreCase = true)) {
            val src = value.substring(LEGADO_SOURCE.length)
            require(!src.contains("&src=", ignoreCase = true)) { "请选择单个书源链接" }
            // Keep '+' and any existing escapes on a plain nested URL. Decode a wrapped URL once.
            if (
                src.startsWith("https://", true) ||
                    src.startsWith("http://", true) ||
                    src.startsWith("{") ||
                    src.startsWith("[")
            )
                src
            else
                try {
                    URLDecoder.decode(src.replace("+", "%2B"), "UTF-8").trim()
                } catch (_: IllegalArgumentException) {
                    error("阅读书源链接编码有误")
                }
        } else value
    if (content.startsWith("{") || content.startsWith("[")) {
        return ScannedSource.Rules(parseSourceProfiles(content, anonymous = true))
    }
    val http = content.startsWith("http://", ignoreCase = true)
    require(
        (http || content.startsWith("https://", ignoreCase = true)) &&
            content.none { it.isISOControl() || it == '\\' }
    ) {
        "请扫描书源文件链接、阅读书源导入码或书源 JSON"
    }
    val address = if (http) "https://" + content.substring(7) else content
    return ScannedSource.Link(sourceProfileUrl(address, secrets).toString(), http)
}

internal fun ContentResolver.readSourceQr(uri: Uri): String {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "请选择相册中的二维码图片" }
    val bytes = openInputStream(uri)?.use { it.readLimited(16 * 1024 * 1024) } ?: error("无法读取二维码图片")
    return decodeSourceQr(bytes)
}

// Downsample camera photos before allocating a bitmap and the decoder's pixel array.
internal fun decodeSourceQr(bytes: ByteArray): String {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val w = options.outWidth
    val h = options.outHeight
    require(w > 0 && h > 0) { "无法读取图片，请重新选择" }
    var scale = 1
    while ((w / scale).toLong() * (h / scale) > 3_000_000L || maxOf(w, h) / scale > 3200) scale *= 2
    options.inSampleSize = scale
    options.inJustDecodeBounds = false
    val bitmap =
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: error("图片解码失败，请尝试裁剪二维码")
    val source =
        try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            for (i in pixels.indices) if (pixels[i] ushr 24 == 0) pixels[i] = -1
            RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        } finally {
            bitmap.recycle()
        }
    val reader = QRCodeReader()
    for (image in listOf(source, source.invert())) {
        val binary = BinaryBitmap(HybridBinarizer(image))
        for (hint in listOf(DecodeHintType.TRY_HARDER, DecodeHintType.PURE_BARCODE)) {
            try {
                return reader.decode(binary, mapOf(hint to true)).text
            } catch (_: ReaderException) {
                // Try a tightly cropped or inverted code next.
            } finally {
                reader.reset()
            }
        }
    }
    error("未识别到二维码，请选择清晰的图片，或裁剪到单个二维码后重试")
}
