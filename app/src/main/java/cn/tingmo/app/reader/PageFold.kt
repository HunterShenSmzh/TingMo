package cn.tingmo.app

import android.graphics.*
import androidx.core.graphics.withSave
import kotlin.math.*

/**
 * Render both drag directions in coordinates local to the spine. The reverse side is a reflected,
 * translucent copy of the page, clipped to the moving paper edge.
 */
internal class PageFold {
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val edge = Path()
    private val back = Path()

    fun draw(
        canvas: Canvas,
        bitmap: Bitmap,
        direction: Int,
        fraction: Float,
        touchY: Float,
        paper: Int,
    ) {
        if (fraction >= 1f) return
        if (fraction <= 0f) {
            canvas.drawBitmap(bitmap, 0f, 0f, null)
            return
        }
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        val t = fraction.coerceIn(0f, 1f)
        val bend = sin(PI * t).toFloat()
        val spine = w * (1 - t)
        val depth = w * .19f * bend
        val tilt = (touchY - .5f) * depth
        val a = spine + tilt
        val b = spine - tilt
        val mid = spine + .19f * depth
        val ay = a + depth * (.70f + touchY * .42f)
        val by = b + depth * (1.12f - touchY * .42f)
        edge.rewind()
        edge.moveTo(0f, 0f)
        edge.lineTo(a, 0f)
        edge.quadTo(mid, h * .5f, b, h)
        edge.lineTo(0f, h)
        edge.close()
        back.rewind()
        back.moveTo(a, 0f)
        back.quadTo(mid, h * .5f, b, h)
        back.lineTo(by, h)
        back.quadTo(spine + depth * 1.25f, h * .5f, ay, 0f)
        back.close()
        canvas.withSave {
            if (direction < 0) {
                translate(w, 0f)
                scale(-1f, 1f)
            }
            if (depth > 1f) {
                brush.shader =
                    LinearGradient(
                        spine + .52f * depth,
                        0f,
                        spine + 1.65f * depth,
                        0f,
                        0x67000000,
                        Color.TRANSPARENT,
                        Shader.TileMode.CLAMP,
                    )
                drawRect(spine, 0f, spine + depth * 1.65f, h, brush)
                brush.shader = null
            }
            withSave {
                clipPath(edge)
                if (direction < 0) {
                    translate(w, 0f)
                    scale(-1f, 1f)
                }
                drawBitmap(bitmap, 0f, 0f, null)
            }
            if (depth > 1f) {
                brush.color = paper
                drawPath(back, brush)
                withSave {
                    clipPath(back)
                    translate(2f * spine + depth * 1.1f, 0f)
                    scale(-1f, 1f)
                    if (direction < 0) {
                        translate(w, 0f)
                        scale(-1f, 1f)
                    }
                    brush.alpha = 48
                    drawBitmap(bitmap, 0f, 0f, brush)
                    brush.alpha = 255
                }
                brush.shader =
                    LinearGradient(
                        spine,
                        0f,
                        spine + depth * 1.12f,
                        0f,
                        intArrayOf(0x68000000, 0x1affffff, 0x44ffffff, 0x45000000),
                        null,
                        Shader.TileMode.CLAMP,
                    )
                drawPath(back, brush)
                brush.shader = null
            }
        }
    }
}
