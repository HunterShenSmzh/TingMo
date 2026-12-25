package cn.tingmo.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AlignmentSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ReplacementSpan
import android.text.style.UnderlineSpan
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class ArtTap(val entry: ArtMark) {
    var bounds: RectF? = null
}

/** The glyph positions returned by Layout can differ from justified text on some OEM builds. */
internal class NoteMarker(private val tap: ArtTap) : ReplacementSpan() {
    override fun getSize(
        paint: Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return kotlin.math.ceil(paint.measureText(text, start, end)).toInt().coerceAtLeast(1)
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint,
    ) {
        val box =
            RectF(x, top.toFloat(), x + getSize(paint, text, start, end, null), bottom.toFloat())
        tap.bounds = box
        val old = paint.color
        paint.color = 0x4875bca5
        canvas.drawRoundRect(box, 6f, 6f, paint)
        paint.color = old
        canvas.drawText(text, start, end, x, y.toFloat(), paint)
    }
}

/**
 * Measure from metadata. A chapter can contain many images, only visible ones should be decoded.
 */
internal class ArtSpan(val entry: ArtMark, private val dims: Pair<Int, Int>) : ReplacementSpan() {
    // Only visible spans hold an image. Recording an offscreen text block must never start I/O.
    var bitmap: Bitmap? = null
    var failed = false
    private var w = 1
    private var h = 1
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    fun resize(width: Int, height: Int): Boolean {
        val factor = minOf(width.toFloat() / dims.first, height.toFloat() / dims.second)
        val newW = (dims.first * factor).roundToInt().coerceAtLeast(1)
        val newH = (dims.second * factor).roundToInt().coerceAtLeast(1)
        if (w == newW && h == newH) return false
        w = newW
        h = newH
        return true
    }

