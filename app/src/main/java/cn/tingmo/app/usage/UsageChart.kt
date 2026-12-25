package cn.tingmo.app

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun Legend(label: String, tint: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Spacer(Modifier.size(9.dp).clip(RoundedCornerShape(3.dp)).background(tint))
        Hint(label)
    }
}

/** Both plots share horizontal positions, never a scale. Each bar has a full-height tap area. */
@Composable
internal fun UsageChart(
    bars: List<JournalBucket>,
    fees: Boolean,
    first: Color,
    second: Color,
    selection: Int,
    choose: (Int) -> Unit,
) {
    val peak =
        bars.indices.maxByOrNull { if (fees) bars[it].cost else bars[it].sum.toDouble() } ?: return
    val max = if (fees) bars[peak].cost else bars[peak].sum.toDouble()
    val line = colors.outlineVariant
    val ink = colors.onSurfaceVariant
    val active = colors.onSurface
    val count = bars.size
    val pick by rememberUpdatedState(choose)
    val dates = bars.any { it.short.length > 2 }
    val last = bars.lastIndex
    Column {
        val mark = selection.takeIf { it in bars.indices } ?: peak
        val value =
            if (fees) bars[mark].cost.yuan() else journalTime(bars[mark].sum).replace(" ", "")
        Text(
            value,
            Modifier.layout { measurable, constraints ->
                    val label = measurable.measure(constraints.copy(minWidth = 0))
                    val x =
                        (constraints.maxWidth * ((mark + .5f) / count) - label.width / 2f).toInt()
                    layout(constraints.maxWidth, label.height) {
                        label.placeRelative(x.coerceIn(0, constraints.maxWidth - label.width), 0)
                    }
                }
                .clip(RoundedCornerShape(5.dp))
                .clickable(onClickLabel = if (selection < 0) "选中最高柱" else "取消选中") {
                    choose(if (selection < 0) mark else -1)
                }
                .background(colors.primaryContainer)
                .padding(horizontal = 5.dp, vertical = 1.dp),
            color = colors.onPrimaryContainer,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            letterSpacing = 0.sp,
            maxLines = 1,
        )
        Spacer(Modifier.height(3.dp))
        Row(
            Modifier.fillMaxWidth()
                .height(78.dp)
                .drawBehind {
                    for (i in 0..2) {
                        val y = (size.height - 1f) * i / 2
                        drawLine(
                            if (i == 2) line else line.copy(alpha = .55f),
                            Offset(0f, y),
                            Offset(size.width, y),
                            1.dp.toPx(),
                        )
                    }
                }
                .pointerInput(count) {
                    fun at(x: Float) = ((x / size.width) * count).toInt().coerceIn(0, last)
                    detectHorizontalDragGestures(onDragStart = { pick(at(it.x)) }) { change, _ ->
                        change.consume()
                        pick(at(change.position.x))
                    }
                }
        ) {
            bars.forEachIndexed { i, bar ->
                val a = if (fees) bar.speech else bar.reading.toDouble()
                val b = if (fees) bar.llm else bar.listening.toDouble()
                val sum = a + b
                val info =
                    if (fees) "语音服务 ${a.yuan()}，语言模型 ${b.yuan()}"
                    else "阅读 ${journalTime(bar.reading)}，听书 ${journalTime(bar.listening)}"
                val focused = selection == i
                val opacity = if (selection < 0 || focused) 1f else .34f
                Box(
                    Modifier.weight(1f)
                        .fillMaxHeight()
                        .clickable { choose(if (focused) -1 else i) }
                        .semantics {
                            contentDescription = "${bar.label}，$info"
                            selected = focused
                        },
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    if (focused)
                        Spacer(
                            Modifier.fillMaxSize()
                                .background(active.copy(.055f), RoundedCornerShape(6.dp))
                        )
                    if (sum > 0 && max > 0) {
                        Column(
                            Modifier.widthIn(max = 26.dp)
                                .fillMaxWidth(if (count > 14) .7f else .8f)
                                .fillMaxHeight((sum / max).toFloat())
                                .clip(RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp))
                        ) {
                            if (b > 0)
                                Spacer(
                                    Modifier.fillMaxWidth()
                                        .weight((b / sum).toFloat().coerceAtLeast(.000001f))
                                        .background(second.copy(alpha = opacity))
                                )
                            if (a > 0)
                                Spacer(
                                    Modifier.fillMaxWidth()
                                        .weight((a / sum).toFloat().coerceAtLeast(.000001f))
                                        .background(first.copy(alpha = opacity))
                                )
                        }
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            bars.forEachIndexed { i, bar ->
                if (!dates || bar.short.isNotBlank()) {
                    val label =
                        if (dates) Modifier
                        else Modifier.weight(1f).wrapContentWidth(unbounded = true)
                    Text(
                        bar.short,
                        label,
                        color = if (selection == i) active else ink,
                        fontSize = 11.sp,
                        letterSpacing = 0.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
