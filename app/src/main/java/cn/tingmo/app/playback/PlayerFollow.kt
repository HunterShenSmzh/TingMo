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

@Composable
internal fun FollowTranscript(
    list: LazyListState,
    state: Listening,
    layout: TextLayoutResult?,
    enabled: Boolean,
    onDrag: () -> Unit,
) {
    val playback by rememberUpdatedState(state)
    val text by rememberUpdatedState(layout)
    val drag by rememberUpdatedState(onDrag)
    val inset = with(LocalDensity.current) { 12.dp.roundToPx() }
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect { if (it is DragInteraction.Start) drag() }
    }
    val index = state.index
    LaunchedEffect(list, state.ch.id, index, state.current.id, enabled, inset) {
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
            if (height <= 0 || playback.index != index) return@snapshotFlow null
            val focus =
                item.size - inset - block.size.height + block.focusY(playback.speechFraction())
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
