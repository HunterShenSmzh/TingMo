package cn.tingmo.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.*
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.delay

// Seed the first frame when a preview becomes an open folder. Reuse the existing artwork cache's
// bitmaps without extending their lifetime. The database still supplies subsequent updates.
internal class ShelfImages :
    android.util.LruCache<Long, java.lang.ref.WeakReference<android.graphics.Bitmap>>(32)

internal val LocalShelfImages = staticCompositionLocalOf<ShelfImages?> { null }

/**
 * Share the bitmap and measured cover position with the floating book, even for a list row picked
 * up by its title. The overlay outlives an item recycled during edge scrolling.
 */
@Composable
internal fun ShelfCover(drag: ShelfDrag?, row: ShelfRow, width: Int) {
    val cache = LocalShelfImages.current
    val image = rememberCoverImage(row.book, cache?.get(row.book.id)?.get())
    if (cache != null && image != null)
        SideEffect {
            cache.put(row.book.id, java.lang.ref.WeakReference(image))
        }
    if (drag == null) {
        Cover(row.book, width, image)
        return
    }
    val key = row.gridKey
    val anchor = remember(drag, key, width) { ShelfCoverAnchor(width) }
    DisposableEffect(anchor) {
        drag.anchors[key] = anchor
        onDispose { if (drag.anchors[key] === anchor) drag.anchors.remove(key) }
    }
    SideEffect { anchor.image = image }
    val over = drag.folder == null && drag.target?.gridKey == key
    val turn = animateFloatAsState(if (over) -7f else 0f, spring(.68f, 520f), label = "接住封面")
    Box(Modifier.onGloballyPositioned { anchor.coordinates = it }) {
        Box(Modifier.graphicsLayer { rotationZ = turn.value }) { Cover(row.book, width, image) }
    }
}

