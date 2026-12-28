package cn.tingmo.app

import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*

@Composable
internal fun FolderCover(drag: ShelfDrag?, row: ShelfRow, books: Map<Long, Book>, width: Int) {
    val series = checkNotNull(row.series)
    val visible = series.books.filterNot { it == drag?.carried }
    val key = row.gridKey
    val anchor = remember(drag, key, width) { ShelfCoverAnchor(width) }
    DisposableEffect(anchor) {
        drag?.anchors?.set(key, anchor)
        onDispose { if (drag?.anchors?.get(key) === anchor) drag.anchors.remove(key) }
    }
    val shape = RoundedCornerShape((width * .2f).dp)
    val mini = (width * .375f).toInt().coerceAtLeast(1)
    val tint = colors.primary
    Column(
        Modifier.size(width.dp, (width * 1.38f).dp)
            .onGloballyPositioned { anchor.coordinates = it }
            .shadow(3.dp, shape)
            .background(colors.surfaceContainer)
            .background(Brush.linearGradient(listOf(tint.copy(.14f), tint.copy(.035f))))
            .border(1.dp, tint.copy(.14f), shape)
            .clearAndSetSemantics {},
        verticalArrangement = Arrangement.spacedBy((width * .085f).dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        repeat(2) { line ->
            Row(horizontalArrangement = Arrangement.spacedBy((width * .065f).dp)) {
                repeat(2) { col ->
                    val b = visible.getOrNull(line * 2 + col)?.let(books::get)
                    if (b != null) Cover(b, mini)
                    else
                        Spacer(
                            Modifier.size(mini.dp, (mini * 1.38f).dp)
                                .background(colors.onSurface.copy(.055f), RoundedCornerShape(18))
                        )
                }
            }
        }
    }
}

// Keep the identifying number visible when the shared series title fills both lines.
@Composable
internal fun BoxScope.VolumeBadge(number: Int) {
    Text(
        number.toString(),
        Modifier.align(Alignment.BottomEnd)
            .background(Color.Black.copy(.72f), RoundedCornerShape(topStart = 8.dp, bottomEnd = 8.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Bold,
        color = Color.White,
    )
}

@Composable
internal fun ShelfLabel(name: String, folder: Boolean = false, fullName: String = name) {
    Text(
        name,
        Modifier.fillMaxWidth().then(
            if (fullName != name) Modifier.clearAndSetSemantics { text = AnnotatedString(fullName) }
            else Modifier
        ),
        textAlign = TextAlign.Center,
        fontWeight = if (folder) FontWeight.Bold else FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 19.sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun BoxScope.BookCheck(
    state: ToggleableState,
    label: String,
    click: (() -> Unit)? = null,
) {
    Box(
        Modifier.align(Alignment.TopEnd)
            .size(40.dp)
            .then(
                if (click != null) Modifier.clickable(onClickLabel = label, onClick = click)
                else Modifier
            ),
        contentAlignment = Alignment.Center,
    ) {
        val checked = state != ToggleableState.Off
        Box(
            Modifier.size(24.dp)
                .background(if (checked) colors.primary else colors.surface, CircleShape)
                .border(2.dp, if (checked) colors.surface else colors.outline, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (checked)
                Icon(
                    if (state == ToggleableState.On) Icons.Rounded.Check else Icons.Rounded.Remove,
                    null,
                    tint = colors.onPrimary,
                    modifier = Modifier.size(18.dp),
                )
        }
    }
}

@Composable
internal fun ShelfIcon(
    row: ShelfRow,
    books: Map<Long, Book>,
    drag: ShelfDrag?,
    covers: Int,
    pinned: Boolean,
    selectedCount: Int?,
    toggle: () -> Unit,
    open: () -> Unit,
) {
    val s = row.series
    val b = row.book
    val state =
        when (selectedCount) {
            null -> null
            0 -> ToggleableState.Off
            s?.books?.size ?: 1 -> ToggleableState.On
            else -> ToggleableState.Indeterminate
        }
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .clip(regular)
            .background(
                if (selectedCount != null && selectedCount > 0) colors.primaryContainer
                else Color.Transparent
            )
            .semantics { if (state != null) toggleableState = state }
            .clickable(onClick = open)
    ) {
        val w = minOf((maxWidth.value - 14).toInt().coerceAtLeast(1), listOf(58, 78, 110)[covers])
        Column(
            Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val caption = remember(b.name, s?.title) {
                if (s != null) VolumeCaption(s.title) else shelfCaption(b.name)
            }
            if (s != null) FolderCover(drag, row, books, w)
            else
                Box(Modifier.shadow(3.dp, RoundedCornerShape(5.dp, 11.dp, 11.dp, 5.dp))) {
                    ShelfCover(drag, row, w)
                    caption.number?.let { VolumeBadge(it) }
                }
            Spacer(Modifier.height(10.dp))
            ShelfLabel(caption.text, s != null, s?.title ?: b.name)
            val detail =
                when {
                    s != null -> "系列 · ${s.books.size} 卷"
                    b.ready > 0 -> "已缓存 ${b.ready} 章"
                    else -> b.author.ifBlank { "${b.count} 章" }
                }
            Hint(
                detail,
                limit = 1,
                tint = if (s != null) colors.primary else colors.onSurfaceVariant,
            )
        }
        if (state != null) BookCheck(state, "整套选择", if (s == null) null else toggle)
        else if (pinned)
            Icon(
                Icons.Rounded.PushPin,
                "已置顶",
                Modifier.align(Alignment.TopEnd)
                    .padding(3.dp)
                    .background(colors.primary, CircleShape)
                    .padding(4.dp)
                    .size(13.dp),
                tint = colors.onPrimary,
            )
    }
}

@Composable
internal fun ShelfSelectionBar(
    modifier: Modifier,
    visible: Boolean,
    selected: Set<Long>,
    books: List<Book>,
    index: ShelfIndex,
    working: Boolean,
    close: () -> Unit,
    select: (Set<Long>) -> Unit,
    merge: () -> Unit,
    groups: () -> Unit,
    pin: (Boolean) -> Unit,
    remove: (Int) -> Unit,
) {
    AnimatedVisibility(
        visible,
        modifier,
        enter = slideInVertically { it } + fadeIn(),
        exit = slideOutVertically { it } + fadeOut(),
    ) {
        val ids = remember(books) { books.map { it.id }.toSet() }
        val everything = ids.isNotEmpty() && selected.containsAll(ids)
        val ready = selected.isNotEmpty() && !working
        val pinned = index.pinned.containsAll(selected)
        var more by remember { mutableStateOf(false) }
        Surface(
            Modifier.fillMaxWidth().padding(8.dp),
            shape = regular,
            shadowElevation = 8.dp,
            color = colors.surface,
        ) {
            FlowRow(
                Modifier.padding(horizontal = 4.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Act(Icons.Rounded.Close, "退出多选", click = close)
                    Heading("已选 ${selected.size} 本", size = 15)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        { select(if (everything) selected - ids else selected + ids) },
                        enabled = ids.isNotEmpty(),
                    ) {
                        Text(if (everything) "取消全选" else "全选当前")
                    }
                    FilledTonalButton(
                        merge,
                        enabled = ready && selected.size >= 2 && index.loaded,
                        contentPadding = PaddingValues(horizontal = 12.dp),
                    ) {
                        Text("合为系列")
                    }
                    Box {
                        Act(Icons.Rounded.MoreVert, "更多批量操作", ready) { more = true }
                        DropdownMenu(more, { more = false }) {
                            DropdownMenuItem(
                                { Text("分组") },
                                {
                                    more = false
                                    groups()
                                },
                            )
                            DropdownMenuItem(
                                { Text(if (pinned) "取消置顶" else "置顶") },
                                {
                                    more = false
                                    pin(!pinned)
                                },
                            )
                            DropdownMenuItem(
                                { Text("清空音频") },
                                {
                                    more = false
                                    remove(1)
                                },
                            )
                            DropdownMenuItem(
                                { Text("删除", color = colors.error) },
                                {
                                    more = false
                                    remove(2)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
