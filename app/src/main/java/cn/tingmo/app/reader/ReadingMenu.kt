package cn.tingmo.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.*
import kotlin.math.roundToInt

@Composable
internal fun BoxScope.ReadingMenu(actions: ReadingActions, phase: ReadingPoint) =
    with(actions) {
        AnimatedVisibility(
            session.menu,
            Modifier.align(Alignment.TopCenter),
            enter = slideInVertically(tween(180)) { -it },
            exit = slideOutVertically(tween(160)) { -it },
        ) {
            Surface(
                Modifier.fillMaxWidth(),
                color = colors.surface,
                shape = RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp),
                shadowElevation = 2.dp,
            ) {
                Row(
                    Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Act(Icons.AutoMirrored.Rounded.ArrowBack, "返回书籍", click = vm::back)
                    Column(Modifier.weight(1f)) {
                        Heading(book.name, size = 16, limit = 1)
                        Hint(chapter.title, limit = 1)
                    }
                    if (session.history.isNotEmpty())
                        Act(Icons.Rounded.History, "跳回原处") {
                            val prior = session.history.removeLast()
                            jump(prior.first, prior.second)
                        }
                    Act(Icons.Rounded.Search, "全文搜索") { session.panel = "search" }
                    Act(Icons.Rounded.BookmarkAdd, "添加书签") { bookmark() }
                    Act(Icons.Rounded.Tune, "阅读设置") { session.panel = "controls" }
                }
            }
        }
        AnimatedVisibility(
            session.menu,
            Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(tween(200)) { it },
            exit = slideOutVertically(tween(175)) { it },
        ) {
            Surface(
                Modifier.fillMaxWidth(),
                color = colors.surface,
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                shadowElevation = 4.dp,
            ) {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 12.dp)) {
                    var slider by remember { mutableStateOf<Float?>(null) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val priorVolume =
                            chapter.no == 1 && data.series?.neighbor(book.id, -1) != null
                        val nextVolume =
                            chapter.no == book.count && data.series?.neighbor(book.id, 1) != null
                        TextButton({ adjacent(-1) }, enabled = chapter.no > 1 || priorVolume) {
                            Text(if (priorVolume) "上一卷" else "上一章")
                        }
                        Column(
                            Modifier.weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Hint(
                                "第 ${(slider?.roundToInt()?:phase.index)+1} / ${phase.count} 页  ·  跳转",
                                Modifier.clickable { session.panel = "progress" }
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                                colors.primary,
                                1,
                            )
                            InkSlider(
                                slider ?: phase.index.toFloat(),
                                { slider = it },
                                enabled = phase.count > 1,
                                valueRange = 0f..(phase.count - 1).coerceAtLeast(1).toFloat(),
                                onValueChangeFinished = {
                                    slider?.let { surface?.page(it.roundToInt()) }
                                    slider = null
                                    session.follow = false
                                },
                            )
                        }
                        TextButton(
                            { adjacent(1) },
                            enabled = chapter.no < book.count || nextVolume,
                        ) {
                            Text(if (nextVolume) "下一卷" else "下一章")
                        }
                    }
                    HorizontalDivider(color = colors.outlineVariant)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        MenuItem(Icons.AutoMirrored.Rounded.List, "目录") { session.panel = "toc" }
                        MenuItem(Icons.Rounded.TextFields, "排版") { session.panel = "style" }
                        MenuItem(
                            if (prefs.isNight) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                            if (prefs.isNight) "日间" else "夜间",
                        ) {
                            prefs.toggleNight()
                        }
                        MenuItem(
                            if (session.auto) Icons.Rounded.Pause else Icons.Rounded.Timer,
                            if (session.auto) "停止翻页" else "自动翻页",
                        ) {
                            session.panel = "auto"
                        }
                        MenuItem(Icons.Rounded.Headphones, "朗读") { session.panel = "listen" }
                        MenuItem(Icons.Rounded.GraphicEq, "台本") {
                            vm.go(Screen.Chapter, book.id, chapter.id)
                        }
                    }
                }
            }
        }
        if (session.auto && !session.menu) {
            FilledTonalIconButton(
                { session.auto = false },
                Modifier.align(Alignment.BottomEnd).padding(12.dp),
            ) {
                Icon(Icons.Rounded.Pause, "停止自动翻页")
            }
        }
    }

@Composable
private fun RowScope.MenuItem(icon: ImageVector, title: String, click: () -> Unit) {
    Column(
        Modifier.weight(1f).clip(small).clickable(onClick = click).padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(24.dp), tint = colors.primary)
        Spacer(Modifier.height(4.dp))
        Text(
            title, fontSize = 13.sp, lineHeight = 16.sp, letterSpacing = 0.sp,
            maxLines = 2, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}