@Composable
internal fun ShelfDropCard(
    drag: ShelfDrag?,
    row: ShelfRow,
    arriving: Boolean = false,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val held = drag?.held
    val source = row.gridKey == held?.row?.gridKey
    val over = drag?.target?.gridKey == row.gridKey
    val emphasis = animateFloatAsState(if (over) 1f else 0f, spring(.64f, 610f), label = "合并落点")
    val ink = colors.primary
    Box(
        modifier.graphicsLayer {
            val zoom = 1f + .032f * emphasis.value
            scaleX = zoom
            scaleY = zoom
            alpha = if (arriving) 0f else 1f
        }
    ) {
        Box(Modifier.graphicsLayer { alpha = if (source) 0f else 1f }) { content() }
        if (source && drag?.inserting == true) {
            Box(
                Modifier.matchParentSize()
                    .padding(3.dp)
                    .background(ink.copy(alpha = .07f), regular)
                    .border(1.dp, ink.copy(alpha = .52f), regular)
            )
        }
        val amount = emphasis.value
        if (amount > .01f) {
            val opacity = amount.coerceIn(0f, 1f)
            Box(
                Modifier.matchParentSize()
                    .background(ink.copy(alpha = .09f * opacity), regular)
                    .border(2.dp, ink.copy(alpha = opacity), regular)
            )
            Box(
                Modifier.align(Alignment.BottomEnd)
                    .offset(3.dp, 3.dp)
                    .graphicsLayer {
                        scaleX = amount
                        scaleY = amount
                        alpha = opacity
                    }
                    .size(28.dp)
                    .background(ink, CircleShape)
                    .border(2.dp, colors.surface, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.Add,
                    null,
                    tint = colors.onPrimary,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
    }
}

@Composable
internal fun BoxScope.ShelfDragOverlay(
    drag: ShelfDrag,
    books: Map<Long, Book>,
    transfer: (VolumeMove, () -> Unit) -> Unit,
    reorder: (List<ShelfRow>) -> Unit = {},
    drop: (Book, ShelfRow) -> Unit,
) {
    val held = drag.held ?: return
    val density = LocalDensity.current
    val edge = with(density) { 54.dp.toPx() }
    val scrolling by remember(drag, edge) { derivedStateOf { drag.scrollDirection(edge) != 0f } }
    if (scrolling)
        LaunchedEffect(drag, density) {
            if (drag.outside) delay(280)
            with(density) { drag.scrollEdge(edge, 620.dp.toPx()) }
        }
    val paging = drag.folder?.paging
    val pager = paging?.pager
    if (paging != null) {
        val turn by
            remember(drag, density) {
                derivedStateOf { drag.pageDirection(with(density) { 21.dp.toPx() }) }
            }
        if (turn != 0)
            LaunchedEffect(drag, turn) {
                // One edge entry turns exactly one page. The finger must leave and re-enter.
                delay(530)
                if (!paging.changing && turn == drag.pageDirection(with(density) { 21.dp.toPx() }))
                    paging.turn(paging.destination + turn)
            }
    }
    val haptic = LocalHapticFeedback.current
    val target = drag.target
    val landing = held.landing
    val outside = drag.outside
    val onDrop by rememberUpdatedState(drop)
    val onTransfer by rememberUpdatedState(transfer)
    val onReorder by rememberUpdatedState(reorder)
    val candidate = drag.candidate
    if (candidate != null && candidate.series == null && landing == null) {
        LaunchedEffect(held, candidate.gridKey) {
            delay(450)
            drag.arm(candidate)
        }
    }
    BackHandler { drag.release() }
    LaunchedEffect(held, target?.gridKey, outside) {
        if ((target != null || outside) && landing == null)
            haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
    }
    LaunchedEffect(held, landing) {
        if (landing == null) held.pickup.animateTo(1f, tween(175, easing = FastOutSlowInEasing))
        else if (!landing.toShelf) {
            held.settle.animateTo(
                1f,
                tween(if (landing.target == null) 190 else 210, easing = FastOutSlowInEasing),
            )
            if (landing.transfer != null) onTransfer(landing.transfer) { drag.finish(held, onDrop) }
            else {
                landing.order?.let(onReorder)
                drag.finish(held, onDrop)
            }
        }
    }
    val hover =
        animateFloatAsState(
            if (target == null || pager != null) 0f else 1f,
            spring(.72f, 500f),
            label = "准备合并",
        )
    val isFolder = held.row.series != null
    val shape =
        if (isFolder) RoundedCornerShape((held.width * .2f).dp)
        else RoundedCornerShape(5.dp, 11.dp, 11.dp, 5.dp)
    TransferPreview(drag, books)
    var overlayOrigin by remember { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(
        Modifier.matchParentSize().onGloballyPositioned {
            overlayOrigin = it.positionInWindow()
        }
    ) {
        val screen = constraints
        Box(
            Modifier.align(AbsoluteAlignment.TopLeft)
                .graphicsLayer {
                    val rise = held.pickup.value
                    val end = held.settle.value
                    val ready = hover.value
                    val origin = held.origin.center
                    val width = size.width
                    val height = size.height
                    val zoom = lerp(1f, maxOf(1.12f, 74.dp.toPx() / width) - .1f * ready, rise)
                    val halfWidth = minOf(width * zoom / 2 + 6.dp.toPx(), screen.maxWidth * .5f)
                    val halfHeight = minOf(height * zoom / 2 + 6.dp.toPx(), screen.maxHeight * .5f)
                    // The finger delta is never spring-smoothed. Only the initial lift and landing
                    // ease.
                    // The folder's floating cover lives above its rounded clip, in the full dialog.
                    val offset = if (pager == null) Offset.Zero else held.gridOrigin - overlayOrigin
                    val finger = drag.point + offset
                    val restingOffset = (origin - held.touch) * (1f - rise)
                    val x =
                        (finger.x + restingOffset.x - width * .22f * ready).coerceIn(
                            halfWidth,
                            screen.maxWidth - halfWidth,
                        )
                    val y =
                        (finger.y + restingOffset.y - (height * zoom * .5f + 12.dp.toPx()) * rise)
                            .coerceIn(
                                halfHeight,
                                screen.maxHeight - halfHeight,
                            )
                    val destination =
                        if (landing?.toShelf == true) held.shelfBounds?.translate(-overlayOrigin)
                        else landing?.bounds?.translate(offset)
                    val combining =
                        (landing?.target != null && pager == null) ||
                            landing?.transfer?.opened == false
                    val stop = destination?.center ?: Offset(x, y)
                    translationX = lerp(x, stop.x, end) - width * .5f
                    translationY = lerp(y, stop.y, end) - height * .5f
                    val finalScale =
                        when {
                            destination == null -> .75f
                            combining -> destination.width / width * .8f
                            else -> destination.width / width
                        }
                    scaleX = lerp(zoom, finalScale, end)
                    scaleY = scaleX
                    val lift = rise * (1f - end)
                    rotationZ = (4f + ready * 6f) * lift
                    shadowElevation = 17.dp.toPx() * lift
                    this.shape = shape
                    clip = true
                    alpha = if (combining || destination == null) (1f - end * end) else 1f
                }
                .clearAndSetSemantics { testTag = "shelf-lift" }
                .drawWithContent {
                    drawContent()
                    if (isFolder) return@drawWithContent
                    drawRect(
                        Brush.horizontalGradient(
                            0f to Color.Black.copy(.18f),
                            .055f to Color.White.copy(.14f),
                            .09f to Color.Black.copy(.12f),
                            .15f to Color.Transparent,
                            .95f to Color.Transparent,
                            1f to Color.Black.copy(.12f),
                        )
                    )
                }
        ) {
            if (isFolder) FolderCover(null, held.row, books, held.width)
            else {
                Cover(held.book, held.width, held.image)
                val number = remember(held.book.name) { volumeTitle(held.book.name)?.number }
                if (number != null) VolumeBadge(number)
            }
        }
    }
}
