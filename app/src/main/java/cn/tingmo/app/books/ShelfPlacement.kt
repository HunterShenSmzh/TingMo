package cn.tingmo.app

import androidx.compose.foundation.lazy.grid.LazyGridLayoutInfo
import androidx.compose.ui.geometry.Offset
import kotlin.math.abs

/** A movable gap occupies one complete slot, so the grid keeps its size during a drag. */
internal data class ShelfPlacement(val index: Int, val center: Boolean)

internal fun LazyGridLayoutInfo.placement(
    finger: Offset,
    inset: Float,
    count: Int,
    gap: Int,
    folder: Boolean,
): ShelfPlacement? {
    if (
        finger.x !in 0f..viewportSize.width.toFloat() ||
            finger.y !in 0f..viewportSize.height.toFloat()
    )
        return null
    val first = totalItemsCount - count
    val x = finger.x - inset
    val y = finger.y + viewportStartOffset
    // LazyGrid reports the final layout slots independently of each item's placement animation.
    // Ignore full-width headers. The last row may end with several empty cells.
    val cells = visibleItemsInfo.filter { it.index >= first && it.row >= 0 }
    val row = cells.minByOrNull { abs(y - it.offset.y - it.size.height / 2f) }?.row ?: return null
    val line = cells.filter { it.row == row }
    val cell = line.minBy { abs(x - it.offset.x - it.size.width / 2f) }
    val index = cell.index - first
    if (index !in 0 until count) return null
    val u = (x - cell.offset.x) / cell.size.width
    val v = (y - cell.offset.y) / line.maxOf { it.size.height }
    if (v < -.12f && index == cell.column) return null
    if (u in 0.23f..0.77f && v in 0.08f..0.85f) return ShelfPlacement(index, center = !folder)
    val after =
        when {
            u < .23f -> false
            u > .77f -> true
            else -> v >= .5f
        }
    val boundary = if (after) index + 1 else index
    // An insertion immediately before or after the placeholder is a no-op.
    return ShelfPlacement(if (boundary > gap) boundary - 1 else boundary, center = false)
}
