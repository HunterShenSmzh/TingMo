package cn.tingmo.app

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

@Composable
internal fun AppSystemBars(night: Boolean) {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window, night) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val status = controller.isAppearanceLightStatusBars
        val nav = controller.isAppearanceLightNavigationBars
        controller.isAppearanceLightStatusBars = !night
        controller.isAppearanceLightNavigationBars = !night
        onDispose {
            controller.isAppearanceLightStatusBars = status
            controller.isAppearanceLightNavigationBars = nav
        }
    }
}

// The player reports media time (already adjusted for speed and seeks). Exclude
// sentence gaps and measured quiet edges without assuming word timestamps.
internal fun Listening.speechFraction(): Float {
    val duration = current.duration
    if (duration <= 0L) return 0f
    val edge = edges.getOrNull(index)
    val head = (edge?.head ?: 0).coerceAtLeast(0).toLong()
    val tail = (edge?.tail ?: 0).coerceAtLeast(0).toLong()
    val elapsed = time - starts[index]
    return if (head + tail >= duration) (elapsed.toFloat() / duration).coerceIn(0f, 1f)
    else ((elapsed - head).toFloat() / (duration - head - tail)).coerceIn(0f, 1f)
}

// Approximate the reading line using actual wrapping. Leave a short card still,
// and let the current line travel a little before and after the scroll.
internal fun transcriptTop(height: Int, itemHeight: Int, focus: Float): Int {
    if (itemHeight <= height) return minOf(height / 5, height - itemHeight)
    return -(focus - height * .44f)
        .roundToInt()
        .coerceIn(0, itemHeight - (height * .8f).roundToInt())
}

private fun TextLayoutResult.focusY(fraction: Float): Float {
    val length = layoutInput.text.length
    if (length == 0 || lineCount < 2) return size.height / 2f
    val position = fraction * length
    val line = getLineForOffset(position.toInt().coerceIn(0, length - 1))
    val start = getLineStart(line)
    val end = getLineEnd(line)
    val part = ((position - start) / (end - start).coerceAtLeast(1)).coerceIn(0f, 1f)
    fun center(i: Int) = (getLineTop(i) + getLineBottom(i)) / 2
    val y = center(line)
    return if (line == lineCount - 1) y else y + part * (center(line + 1) - y)
}

/** A visual sentence can span several independently seekable and editable script rows. */
internal class TranscriptBlock(val first: Int, pieces: List<Cue>, labels: SoundLabels = emptyMap()) {
    val text = pieces.joinToString("") { it.transcript }
    private val offsets = pieces.runningFold(0) { offset, cue -> offset + cue.transcript.length }
    val last = first + pieces.lastIndex
    // One inline placeholder per anchor. Never include it in a cue's spoken length.
    val marks = buildList {
        if (labels.isNotEmpty()) pieces.forEachIndexed { i, cue ->
            val words = cue.transcript
            if (words.isNotEmpty()) for (label in labels[cue.id].orEmpty()) {
                add(offsets[i] + label.anchor(words) to label.name)
            }
        }
    }.sortedBy { it.first }

    fun indexAt(offset: Int): Int {
        var raw = offset
        for ((at, _) in marks) if (at < raw) raw-- else break
        return first + offsets.indexOfLast { it <= raw }.coerceIn(0, last - first)
    }

    fun fraction(state: Listening): Float {
        val i = state.index - first
        val raw = offsets[i] + state.speechFraction() * (offsets[i + 1] - offsets[i])
        return (raw + marks.count { it.first < raw }) / (text.length + marks.size).coerceAtLeast(1)
    }
}

internal fun transcriptBlocks(lines: List<Cue>, labels: SoundLabels = emptyMap()): List<TranscriptBlock> = buildList {
    var start = 0
    while (start < lines.size) {
        var end = start + 1
        while (end < lines.size && Pacing.continues(lines[end - 1], lines[end])) end++
        add(TranscriptBlock(start, lines.subList(start, end), labels))
        start = end
    }
}

@Composable
internal fun FollowTranscript(
    list: LazyListState,
    chapter: Long,
    index: Int,
    fraction: Float,
    layout: TextLayoutResult?,
    enabled: Boolean,
    onDrag: () -> Unit,
) {
    val progress by rememberUpdatedState(fraction)
    val text by rememberUpdatedState(layout)
    val drag by rememberUpdatedState(onDrag)
    val inset = with(LocalDensity.current) { 12.dp.roundToPx() }
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect { if (it is DragInteraction.Start) drag() }
    }
    LaunchedEffect(list, chapter, index, enabled, inset) {
        if (!enabled) return@LaunchedEffect
        snapshotFlow { list.layoutInfo.totalItemsCount }.first { it > index }
        if (list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
        // Observe the desired position, not the scrolling item's current offset:
        // an animation must not restart itself on every frame.
        snapshotFlow {
            val info = list.layoutInfo
            val height =
                info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding
            val item =
                info.visibleItemsInfo.firstOrNull { it.index == index } ?: return@snapshotFlow null
            val block = text ?: return@snapshotFlow null
            if (height <= 0) return@snapshotFlow null
            val focus = item.size - inset - block.size.height + block.focusY(progress)
            transcriptTop(height, item.size, focus)
        }
            .collectLatest { top ->
                if (top == null) return@collectLatest
                val item =
                    list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
                        ?: return@collectLatest
                val distance = item.offset - top
                if (
                    abs(distance) <= 1 ||
                        distance > 0 && !list.canScrollForward ||
                        distance < 0 && !list.canScrollBackward
                )
                    return@collectLatest
                if (abs(distance) > list.layoutInfo.viewportSize.height)
                    list.scrollToItem(index, -top)
                else list.animateScrollBy(distance.toFloat(), tween(310, easing = LinearEasing))
            }
    }
}
