package cn.tingmo.app

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

internal val ShelfRow.gridKey: Any
    get() = series?.let { "series-${it.id}" } ?: book.id

/** Coordinates are valid only while this cover is placed in the lazy grid. */
internal class ShelfCoverAnchor(val width: Int) {
    var coordinates: LayoutCoordinates? = null
    var image: Bitmap? = null
}

internal data class Landing(
    val target: ShelfRow?,
    val bounds: Rect?,
    val toShelf: Boolean = false,
    val transfer: VolumeMove? = null,
    val order: List<ShelfRow>? = null,
)

internal class LiftedBook(
    val row: ShelfRow,
    val origin: Rect,
    val width: Int,
    val image: Bitmap?,
    val touch: Offset,
    val gridOrigin: Offset,
) {
    val pickup = Animatable(0f)
    val book
        get() = row.book

    val settle = Animatable(0f)
    var landing by mutableStateOf<Landing?>(null)
    var shelfBounds by mutableStateOf<Rect?>(null)
}

/**
 * Slots stay fixed while their contents slide aside. Always resolve against the order at pickup.
 */
internal class FolderSlots(
    val paging: FolderPaging,
    val columns: Int,
    val rows: Int,
    val books: List<ShelfRow>,
    val source: Series?,
    val home: () -> ShelfDrag?,
    // Unconfirmed merges have no exit boundary.
    val panel: () -> Rect?,
) {
    val perPage = columns * rows

    fun hit(point: Offset, size: IntSize, dropping: Boolean = false): ShelfRow? {
        if (
            (!dropping && paging.changing) ||
                point.x < 0 ||
                point.y < 0 ||
                point.x >= size.width ||
                point.y >= size.height
        )
            return null
        val column = (columns * point.x / size.width).toInt()
        val row = (rows * point.y / size.height).toInt()
        return books.getOrNull(paging.destination * perPage + row * columns + column)
    }

    fun destination(active: LiftedBook, to: ShelfRow?, size: IntSize): Rect? {
        val i = books.indexOfFirst { it.book.id == active.book.id }
        val j = to?.let { books.indexOf(it) } ?: i
        if (j < 0 || j / perPage != paging.destination) return null
        return active.origin.translate(
            Offset(
                (j % columns - i % columns) * size.width.toFloat() / columns,
                ((j % perPage - i % perPage) / columns) * size.height.toFloat() / rows,
            )
        )
    }
}

