package cn.tingmo.app

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.util.lerp
import androidx.compose.ui.window.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal data class FolderRequest(
    val series: Series,
    val draft: Boolean,
    val origin: Rect? = null,
    val focus: Long? = null,
)

/** Keep the printed volume number and subtitle when editions add a second series name. */
internal fun volumeLabel(name: String, series: String): String {
    val title = series.trim()
    if (title.isEmpty()) return name
    val beforeNumber = volumeTitle(name)?.series
    fun compact(value: String) = value.filter { it.isLetterOrDigit() }.lowercase()
    val cut =
        when {
            beforeNumber != null &&
                name.startsWith(beforeNumber, ignoreCase = true) &&
                compact(title).isNotEmpty() &&
                compact(beforeNumber).endsWith(compact(title)) -> beforeNumber.length
            name.startsWith(title, ignoreCase = true) -> title.length
            else -> return name
        }
    return name.drop(cut).trimStart(' ', '_', '·', '　', '-', '：', ':').ifEmpty { name }
}

internal data class VolumeCaption(val text: String, val number: Int? = null)

private val numericVolume = Regex("""^([0-9]{1,3})(?:[\s_·.－-]+(.+))?$""")

internal fun volumeCaption(name: String, series: String): VolumeCaption {
    val text = volumeLabel(name, series)
    val match = numericVolume.matchEntire(text) ?: return VolumeCaption(text)
    val number = match.groupValues[1].toInt()
    val subtitle = match.groupValues[2].trim()
    return when {
        subtitle.isEmpty() -> VolumeCaption("第 $number 卷")
        text != name -> VolumeCaption(subtitle, number)
        else -> VolumeCaption(text)
    }
}

internal fun List<Long>.moveVolume(source: Long, target: Long): List<Long> {
    val from = indexOf(source)
    val to = indexOf(target)
    if (from == to || from < 0 || to < 0) return this
    return toMutableList().apply { add(to, removeAt(from)) }
}

