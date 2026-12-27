package cn.tingmo.app

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.delay

/** A different series can be previewed while the original grid still owns the pointer. */
internal class IncomingFolder(val series: Series, val origin: Rect?, private val openedAt: Offset) {
    var panel: Rect? = null
    var grid by mutableStateOf<Rect?>(null)
    var slot: Rect? = null
    var pager by mutableStateOf<PagerState?>(null)
    var columns by mutableIntStateOf(3)
    var rows by mutableIntStateOf(3)
    var rtl = false
    private var entered = false

    fun left(at: Offset, slop: Float): Boolean {
        val rect = panel ?: return false
        if (rect.contains(at)) {
            entered = true
            return false
        }
        // A shelf icon can be above/below the panel. Allow the finger to travel in first.
        return entered || (rect.contains(openedAt) && (at - openedAt).getDistance() > slop)
    }

    fun index(at: Offset): Int {
        val box = grid ?: return series.books.size
        val col = ((at.x - box.left) * columns / box.width).toInt().coerceIn(0, columns - 1)
        val row = ((at.y - box.top) * rows / box.height).toInt().coerceIn(0, rows - 1)
        val page = pager?.currentPage ?: 0
        return (page * rows * columns + row * columns + (if (rtl) columns - 1 - col else col))
            .coerceAtMost(series.books.size)
    }

    fun edge(at: Offset, width: Float): Int {
        val rect = grid ?: return 0
        if (!rect.contains(at)) return 0
        val direction =
            when {
                at.x < rect.left + width -> -1
                at.x > rect.right - width -> 1
                else -> 0
            }
        return if (rtl) -direction else direction
    }
}

@Composable
internal fun BoxScope.TransferPreview(drag: ShelfDrag, books: Map<Long, Book>) {
    val over = drag.overFolder
    val home = drag.desktop
    val held = drag.held ?: return
    val haptic = LocalHapticFeedback.current
    if (drag.outside && home != null) {
        DisposableEffect(held, home) {
            home.carried = held.book.id
            onDispose { home.carried = null }
        }
    }
    if (over != null) {
        LaunchedEffect(held, over.gridKey) {
            haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
            delay(450)
            if (drag.overFolder?.gridKey == over.gridKey) {
                drag.openFolder(over)
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            }
        }
        if (drag.outside) {
            val bounds = home?.windowBounds(over.gridKey)
            if (bounds != null) {
                var origin by remember { mutableStateOf(Offset.Zero) }
                Box(
                    Modifier.matchParentSize().onGloballyPositioned {
                        origin = it.positionInWindow()
                    }
                ) {
                    val density = LocalDensity.current
                    Box(
                        Modifier.offset { (bounds.topLeft - origin).round() }
                            .size(
                                with(density) { bounds.width.toDp() },
                                with(density) { bounds.height.toDp() },
                            )
                            .border(3.dp, colors.primary, RoundedCornerShape(16.dp))
                            .testTag("folder-hover")
                    )
                }
            }
        }
    }
    val target = drag.incoming ?: return
    key(target) {
        val series = target.series
        val reveal = remember { Animatable(0f) }
        LaunchedEffect(target) { reveal.animateTo(1f, tween(185)) }
        BoxWithConstraints(Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
            Box(
                Modifier.matchParentSize().drawWithContent {
                    drawRect(Color.Black.copy(alpha = .38f * reveal.value))
                }
            )
            val scale = LocalDensity.current.fontScale
            val width = minOf(490.dp, maxWidth - 32.dp)
            val columns = if (width < 270.dp || (scale > 1.3f && width < 360.dp)) 2 else 3
            val available = (maxHeight - 158.dp).coerceAtLeast(84.dp)
            val rowCount = (available / (120 + 44 * (scale - 1)).dp).toInt().coerceIn(1, 3)
            val count = series.books.size + 1
            val rows = minOf(rowCount, (count + columns - 1) / columns)
            val cellHeight = minOf((154 + 30 * (scale - 1)).dp, available / rows)
            val capacity = rows * columns
            val pager = rememberPagerState(pageCount = { (count + capacity - 1) / capacity })
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            SideEffect {
                target.pager = pager
                target.columns = columns
                target.rows = rows
                target.rtl = rtl
            }
            val edge = with(LocalDensity.current) { 21.dp.toPx() }
            val direction by
                remember(target, edge) { derivedStateOf { target.edge(drag.windowPoint, edge) } }
            if (direction != 0 && held.landing == null) {
                LaunchedEffect(direction) {
                    delay(530)
                    val page = pager.currentPage + direction
                    if (page in 0 until pager.pageCount && !pager.isScrollInProgress)
                        pager.animateScrollToPage(page, animationSpec = tween(175))
                }
            }
            val index by remember(target) { derivedStateOf { target.index(drag.windowPoint) } }
            val position = held.landing?.transfer?.index ?: index
            val order =
                remember(position) {
                    series.books.toMutableList().apply { add(position, held.book.id) }
                }
            LaunchedEffect(position) {
                haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
            }
            Surface(
                Modifier.width(width)
                    .testTag("incoming-panel")
                    .onGloballyPositioned { target.panel = it.boundsInWindow() }
                    .drawWithContent {
                        val p = reveal.value
                        val offset =
                            target.origin?.let { it.center - (target.panel?.center ?: it.center) }
                                ?: Offset.Zero
                        withTransform({
                            translate(offset.x * (1f - p), offset.y * (1f - p))
                            scale(.44f + .56f * p, .44f + .56f * p, center)
                        }) {
                            this@drawWithContent.drawContent()
                        }
                    },
                shape = RoundedCornerShape(32.dp),
                color = colors.surface,
                shadowElevation = 12.dp,
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp)) {
                    Column(Modifier.padding(start = 8.dp)) {
                        Heading(series.title, size = 21, limit = 1)
                        Hint("松手放到第 ${position+1} 位", tint = colors.primary)
                    }
                    Spacer(Modifier.height(10.dp))
                    FolderPages(
                        pager,
                        null,
                        series.title,
                        columns,
                        rows,
                        cellHeight,
                        order,
                        books,
                        null,
                        false,
                        { _, _ -> },
                        {},
                        draft = true,
                        incoming = target,
                        incomingId = held.book.id,
                    )
                }
            }
        }
    }
}
