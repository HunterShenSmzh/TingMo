package cn.tingmo.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal fun journalTime(ms: Long): String {
    val seconds = ms / 1000
    return when {
        seconds >= 3600 -> "${seconds/3600} 小时 ${seconds/60%60} 分"
        seconds >= 60 -> "${seconds/60} 分 ${seconds%60} 秒"
        ms in 1..999 -> "不足 1 秒"
        else -> "$seconds 秒"
    }
}

@Composable
internal fun JournalFilter(books: List<Book>, book: Long, choose: (Long) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val chosen = books.firstOrNull { it.id == book }
    val label = remember(chosen?.name) {
        chosen?.name?.let { name ->
            volumeTitle(name)?.let { "${it.number}卷 · ${it.series}" } ?: name
        } ?: "全部书籍"
    }
    if (book > 0 && chosen == null) LaunchedEffect(book) { choose(0) }
    OutlinedButton(
        { open = true },
        Modifier.widthIn(max = 205.dp),
        contentPadding = PaddingValues(horizontal = 10.dp),
    ) {
        Text(
            label,
            Modifier.weight(1f, fill = false),
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
        Icon(Icons.Rounded.ArrowDropDown, "筛选书籍", Modifier.size(20.dp))
    }
    if (open)
        Dialog(
            onDismissRequest = { open = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                Modifier.padding(20.dp)
                    .widthIn(max = 580.dp)
                    .fillMaxWidth()
                    .heightIn(max = 540.dp)
                    .imePadding(),
                shape = regular,
            ) {
                var query by rememberSaveable { mutableStateOf("") }
                Column(Modifier.padding(16.dp)) {
                    OutlinedTextField(
                        query,
                        { query = it },
                        Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("搜索书名或作者") },
                    )
                    TextButton(
                        {
                            choose(0L)
                            open = false
                        },
                        Modifier.fillMaxWidth(),
                    ) {
                        Text("全部书籍")
                    }
                    LazyColumn {
                        items(
                            books.filter {
                                it.name.contains(query, true) || it.author.contains(query, true)
                            },
                            key = { it.id },
                        ) { row ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable {
                                        choose(row.id)
                                        open = false
                                    }
                                    .padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(row.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    if (row.author.isNotBlank()) Hint(row.author, limit = 1)
                                }
                                if (row.id == book)
                                    Icon(Icons.Rounded.Check, "已选中", tint = colors.primary)
                            }
                        }
                    }
                }
            }
        }
}