@Composable
internal fun SeriesFolder(
    vm: Reader,
    request: FolderRequest,
    saved: Series,
    books: Map<Long, Book>,
    selected: Set<Long>?,
    choose: (Long) -> Unit,
    close: () -> Unit,
    details: () -> Unit,
    revealBook: suspend (Long) -> Rect?,
    home: () -> ShelfDrag?,
    transfer: (VolumeMove, () -> Unit) -> Unit,
) {
    val draft = request.draft
    val series = if (draft) request.series else saved
    var order by remember(series.books) { mutableStateOf(series.books) }
    var title by remember { mutableStateOf(series.title) }
    var closing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val visible = remember { Animatable(if (request.focus == null) 0f else 1f) }
    val peek = remember { Animatable(0f) }
    var returning by remember { mutableStateOf<ShelfDrag?>(null) }
    var holding by remember { mutableStateOf(false) }
    val canEdit = !vm.working && vm.busy.isBlank() && selected == null && !closing

    fun move(source: Long, target: Long) {
        if (!canEdit) return
        val next = order.moveVolume(source, target)
        if (next == order) return
        val previous = order
        order = next
        if (!draft)
            vm.run("保存卷序") {
                try {
                    vm.io { vm.db.reorderVolumes(series.copy(books = previous), next) }
                } catch (failure: Exception) {
                    order = previous
                    error = failure.userMessage()
                    throw failure
                }
            }
    }
    fun dismiss() {
        if (!holding && vm.busy.isEmpty()) closing = true
    }
    LaunchedEffect(closing) {
        if (closing) {
            visible.animateTo(0f, tween(185, easing = FastOutLinearInEasing))
            close()
        } else visible.animateTo(1f, tween(265, easing = FastOutSlowInEasing))
    }
    Dialog(
        onDismissRequest = ::dismiss,
        properties =
            DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(window) {
            window?.setDimAmount(0f)
            window?.setWindowAnimations(0)
            onDispose {}
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(
                Modifier.matchParentSize()
                    .drawBehind {
                        drawRect(Color.Black.copy(.43f * visible.value * (1f - .76f * peek.value)))
                    }
                    .clickable(
                        remember { MutableInteractionSource() },
                        indication = null,
                        onClick = ::dismiss,
                    )
                    .clearAndSetSemantics {}
            )
            BoxWithConstraints(
                Modifier.fillMaxSize().safeDrawingPadding().imePadding(),
                contentAlignment = Alignment.Center,
            ) {
                val scale = LocalDensity.current.fontScale
                val width = minOf(490.dp, maxWidth - 32.dp)
                val columns = if (width < 270.dp || (scale > 1.3f && width < 360.dp)) 2 else 3
                val minHeight = (120 + 44 * (scale - 1)).dp
                val available =
                    (maxHeight - 32.dp - (if (draft) 182.dp else 126.dp)).coerceAtLeast(84.dp)
                val rowCount = (available / minHeight).toInt().coerceIn(1, 3)
                val rows = minOf(rowCount, ((order.size + columns - 1) / columns).coerceAtLeast(1))
                val cellHeight = minOf((154 + 30 * (scale - 1)).dp, available / rows)
                val capacity = rows * columns
                val pages = ((order.size + capacity - 1) / capacity).coerceAtLeast(1)
                val pager =
                    rememberPagerState(
                        initialPage =
                            (request.focus?.let { order.indexOf(it) } ?: 0).coerceAtLeast(0) /
                                capacity,
                        pageCount = { pages },
                    )
                val scope = rememberCoroutineScope()
                val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                val paging = remember(pager, rtl) { FolderPaging(pager, scope, rtl) }
                var frame by remember { mutableStateOf<Rect?>(null) }
                // Changes to listening / reading progress replace the Book objects. Only a
                // change of membership, geometry or editability should interrupt a held pointer.
                val ready = canEdit && order.all(books::containsKey)
                val current =
                    remember(paging, columns, rows, order, ready, draft) {
                        if (!ready) null
                        else {
                            val slots = order.map { ShelfRow(books.getValue(it)) }
                            ShelfDrag(
                                folder =
                                    FolderSlots(
                                        paging,
                                        columns,
                                        rows,
                                        slots,
                                        series.takeUnless { draft },
                                        home,
                                    ) {
                                        if (draft) null else frame
                                    }
                            )
                        }
                    }
                // Keep the original gesture alive as the database refreshes the folder contents.
                val drag = returning ?: current
                SideEffect { holding = drag?.held != null }
                val outside = drag?.outside == true
                LaunchedEffect(outside) { peek.animateTo(if (outside) 1f else 0f, tween(155)) }
                Box(
                    Modifier.width(width).testTag("series-panel").onGloballyPositioned {
                        frame = it.boundsInWindow()
                    }
                ) {
                    Surface(
                        Modifier.fillMaxWidth()
                            .graphicsLayer {
                                val p = visible.value
                                val origin = request.origin
                                val panel = frame
                                if (origin != null && panel != null) {
                                    translationX = (origin.center.x - panel.center.x) * (1f - p)
                                    translationY = (origin.center.y - panel.center.y) * (1f - p)
                                    scaleX =
                                        lerp((origin.width / size.width).coerceIn(.08f, 1f), 1f, p)
                                    scaleY =
                                        lerp(
                                            (origin.height / size.height).coerceIn(.08f, 1f),
                                            1f,
                                            p,
                                        )
                                } else {
                                    scaleX = .84f + .16f * p
                                    scaleY = scaleX
                                }
                                alpha = (p * 1.8f).coerceIn(0f, 1f) * (1f - peek.value)
                            }
                            .drawWithContent {
                                // Draw the retreat without moving the touch boundary under the
                                // finger.
                                scale(1f - .32f * peek.value) {
                                    this@drawWithContent.drawContent()
                                }
                            },
                        shape = RoundedCornerShape(32.dp),
                        color = colors.surface,
                        shadowElevation = 12.dp,
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp)
                        ) {
                            Row(
                                Modifier.padding(start = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (draft)
                                    OutlinedTextField(
                                        title,
                                        {
                                            title = it.take(80)
                                            error = ""
                                        },
                                        Modifier.weight(1f),
                                        label = { Text("系列名") },
                                        singleLine = true,
                                        shape = small,
                                    )
                                else {
                                    Column(Modifier.weight(1f)) {
                                        Heading(series.title, size = 21, limit = 1)
                                        Hint(
                                            if (selected == null) "${order.size} 卷"
                                            else "已选 ${order.count { it in selected }} 卷"
                                        )
                                    }
                                    if (selected == null)
                                        Act(Icons.Rounded.Tune, "系列详情") { if (!holding) details() }
                                }
                                Act(Icons.Rounded.Close, "关闭系列", click = ::dismiss)
                            }
                            Spacer(Modifier.height(10.dp))
                            FolderPages(
                                pager,
                                drag,
                                series.title,
                                columns,
                                rows,
                                cellHeight,
                                order,
                                books,
                                selected,
                                canEdit,
                                move = ::move,
                                open = { id ->
                                    when {
                                        holding -> Unit
                                        selected != null -> choose(id)
                                        !draft -> {
                                            close()
                                            vm.go(Screen.Book, id)
                                        }
                                    }
                                },
                                draft = draft,
                            )
                            if (error.isNotEmpty())
                                Hint(error, Modifier.padding(horizontal = 10.dp), colors.error)
                            if (draft) {
                                Row(
                                    Modifier.fillMaxWidth()
                                        .padding(start = 8.dp, end = 4.dp, top = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Hint("长按拖动调整卷序", Modifier.weight(1f))
                                    MainButton("保存系列", enabled = canEdit && title.isNotBlank()) {
                                        vm.run("整理系列") {
                                            try {
                                                vm.io {
                                                    vm.db.saveSeries(
                                                        series.copy(title = title, books = order)
                                                    )
                                                }
                                                closing = true
                                            } catch (failure: Exception) {
                                                error = failure.userMessage()
                                                throw failure
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (
                    drag != null &&
                        outside &&
                        returning == null &&
                        drag.incoming == null &&
                        drag.overFolder == null &&
                        drag.held?.landing == null
                ) {
                    Surface(shape = CircleShape, color = colors.primary, shadowElevation = 6.dp) {
                        Row(
                            Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.LibraryAdd, null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("松手移回书架", fontWeight = FontWeight.Medium)
                        }
                    }
                }
                if (drag != null) {
                    ShelfDragOverlay(drag, books, transfer) { book, over ->
                        move(book.id, over.book.id)
                    }
                    val lifted = drag.held
                    if (lifted?.landing?.toShelf == true) {
                        LaunchedEffect(lifted) {
                            returning = drag
                            try {
                                vm.io { vm.db.moveToShelf(series, lifted.book.id) }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (failure: Exception) {
                                returning = null
                                drag.finish(lifted) { _, _ -> }
                                error = failure.userMessage()
                                return@LaunchedEffect
                            }
                            try {
                                launch { visible.animateTo(0f, tween(210)) }
                                lifted.shelfBounds = revealBook(lifted.book.id)
                                lifted.settle.animateTo(
                                    1f,
                                    tween(260, easing = FastOutSlowInEasing),
                                )
                            } finally {
                                close()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun FolderPages(
    pager: PagerState,
    drag: ShelfDrag?,
    seriesTitle: String,
    columns: Int,
    rows: Int,
    cellHeight: Dp,
    order: List<Long>,
    books: Map<Long, Book>,
    selected: Set<Long>?,
    canEdit: Boolean,
    move: (Long, Long) -> Unit,
    open: (Long) -> Unit,
    draft: Boolean,
    incoming: IncomingFolder? = null,
    incomingId: Long? = null,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val from = incomingId ?: drag?.held?.book?.id
    val to = drag?.target?.book?.id
    val preview =
        remember(order, from, to) {
            if (from != null && to != null) order.moveVolume(from, to) else order
        }
    Box(
        Modifier.fillMaxWidth()
            .height(cellHeight * rows)
            .testTag(if (incoming == null) "folder-pages" else "incoming-pages")
            .onGloballyPositioned { incoming?.grid = it.boundsInWindow() }
            .then(
                drag?.gestures { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
                    ?: Modifier
            )
    ) {
        HorizontalPager(
            state = pager,
            modifier = Modifier.fillMaxSize(),
            userScrollEnabled = incoming != null || from == null,
        ) { page ->
            val base = page * columns * rows
            val volumes = preview.drop(base).take(columns * rows)
            LazyVerticalGrid(
                GridCells.Fixed(columns),
                Modifier.fillMaxSize(),
                userScrollEnabled = false,
            ) {
                itemsIndexed(volumes, key = { _, id -> id }) { i, id ->
                    val b = books[id] ?: return@itemsIndexed
                    val held = from == id
                    val index = base + i
                    val checked = selected?.contains(id)
                    BoxWithConstraints(
                        Modifier.animateItem(
                                fadeInSpec = null,
                                fadeOutSpec = null,
                                placementSpec = spring(.8f, 480f),
                            )
                            .fillMaxWidth()
                            .height(cellHeight)
                            .clip(regular)
                            .background(
                                if (held || checked == true) colors.primaryContainer
                                else Color.Transparent
                            )
                            .then(if (draft || held) Modifier else Modifier.clickable { open(id) })
                            .semantics {
                                if (checked != null) toggleableState = ToggleableState(checked)
                                if (canEdit && from == null)
                                    customActions = buildList {
                                        if (index > 0)
                                            add(
                                                CustomAccessibilityAction("前移一卷") {
                                                    move(id, order[index - 1])
                                                    true
                                                }
                                            )
                                        if (index + 1 < order.size)
                                            add(
                                                CustomAccessibilityAction("后移一卷") {
                                                    move(id, order[index + 1])
                                                    true
                                                }
                                            )
                                    }
                            }
                    ) {
                        val caption =
                            remember(b.name, seriesTitle) { volumeCaption(b.name, seriesTitle) }
                        // Large Android font scales are nonlinear. Reserve two actual line heights.
                        val label = with(LocalDensity.current) { 19.sp.toDp() * 2 + 4.dp }
                        val width =
                            minOf(
                                    76f,
                                    maxWidth.value - 14,
                                    (maxHeight - label - 23.dp).value / 1.38f,
                                )
                                .toInt()
                                .coerceAtLeast(22)
                        if (held) {
                            Box(
                                Modifier.align(Alignment.TopCenter)
                                    .padding(top = 5.dp)
                                    .size(width.dp, (width * 1.38f).dp)
                                    .onGloballyPositioned { incoming?.slot = it.boundsInWindow() }
                                    .border(
                                        2.dp,
                                        colors.primary.copy(.68f),
                                        RoundedCornerShape(9.dp),
                                    )
                                    .testTag(
                                        if (incoming == null) "volume-slot" else "incoming-slot"
                                    )
                            )
                            return@BoxWithConstraints
                        }
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 5.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box {
                                Box(
                                    Modifier.shadow(
                                        3.dp,
                                        RoundedCornerShape(5.dp, 11.dp, 11.dp, 5.dp),
                                    )
                                ) {
                                    ShelfCover(drag, ShelfRow(b), width)
                                }
                                if (caption.number != null)
                                    Text(
                                        caption.number.toString(),
                                        Modifier.align(Alignment.BottomEnd)
                                            .background(
                                                Color.Black.copy(.65f),
                                                RoundedCornerShape(
                                                    topStart = 8.dp,
                                                    bottomEnd = 8.dp,
                                                ),
                                            )
                                            .padding(horizontal = 6.dp, vertical = 1.dp),
                                        fontSize = 11.sp,
                                        lineHeight = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White,
                                    )
                            }
                            Spacer(Modifier.height(7.dp))
                            ShelfLabel(caption.text)
                        }
                        if (checked != null) BookCheck(ToggleableState(checked), "选择本卷")
                    }
                }
            }
        }
    }
    if (pager.pageCount > 1)
        PageDots(pager, pager.pageCount) { page ->
            if (drag?.held == null) scope.launch { pager.animateScrollToPage(page) }
            else drag.jumpToPage(page)
        }
}

@Composable
private fun PageDots(pager: PagerState, pages: Int, jump: (Int) -> Unit) {
    val page = pager.currentPage
    Row(
        Modifier.fillMaxWidth().height(32.dp).semantics {
            stateDescription = "第 ${page + 1} 页，共 $pages 页"
        },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (pages <= 9)
            repeat(pages) { n ->
                Box(
                    Modifier.size(26.dp).clip(CircleShape).clickable(
                        onClickLabel = "转到第 ${n+1} 页"
                    ) {
                        jump(n)
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(if (n == page) 15.dp else 6.dp, 6.dp)
                            .background(
                                if (n == page) colors.primary else colors.outlineVariant,
                                CircleShape,
                            )
                    )
                }
            }
        else {
            Act(Icons.Rounded.ChevronLeft, "上一页", page > 0) { jump(page - 1) }
            Hint("${page + 1} / $pages")
            Act(Icons.Rounded.ChevronRight, "下一页", page + 1 < pages) { jump(page + 1) }
        }
    }
}
