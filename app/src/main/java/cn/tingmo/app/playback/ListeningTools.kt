package cn.tingmo.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ListeningLog(vm: Reader, book: Long, close: () -> Unit) {
    var flags by remember(book) { mutableStateOf(false) }
    val change by vm.db.changes.collectAsStateWithLifecycle()
    val rows by
        key(book, flags) {
            produceState<List<ListeningPoint>?>(null, change) {
                value = vm.io { vm.db.listeningPoints(book, flags) }
            }
        }
    Modal("收听记录", close) {
        Chips(listOf("播放历史", "随听标错"), if (flags) 1 else 0) { flags = it == 1 }
        Hint(if (flags) "点台词进入修订，核对后点勾移除标记。" else "点一下回到跳转前的位置，保留最近 $HISTORY_LIMIT 条。")
        val points = rows
        if (points == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (points.isEmpty()) Hint(if (flags) "本书还没有标错的台词" else "本书还没有跳转记录")
        else
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(points) { p ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(
                            Modifier.weight(1f)
                                .clickable {
                                    close()
                                    if (flags) {
                                        vm.app.deck?.pause()
                                        vm.go(Screen.Chapter, book, p.chapter, p.line)
                                    } else vm.play(p.chapter, p.line, p.offset)
                                }
                                .padding(vertical = 12.dp)
                        ) {
                            Hint(p.title, limit = 1)
                            Hint(
                                "第 ${p.line} 句" + if (flags) "" else " · 句内 ${p.offset.clock()}",
                                tint = colors.primary,
                            )
                            Text(p.text, maxLines = 2)
                        }
                        if (flags)
                            Act(Icons.Rounded.Done, "移除标记") {
                                vm.run("移除标记") { vm.io { vm.db.flagCue(p.chapter, p.line, false) } }
                            }
                    }
                    HorizontalDivider(color = colors.outlineVariant)
                }
            }
    }
}

@Composable
internal fun JumpSetting(vm: Reader, forward: Boolean, seconds: Int, update: (Int) -> Unit) {
    val prefs = vm.app.getSharedPreferences("listen", 0)
    Heading(if (forward) "快进秒数" else "快退秒数", size = 15)
    WrappedChips(jumpChoices.map { it.toString() }, jumpChoices.indexOf(seconds)) {
        val selected = jumpChoices[it]
        prefs.edit { putInt(if (forward) "forwardSeconds" else "backSeconds", selected) }
        update(selected)
    }
}

@Composable
internal fun JumpButton(forward: Boolean, seconds: Int, click: () -> Unit) {
    IconButton(click) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                if (forward) Icons.Rounded.FastForward else Icons.Rounded.FastRewind,
                if (forward) "快进 $seconds 秒" else "快退 $seconds 秒",
                Modifier.size(22.dp),
            )
            val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            Text(
                "${seconds}s",
                fontSize = minOf(12f, 14f / scale).sp,
                lineHeight = (16f / scale).sp,
            )
        }
    }
}