    override fun getSize(
        paint: Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int {
        if (fm != null) {
            fm.top = -h
            fm.ascent = -h
            fm.descent = 0
            fm.bottom = 0
        }
        return w
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint,
    ) {
        val rect = RectF(x, (y - h).toFloat(), x + w, y.toFloat())
        val bmp = bitmap
        if (bmp != null) {
            brush.alpha = 255
            canvas.drawBitmap(bmp, null, rect, brush)
        } else {
            brush.color = 0x15587869
            canvas.drawRoundRect(rect, 10f, 10f, brush)
            if (failed) canvas.drawText("插图不可用", x, rect.centerY(), paint)
        }
    }
}

private val visibleUrl =
    Regex("""https?://[A-Za-z0-9./_~:?=#&%+@!$*,;()-]{1,2040}""", RegexOption.IGNORE_CASE)

internal fun PageText.withArt(context: Context, marks: List<ArtMark>): PageText {
    if (marks.isEmpty() && !text.contains("http", ignoreCase = true)) return this
    val out = SpannableStringBuilder(text)
    fun decorate(s: Any, lo: Int, hi: Int) {
        if (lo < hi) out.setSpan(s, lo, hi, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    val pictures = mutableListOf<ArtMark>()
    for (m in marks) {
        if (m.anchor !in 0..source.last()) continue
        if (m.kind == "image") {
            pictures += m
            continue
        }
        if (m.width !in 1..source.last() - m.anchor || m.kind !in listOf("web", "note", "jump"))
            continue
        val start = maxOf(contentStart, displayed(m.anchor))
        val end = displayed(m.anchor + m.width)
        val tap = ArtTap(m)
        decorate(tap, start, end)
        decorate(UnderlineSpan(), start, end)
        if (m.kind == "note" && end - start in 1..6) decorate(NoteMarker(tap), start, end)
        else decorate(BackgroundColorSpan(0x4875bca5), start, end)
    }
    // Plain TXT and visible EPUB URLs have no anchor element. Keep explicit book links
    // authoritative.
    for (found in visibleUrl.findAll(text, contentStart)) {
        val href = found.value.trimEnd('.', ',', ';', '!', '?', ')')
        if (!httpLink(href)) continue
        val start = found.range.first
        val end = start + href.length
        if (out.getSpans(start, end, ArtTap::class.java).isNotEmpty()) continue
        decorate(
            ArtTap(ArtMark(original(start), original(end) - original(start), "web", href)),
            start,
            end,
        )
        decorate(UnderlineSpan(), start, end)
        decorate(BackgroundColorSpan(0x4875bca5), start, end)
    }
    if (pictures.isEmpty()) return PageText(out, source, contentStart)
    val positions = source.toMutableList()
    val bounds = mutableMapOf<String, Pair<Int, Int>?>()
    var prefix = 0
    // Work backwards so existing link, highlight and speaker spans follow their original text.
    for (m in pictures.sortedBy { it.anchor }.asReversed()) {
        val size =
            bounds.getOrPut(m.target) { artFile(context, m.target)?.let { imageSize(it) } }
                ?: continue
        val at = if (m.plate && m.anchor == 0) 0 else maxOf(contentStart, displayed(m.anchor))
        val before = if (at == 0 || out[at - 1] == '\n') "" else "\n"
        val after = if (at == out.length || out[at] == '\n') "" else "\n"
        val token = before + "\uFFFC" + after
        if (at < contentStart) prefix += token.length
        out.insert(at, token)
        positions.addAll(at, List(token.length) { m.anchor })
        val start = at + before.length
        decorate(ArtSpan(m, size), start, start + 1)
        decorate(ArtTap(m), start, start + 1)
        decorate(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER), start, start + 1)
    }
    return PageText(out, positions.toIntArray(), contentStart + prefix)
}

@Composable
internal fun ArtDialog(mark: ArtMark, close: () -> Unit) {
    val context = LocalContext.current
    if (mark.kind == "image") {
        Dialog(
            onDismissRequest = close,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            var failed by remember(mark) { mutableStateOf(false) }
            val image by
                produceState<android.graphics.Bitmap?>(null, mark.target) {
                    value =
                        withContext(Dispatchers.IO) {
                            ArtBitmaps.decode(context, mark.target, 2400)
                        }
                    failed = value == null
                }
            var zoom by remember(mark) { mutableFloatStateOf(1f) }
            var move by remember(mark) { mutableStateOf(Offset.Zero) }
            Box(
                Modifier.fillMaxSize().background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                image?.let { bitmap ->
                    Image(
                        bitmap.asImageBitmap(),
                        mark.label.ifBlank { "书中插图" },
                        Modifier.fillMaxSize()
                            .pointerInput(mark) {
                                detectTapGestures(
                                    onDoubleTap = { pt ->
                                        if (zoom > 1f) {
                                            zoom = 1f
                                            move = Offset.Zero
                                        } else {
                                            zoom = 2f
                                            move =
                                                Offset(
                                                    size.width * .5f - pt.x,
                                                    size.height * .5f - pt.y,
                                                )
                                        }
                                    }
                                )
                            }
                            .pointerInput(mark) {
                                detectTransformGestures { center, pan, factor, _ ->
                                    val next = (zoom * factor).coerceIn(1f, 6f)
                                    val delta = center - Offset(size.width * .5f, size.height * .5f)
                                    val pos = delta + (move - delta) * (next / zoom) + pan
                                    val mx = size.width * (next - 1f) * .5f
                                    val my = size.height * (next - 1f) * .5f
                                    move = Offset(pos.x.coerceIn(-mx, mx), pos.y.coerceIn(-my, my))
                                    zoom = next
                                }
                            }
                            .graphicsLayer {
                                scaleX = zoom
                                scaleY = zoom
                                translationX = move.x
                                translationY = move.y
                            },
                        contentScale = ContentScale.Fit,
                    )
                }
                    ?: if (failed) Text("插图不可用", color = Color.White)
                    else CircularProgressIndicator(color = Color.White)
                FilledTonalIconButton(
                    close,
                    Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(12.dp),
                ) {
                    Icon(Icons.Rounded.Close, "关闭插图")
                }
            }
        }
        return
    }
    val web = mark.kind == "web" && httpLink(mark.target)
    AlertDialog(
        onDismissRequest = close,
        title = { Heading(if (web) "在浏览器中打开链接？" else "脚注") },
        text = {
            SelectionContainer { Text(mark.target, Modifier.verticalScroll(rememberScrollState())) }
        },
        confirmButton = {
            TextButton({
                if (web) {
                    try {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, mark.target.toUri())
                                .addCategory(Intent.CATEGORY_BROWSABLE)
                        )
                    } catch (_: Exception) {
                        Toast.makeText(context, "没有应用可打开该链接", Toast.LENGTH_SHORT).show()
                    }
                }
                close()
            }) {
                Text(if (web) "打开" else "关闭")
            }
        },
        dismissButton = { if (web) TextButton(close) { Text("取消") } },
    )
}
