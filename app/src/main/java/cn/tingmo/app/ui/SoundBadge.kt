package cn.tingmo.app

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.ui.graphics.toArgb

/** A single measured shape in both the Compose transcript and the Android reader. */
internal class SoundBadge(val name: String, dark: Boolean) {
    private val palette = if (dark) Night else Day
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textSize = 64f
    }
    private val title = TextUtils.ellipsize(name, paint, 400f, TextUtils.TruncateAt.END).toString()
    private val units = paint.measureText(title) + 132f

    fun width(em: Float) = units * em / 100f

    fun draw(canvas: Canvas, left: Float, center: Float, em: Float) {
        val saved = canvas.save()
        canvas.translate(left, center)
        canvas.scale(em / 100f, em / 100f)
        paint.color = palette.primaryContainer.toArgb()
        canvas.drawRoundRect(8f, -48f, units - 10f, 48f, 24f, 24f, paint)
        paint.color = palette.primary.toArgb()
        for (i in bars.indices) {
            val x = 30f + i * 12f
            val h = bars[i]
            canvas.drawRoundRect(x, -h, x + 7f, h, 3.5f, 3.5f, paint)
        }
        paint.color = palette.onPrimaryContainer.toArgb()
        canvas.drawText(title, 99f, -(paint.ascent() + paint.descent()) / 2f, paint)
        canvas.restoreToCount(saved)
    }

    private companion object {
        val bars = floatArrayOf(10f, 21f, 30f, 16f, 9f)
    }
}