/** Hit-test the live grid, including off-screen rows newly revealed by edge scrolling. */
internal class ShelfDrag(
    private val grid: LazyGridState? = null,
    private val rows: List<ShelfRow> = emptyList(),
    series: List<Series> = emptyList(),
    private val inset: Float = 0f,
    val folder: FolderSlots? = null,
    private val sortable: Boolean = false,
) {
    var preview by mutableStateOf(rows)
        private set

    var candidate by mutableStateOf<ShelfRow?>(null)
        private set

    private var armed by mutableStateOf<ShelfRow?>(null)
    private var gap by mutableIntStateOf(-1)
    private var valid = false
    val inserting
        get() = gap >= 0 && preview !== rows && candidate == null

    fun arm(row: ShelfRow) {
        if (held?.landing == null && candidate == row && incoming == null) armed = row
    }

    private fun aim(active: LiftedBook) {
        val placement =
            if (sortable)
                grid?.layoutInfo?.placement(point, inset, rows.size, gap, active.row.series != null)
            else null
        valid = placement != null
        val next =
            when {
                !sortable -> hit(point)
                placement == null || !placement.center -> null
                else -> preview[placement.index]
            }?.takeUnless { it.gridKey == active.row.gridKey || it.group() != it.series }
        if (next != candidate) {
            armed = null
            candidate = next
        }
        if (placement == null || placement.center || placement.index == gap) return
        val reordered = preview.toMutableList()
        reordered.add(placement.index, reordered.removeAt(gap))
        gap = placement.index
        preview = if (reordered == rows) rows else reordered
    }

    private val byKey = rows.associateBy { it.gridKey }
    private val membership = series.flatMap { s -> s.books.map { it to s } }.toMap()
    val anchors = mutableMapOf<Any, ShelfCoverAnchor>()
    private var viewport: LayoutCoordinates? = null
    private var size by mutableStateOf(IntSize.Zero)
    var held by mutableStateOf<LiftedBook?>(null)
        private set

    var point by mutableStateOf(Offset.Zero)
        private set

    private var moved by mutableStateOf(false)
    private var edgeBlocked by mutableStateOf(false)
    var outside by mutableStateOf(false)
        private set

    var incoming by mutableStateOf<IncomingFolder?>(null)
        private set

    var carried by mutableStateOf<Long?>(null)
    val windowPoint
        get() = (held?.gridOrigin ?: Offset.Zero) + point

    val desktop
        get() = if (folder == null) this else folder.home()

    private fun localPoint(window: Offset): Offset? =
        viewport?.takeIf { it.isAttached }?.let { window - it.positionInWindow() }

    // The source keeps pointer capture even when the desktop or another folder is visible.
    val overFolder by derivedStateOf {
        val home = desktop
        if (
            held == null ||
                held?.row?.series != null ||
                held?.landing != null ||
                incoming != null ||
                home == null ||
                !(outside || folder == null && moved)
        )
            null
        else if (folder == null) candidate?.takeIf { it.series != null }
        else
            home
                .localPoint(windowPoint)
                ?.let { home.hit(it) }
                ?.takeIf {
                    it.series != null &&
                        (!outside || home.windowBounds(it.gridKey)?.contains(windowPoint) == true)
                }
    }

    fun openFolder(row: ShelfRow) {
        val series = row.series ?: return
        if (overFolder?.gridKey != row.gridKey || held?.landing != null) return
        if (series.id == folder?.source?.id) {
            outside = false
            edgeBlocked = true
        } else {
            incoming = IncomingFolder(series, desktop?.windowBounds(row.gridKey), windowPoint)
        }
    }

    val target by derivedStateOf {
        val active = held
        when {
            active == null || outside || incoming != null -> null
            active.landing != null -> active.landing?.target
            folder == null -> overFolder ?: armed
            moved -> hit(point)?.takeUnless { it.gridKey == active.book.id }
            else -> null
        }
    }

    fun windowBounds(key: Any) =
        anchors[key]?.coordinates?.takeIf { it.isAttached }?.boundsInWindow()

    private fun bounds(key: Any): Rect? {
        val host = viewport?.takeIf { it.isAttached } ?: return null
        val cover = anchors[key]?.coordinates?.takeIf { it.isAttached } ?: return null
        return host.localBoundingBoxOf(cover, clipBounds = false)
    }

    private fun hit(at: Offset): ShelfRow? {
        if (folder != null) return folder.hit(at, size)
        val grid = grid ?: return null
        val layout = grid.layoutInfo
        if (
            at.x !in 0f..layout.viewportSize.width.toFloat() ||
                at.y !in 0f..layout.viewportSize.height.toFloat()
        )
            return null
        val x = at.x - inset
        val y = at.y + layout.viewportStartOffset
        val item =
            layout.visibleItemsInfo.firstOrNull {
                x >= it.offset.x &&
                    x < it.offset.x + it.size.width &&
                    y >= it.offset.y &&
                    y < it.offset.y + it.size.height
            }
        return item?.let { byKey[it.key] }
    }

    private fun ShelfRow.group() = series ?: membership[book.id]

    fun release(destination: ShelfRow? = null, toShelf: Boolean = false, reorder: Boolean = false) {
        val active = held ?: return
        if (active.landing != null) return
        folder?.paging?.cancelSwipe()
        incoming = null
        val key = destination?.gridKey ?: active.row.gridKey
        outside = toShelf
        active.landing =
            if (toShelf) Landing(null, null, toShelf = true)
            else
                Landing(
                    destination,
                    if (folder != null) folder.destination(active, destination, size)
                    else bounds(key),
                    order = preview.takeIf { reorder && it != rows },
                )
        moved = false
    }

    fun finish(active: LiftedBook, drop: (Book, ShelfRow) -> Unit) {
        if (held !== active) return
        held = null
        preview = rows
        gap = -1
        candidate = null
        armed = null
        valid = false
        incoming = null
        outside = false
        active.landing?.target?.let { drop(active.book, it) }
    }

    private fun dropOnDesktop(active: LiftedBook) {
        val opened = incoming
        val over = overFolder
        val destination = opened?.series ?: over?.series
        if (destination == null) {
            if (folder == null) release(target, reorder = valid && candidate == null)
            else release(toShelf = true)
            return
        }
        if (destination.id == folder?.source?.id) {
            release()
            return
        }
        val index = opened?.index(windowPoint) ?: destination.books.size
        val bounds =
            if (opened != null) opened.slot else over?.let { desktop?.windowBounds(it.gridKey) }
        val change = VolumeMove(active.book.id, folder?.source, destination, index, opened != null)
        active.landing = Landing(null, bounds?.translate(-active.gridOrigin), transfer = change)
        moved = false
    }

    fun gestures(vibrate: () -> Unit) =
        Modifier.onGloballyPositioned {
                viewport = it
                size = it.size
            }
            .pointerInput(this) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val item = hit(down.position) ?: return@awaitEachGesture
                    val hold = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                    if (hold.id != down.id) return@awaitEachGesture
                    if (hit(hold.position)?.gridKey != item.gridKey) return@awaitEachGesture
                    if (
                        (item.group() != null && !(sortable && item.series != null)) || held != null
                    ) {
                        waitForUpOrCancellation(PointerEventPass.Initial)?.consume()
                        return@awaitEachGesture
                    }
                    val anchor = anchors[item.gridKey] ?: return@awaitEachGesture
                    val origin = bounds(item.gridKey) ?: return@awaitEachGesture
                    val gridOrigin = viewport?.positionInWindow() ?: return@awaitEachGesture
                    val active =
                        LiftedBook(
                            item,
                            origin,
                            anchor.width,
                            anchor.image,
                            hold.position,
                            gridOrigin,
                        )
                    held = active
                    if (sortable) gap = rows.indexOf(item)
                    point = hold.position
                    edgeBlocked = false
                    val edge = 21.dp.toPx()
                    vibrate()
                    try {
                        // Intercept only after a long press, before the card can treat up as a
                        // click.
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == hold.id } ?: break
                            if (change.isConsumed) break
                            if (incoming == null) event.changes.forEach { it.consume() }
                            else change.consume()
                            if (held !== active || active.landing != null) break
                            point = change.position
                            val distance = (point - hold.position).getDistance()
                            if (distance > viewConfiguration.touchSlop) moved = true
                            val opened = incoming
                            if (opened != null) {
                                if (opened.left(windowPoint, viewConfiguration.touchSlop)) {
                                    incoming = null
                                    edgeBlocked = true
                                    if (folder == null) aim(active)
                                }
                                if (!change.pressed) {
                                    dropOnDesktop(active)
                                    break
                                }
                                continue
                            }
                            if (folder == null && moved) aim(active)
                            if (folder != null) {
                                // Keep the desktop visible while crossing the previous panel.
                                if (folder.panel()?.contains(windowPoint) == false) outside = true
                                else if (
                                    outside &&
                                        distance <= viewConfiguration.touchSlop &&
                                        (overFolder?.series?.id ?: folder.source?.id) ==
                                            folder.source?.id
                                )
                                    outside = false
                                if (outside) {
                                    folder.paging.cancelSwipe()
                                    edgeBlocked = true
                                    if (!change.pressed) {
                                        dropOnDesktop(active)
                                        break
                                    }
                                    continue
                                }
                                // Suppress a pending edge turn until the holding finger moves back
                                // in.
                                if (event.changes.any { it.id != hold.id }) edgeBlocked = true
                                else if (point.x in edge..(size.width - edge)) edgeBlocked = false
                                if (folder.paging.track(event, change, viewConfiguration.touchSlop))
                                    moved = true
                            }
                            if (!change.pressed) {
                                if (folder == null) {
                                    dropOnDesktop(active)
                                    break
                                }
                                // The fingers may lift in either order, even mid-snap.
                                val over =
                                    if (moved)
                                        folder.hit(point, size, dropping = true)?.takeUnless {
                                            it.book.id == active.book.id
                                        }
                                    else target
                                release(over)
                                break
                            }
                        }
                    } finally {
                        if (held === active) release()
                    }
                }
            }

    // The page controls are outside the grid and receive their own pointer events.
    fun jumpToPage(page: Int) {
        val paging = folder?.paging ?: return
        if (outside || held?.landing != null) return
        edgeBlocked = true
        moved = true
        paging.turn(page)
    }

    fun pageDirection(edge: Float): Int =
        when {
            !moved ||
                edgeBlocked ||
                point.x < 0 ||
                point.x > size.width ||
                point.y < 0 ||
                point.y > size.height -> 0
            point.x < edge -> -1
            point.x > size.width - edge -> 1
            else -> 0
        }

    fun scrollDirection(edge: Float): Float {
        if (overFolder != null) return 0f
        if (incoming != null || held?.landing != null || (folder != null && !outside)) return 0f
        val home = desktop ?: return 0f
        val grid = home.grid ?: return 0f
        val at = home.localPoint(windowPoint) ?: return 0f
        val height = grid.layoutInfo.viewportSize.height
        return when {
            !moved || at.x !in 0f..grid.layoutInfo.viewportSize.width.toFloat() -> 0f
            at.y < edge && grid.canScrollBackward -> (at.y - edge) / edge
            at.y > height - edge && grid.canScrollForward -> (at.y - height + edge) / edge
            else -> 0f
        }.coerceIn(-1f, 1f)
    }

    suspend fun scrollEdge(edge: Float, step: Float) {
        val grid = desktop?.grid ?: return
        var last = withFrameNanos { it }
        while (moved) {
            val now = withFrameNanos { it }
            val direction = scrollDirection(edge)
            if (direction == 0f) break
            grid.scrollBy(direction * step * (now - last).coerceAtMost(40_000_000) / 1e9f)
            if (folder == null && moved && incoming == null) held?.let { aim(it) }
            last = now
        }
    }
}
