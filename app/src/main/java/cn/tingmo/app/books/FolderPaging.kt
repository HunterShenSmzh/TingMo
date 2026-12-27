package cn.tingmo.app

import androidx.compose.animation.core.tween
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * During a lift the pager cannot use its normal centroid-based gesture. Keep the book's pointer out
 * of the scroll distance, including while the book itself moves.
 */
internal class FolderPaging(
    val pager: PagerState,
    private val scope: CoroutineScope,
    private val rtl: Boolean,
) {
    private class Swipe(val id: PointerId, val start: Offset, val time: Long, val page: Int) {
        var horizontal = false
        var rejected = false
        var distance = 0f
    }

    private var finger: Swipe? = null
    private var animation: Job? = null
    private var settlingTo by mutableStateOf<Int?>(null)
    private var sliding by mutableStateOf(false)
    val changing
        get() = sliding || settlingTo != null || pager.isScrollInProgress

    val destination
        get() = settlingTo ?: pager.currentPage

    fun turn(page: Int) {
        if (finger != null || page !in 0 until pager.pageCount) return
        animation?.cancel()
        sliding = false
        settlingTo = page
        animation = scope.launch {
            pager.animateScrollToPage(page, animationSpec = tween(175))
            settlingTo = null
        }
    }

    fun cancelSwipe() {
        val swipe = finger ?: return
        finger = null
        if (swipe.horizontal) turn(swipe.page)
    }

    /** Return true when a stationary book can now land on a different page. */
    fun track(event: PointerEvent, owner: PointerInputChange, slop: Float): Boolean {
        if (finger == null) {
            val down =
                event.changes.firstOrNull { it.id != owner.id && it.changedToDownIgnoreConsumed() }
                    ?: return false
            finger = Swipe(down.id, down.position, down.uptimeMillis, destination)
        }
        val swipe = finger ?: return false
        val change = event.changes.firstOrNull { it.id == swipe.id }
        val width = pager.layoutInfo.pageSize.coerceAtLeast(1)
        if (change != null && !swipe.rejected) {
            val delta = change.position - swipe.start
            if (!swipe.horizontal && delta.getDistance() > slop) {
                if (abs(delta.x) > abs(delta.y)) {
                    swipe.horizontal = true
                    animation?.cancel()
                    settlingTo = null
                    sliding = true
                } else swipe.rejected = true
            }
            if (swipe.horizontal) {
                val dx = if (rtl) delta.x else -delta.x
                swipe.distance = dx.sign * (abs(dx) - slop).coerceAtLeast(0f)
                val position =
                    (swipe.page + (swipe.distance / width).coerceIn(-1f, 1f)).coerceIn(
                        0f,
                        (pager.pageCount - 1).toFloat(),
                    )
                // Only this pointer drives the pager while normal scrolling is disabled.
                val current = pager.currentPage + pager.currentPageOffsetFraction
                pager.dispatchRawDelta((position - current) * width)
            }
        }
        if (owner.pressed && change?.pressed == true) return false
        finger = null
        if (!swipe.horizontal) return false
        val elapsed = (owner.uptimeMillis - swipe.time).coerceAtLeast(1L)
        val distance = abs(swipe.distance)
        val flick = distance > slop * 1.5f && distance * 1000f / elapsed > width * 1.4f
        val step = if (distance > width * .24f || flick) swipe.distance.sign.toInt() else 0
        val page = (swipe.page + step).coerceIn(0, pager.pageCount - 1)
        turn(page)
        return page != swipe.page
    }
}
