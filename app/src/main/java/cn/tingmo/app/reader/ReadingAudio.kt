package cn.tingmo.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Replaces the footer, so no control covers the last line or the page-turn touch targets. */
@Composable
internal fun ReadingAudioBar(
    title: String,
    detail: String,
    progress: Float,
    paused: Boolean,
    following: Boolean,
    paper: Color,
    ink: Color,
    accent: Color,
    hasPrevious: Boolean,
    hasNext: Boolean,
    step: (Int) -> Unit,
    player: Boolean,
    options: () -> Unit,
    toggle: () -> Unit,
    follow: () -> Unit,
    close: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().background(paper),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().height(2.dp).background(ink.copy(alpha = .10f))) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(progress.coerceIn(0f, 1f)).background(accent))
        }
        BoxWithConstraints(
            Modifier.widthIn(max = 520.dp)
                .fillMaxWidth()
                .padding(vertical = 8.dp, horizontal = 4.dp)
        ) {
            val stacked = maxWidth < 312.dp
            val compact = maxWidth < 344.dp
            @Composable
            fun RowScope.info() {
                Column(
                    Modifier.weight(1f)
                        .clip(small)
                        .semantics { stateDescription = detail }
                        .clickable(
                            onClickLabel = if (player) "打开播放器" else "朗读选项",
                            onClick = options,
                        )
                        .padding(start = if (compact) 6.dp else 12.dp)
                        .heightIn(min = 48.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        title,
                        color = ink,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                        lineHeight = 22.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (player)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "播放器",
                                color = accent,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                maxLines = 1,
                            )
                            Icon(
                                Icons.Rounded.ChevronRight,
                                null,
                                Modifier.size(15.dp),
                                tint = accent,
                            )
                        }
                    else
                        Text(
                            detail,
                            color = ink.copy(alpha = .72f),
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                }
            }
            @Composable
            fun transport() {
                val tint =
                    IconButtonDefaults.iconButtonColors(
                        contentColor = ink,
                        disabledContentColor = ink.copy(alpha = .26f),
                    )
                IconButton({ step(-1) }, enabled = hasPrevious, colors = tint) {
                    Icon(Icons.Rounded.SkipPrevious, "上一句", Modifier.size(27.dp))
                }
                Surface(
                    onClick = toggle,
                    shape = CircleShape,
                    color = accent,
                    contentColor = colors.onPrimary,
                    modifier = Modifier.size(56.dp).semantics { role = Role.Button },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                            if (paused) "继续朗读" else "暂停朗读",
                            Modifier.size(32.dp),
                        )
                    }
                }
                IconButton({ step(1) }, enabled = hasNext, colors = tint) {
                    Icon(Icons.Rounded.SkipNext, "下一句", Modifier.size(27.dp))
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    info()
                    if (!stacked) transport()
                    Row(
                        if (compact) Modifier else Modifier.weight(1f),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        IconButton(follow, Modifier.semantics { selected = following }) {
                            Icon(
                                if (following) Icons.Rounded.MyLocation
                                else Icons.Rounded.LocationSearching,
                                if (following) "关闭朗读跟随" else "回到朗读位置并跟随",
                                tint = if (following) accent else ink,
                            )
                        }
                        IconButton(close) { Icon(Icons.Rounded.Close, "停止朗读", tint = ink) }
                    }
                }
                if (stacked) Row(verticalAlignment = Alignment.CenterVertically) { transport() }
            }
        }
    }
}
