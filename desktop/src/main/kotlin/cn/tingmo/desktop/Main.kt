package cn.tingmo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.FileDialog
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun dataDirectory(): File {
    val home = File(System.getProperty("user.home"))
    val base =
        when {
            System.getProperty("os.name").startsWith("Windows", true) ->
                System.getenv("LOCALAPPDATA")?.let(::File) ?: File(home, "AppData/Local")
            System.getProperty("os.name").startsWith("Mac", true) ->
                File(home, "Library/Application Support")
            else ->
                System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }?.let(::File)
                    ?: File(home, ".local/share")
        }
    return File(base, "TingMoDesktop")
}

fun main(args: Array<String>) {
    // Optional isolated data directory and TXT path for repeatable local verification.
    val directory =
        args.firstOrNull { it.startsWith("--data-dir=") }?.substringAfter('=')?.let(::File)
            ?: dataDirectory()
    val initialFile =
        args.firstOrNull { it.startsWith("--import=") }?.substringAfter('=')?.let(::File)
    Library(directory).use { library ->
        application {
            var busy by remember { mutableStateOf(false) }
            Window(
                onCloseRequest = { if (!busy) exitApplication() },
                title = "听墨 · PC",
                state = rememberWindowState(width = 1100.dp, height = 760.dp),
            ) {
                DesktopTheme {
                    Workbench(library, initialFile, busy, { busy = it }) {
                        val dialog = FileDialog(window, "导入 TXT", FileDialog.LOAD)
                        try {
                            dialog.setFilenameFilter { _, name -> name.endsWith(".txt", true) }
                            dialog.isVisible = true
                            dialog.file?.let { File(dialog.directory, it) }
                        } finally {
                            dialog.dispose()
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DesktopTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colors =
            darkColors(
                primary = Color(0xFFB8D8C9),
                secondary = Color(0xFFE8C59A),
                background = Color(0xFF171B1C),
                surface = Color(0xFF202627),
            ),
        content = content,
    )
}

private data class OpenBook(val book: Book, val chapters: List<Chapter>, val passage: Passage)

@Composable
internal fun Workbench(
    library: Library,
    initialFile: File?,
    busy: Boolean,
    setBusy: (Boolean) -> Unit,
    chooseFile: () -> File?,
) {
    var books by remember { mutableStateOf(emptyList<Book>()) }
    var opened by remember { mutableStateOf<OpenBook?>(null) }
    var text by remember { mutableStateOf(TextFieldValue()) }
    var saved by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf("从 TXT 开始建立本地书库") }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun applyBook(result: OpenBook) {
        opened = result
        text = TextFieldValue(result.passage.body, TextRange(result.passage.offset))
        saved = result.passage.offset
    }
    fun load(id: Long): OpenBook {
        val book = library.books().first { it.id == id }
        val chapters = library.chapters(id)
        val reading = library.reading(id)
        val passage = library.passage(id, reading.chapter)
        library.markOpened(id)
        return OpenBook(book, chapters, passage)
    }
    fun run(label: String, block: suspend () -> Unit) {
        if (busy) return
        setBusy(true)
        error = false
        status = label
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                error = true
                status = e.message ?: "操作失败"
            } finally {
                setBusy(false)
            }
        }
    }
    fun open(book: Book) =
        run("正在打开…") {
            applyBook(withContext(Dispatchers.IO) { load(book.id) })
            status = "已打开 " + book.title
        }
    fun chapter(number: Int) {
        val current = opened ?: return
        if (current.passage.chapter.number == number) return
        run("正在打开章节…") {
            val result =
                withContext(Dispatchers.IO) {
                    current.copy(passage = library.openPassage(current.book.id, number))
                }
            applyBook(result)
            status = "已记录章节位置"
        }
    }
    fun importBook(file: File) =
        run("正在导入 " + file.name + "…") {
            val (list, result) =
                withContext(Dispatchers.IO) {
                    val id = library.importTxt(file)
                    library.books() to load(id)
                }
            books = list
            applyBook(result)
            status = "导入完成 · " + result.book.count + " 节"
        }
    LaunchedEffect(Unit) {
        if (initialFile != null) importBook(initialFile)
        else
            run("正在读取书库…") {
                val (list, result) =
                    withContext(Dispatchers.IO) {
                        val list = library.books()
                        val selected =
                            library.activeBook()?.let { id -> list.firstOrNull { it.id == id } }
                                ?: list.firstOrNull()
                        list to selected?.let { load(it.id) }
                    }
                books = list
                result?.let(::applyBook)
                status = if (list.isEmpty()) "导入一本 TXT 开始" else "本地书库 · " + list.size + " 本"
            }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colors.background) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("听墨", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Text("桌面工作台  /  本地书库", color = MaterialTheme.colors.primary, fontSize = 12.sp)
                }
                Button(enabled = !busy, onClick = { chooseFile()?.let(::importBook) }) {
                    Text("＋ 导入 TXT")
                }
            }
            Divider(color = Color(0xFF384141))
            Row(Modifier.weight(1f).fillMaxWidth()) {
                Column(
                    Modifier.width(240.dp)
                        .fillMaxHeight()
                        .background(MaterialTheme.colors.surface)
                        .padding(14.dp)
                ) {
                    Text("书库 · " + books.size, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(10.dp))
                    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                        items(books, key = { it.id }) { book ->
                            val selected = opened?.book?.id == book.id
                            Surface(
                                color =
                                    if (selected) Color(0xFF364B45)
                                    else MaterialTheme.colors.surface,
                                modifier =
                                    Modifier.fillMaxWidth().clickable(enabled = !busy) {
                                        open(book)
                                    },
                            ) {
                                Column(Modifier.padding(10.dp)) {
                                    Text(
                                        book.title,
                                        fontWeight =
                                            if (selected) FontWeight.SemiBold
                                            else FontWeight.Normal,
                                    )
                                    Text(
                                        book.count.toString() + " 节 · " + book.format,
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colors.primary,
                                    )
                                }
                            }
                        }
                    }
                    Divider(color = Color(0xFF384141))
                    Spacer(Modifier.height(12.dp))
                    Text("目录", fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(Modifier.weight(1.7f).fillMaxWidth()) {
                        items(opened?.chapters.orEmpty(), key = { it.number }) { ch ->
                            val selected = opened?.passage?.chapter?.number == ch.number
                            Text(
                                ch.number.toString().padStart(2, '0') + "  " + ch.title,
                                color =
                                    if (selected) MaterialTheme.colors.primary
                                    else MaterialTheme.colors.onSurface,
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .background(
                                            if (selected) Color(0xFF364B45) else Color.Transparent
                                        )
                                        .clickable(enabled = !busy) { chapter(ch.number) }
                                        .padding(9.dp),
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
                val current = opened
                if (current == null) {
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("还没有打开书籍", fontSize = 22.sp)
                            Spacer(Modifier.height(10.dp))
                            Text("导入 TXT 后，即可浏览章节并保存阅读位置。", color = Color(0xFFB4BDBA))
                        }
                    }
                } else {
                    Column(Modifier.weight(1f).fillMaxHeight().padding(24.dp)) {
                        Text(
                            current.book.title,
                            color = MaterialTheme.colors.primary,
                            fontSize = 13.sp,
                        )
                        Text(
                            current.passage.chapter.title,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(12.dp))
                        TextField(
                            value = text,
                            onValueChange = { changed ->
                                if (changed.text == text.text) text = changed
                            },
                            readOnly = true,
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            textStyle =
                                LocalTextStyle.current.copy(fontSize = 17.sp, lineHeight = 30.sp),
                            colors =
                                TextFieldDefaults.textFieldColors(
                                    backgroundColor = MaterialTheme.colors.surface
                                ),
                        )
                        Spacer(Modifier.height(14.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "已保存位置：" + saved + " / " + text.text.length,
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(
                                enabled = !busy && current.passage.chapter.number > 1,
                                onClick = { chapter(current.passage.chapter.number - 1) },
                            ) {
                                Text("上一节")
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                enabled =
                                    !busy && current.passage.chapter.number < current.chapters.size,
                                onClick = { chapter(current.passage.chapter.number + 1) },
                            ) {
                                Text("下一节")
                            }
                            Spacer(Modifier.width(12.dp))
                            Button(
                                enabled = !busy,
                                onClick = {
                                    val offset = text.selection.end
                                    run("正在保存…") {
                                        saved =
                                            withContext(Dispatchers.IO) {
                                                library
                                                    .saveReading(
                                                        current.book.id,
                                                        current.passage.chapter.number,
                                                        offset,
                                                    )
                                                    .offset
                                            }
                                        status = "已保存正文光标位置"
                                    }
                                },
                            ) {
                                Text("保存光标位置")
                            }
                        }
                    }
                }
            }
            Divider(color = Color(0xFF384141))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    status,
                    color = if (error) MaterialTheme.colors.error else Color(0xFFB4BDBA),
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f),
                )
                Text("本地数据 · 无网络请求", fontSize = 12.sp, color = Color(0xFFB4BDBA))
            }
        }
    }
}
