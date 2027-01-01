package cn.tingmo.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkshopScreen(vm: Reader) {
    val book = vm.data.book!!
    val work by vm.app.active.collectAsStateWithLifecycle()
    var view by rememberSaveable(book.id) { mutableIntStateOf(0) }
    var audit by rememberSaveable(book.id) { mutableStateOf(false) }
    fun back() {
        when {
            audit -> audit = false
            view != 0 -> view = 0
            else -> vm.back()
        }
    }
    Bar(if (audit) "录音质检" else "制作有声书", ::back) {
        ThemeButton(vm)
        Act(Icons.Rounded.PendingActions, "制作队列") { vm.showJobs = true }
    }
    androidx.activity.compose.BackHandler(view != 0 || audit) { back() }
    val screens = rememberSaveableStateHolder()
    val version by vm.db.changes.collectAsStateWithLifecycle()
    val chapters = vm.data.chapters.filter { it.chars > 0 }
    if (audit) {
        RecordingCheck(vm, book, chapters, work != null, version)
        return
    }
    var filter by rememberSaveable(book.id) { mutableStateOf(ProofFilter.OPEN) }
    var query by rememberSaveable(book.id) { mutableStateOf("") }
    var page by rememberSaveable(book.id) { mutableIntStateOf(0) }
    val running = work != null
    var failure by remember { mutableStateOf("") }
    val proof by
        produceState<ProofList?>(null, book.id, version, running, filter, query, page) {
            if (running) {
                value = null
                return@produceState
            }
            value = null
            failure = ""
            try {
                if (query.isNotEmpty()) delay(220)
                value = vm.io { vm.db.proofList(book.id, filter, query, page) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.userMessage()
                value = null
            }
        }
    Column(Modifier.padding(horizontal = 20.dp)) {
        Heading(book.name, size = 17, limit = 2)
        val tabs =
            if (LocalDensity.current.fontScale > 1.15f) listOf("制作", "校对", "重配", "音效")
            else listOf("制作", "校对台本", "按句重配", "音效")
        PrimaryTabRow(
            selectedTabIndex = view,
            containerColor = androidx.compose.ui.graphics.Color.Transparent,
        ) {
            tabs.forEachIndexed { index, label ->
                Tab(
                    selected = index == view,
                    selectedContentColor = colors.primary,
                    unselectedContentColor = colors.onSurfaceVariant,
                    onClick = {
                        if (
                            index == 1 &&
                                view != 1 &&
                                proof?.open == 0 &&
                                filter == ProofFilter.OPEN
                        ) {
                            filter = ProofFilter.ALL
                            page = 0
                        }
                        view = index
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(label, Modifier.padding(vertical = 10.dp))
                }
            }
        }
    }
    if (view == 3) {
        screens.SaveableStateProvider("tracks") {
            WorkshopTracks(vm, book, chapters) { view = 0 }
        }
        return
    }
    if (view == 2) {
        Column(Modifier.fillMaxSize()) { RetakeScreen(vm, book, version, running) }
        return
    }
    if (failure.isNotEmpty()) {
        Hint(failure, Modifier.padding(18.dp), colors.error)
        return
    }
    val summary = proof
    if (view == 0) {
        screens.SaveableStateProvider("make") {
            WorkshopProduction(vm, book, chapters, summary, work)
        }
        return
    }
    if (running) {
        Hint("正在制作，暂停后可以校对台本。", Modifier.padding(18.dp))
        return
    }
    val listState = rememberLazyListState()
    LaunchedEffect(filter, page, query) { listState.scrollToItem(0) }
    LazyColumn(
        state = listState,
        contentPadding = pagePadding,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            OutlinedButton({ audit = true }, Modifier.fillMaxWidth(), shape = small) {
                Icon(Icons.Rounded.GraphicEq, null)
                Spacer(Modifier.width(8.dp))
                Text("录音质检")
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                query,
                {
                    query = it.take(80)
                    page = 0
                },
                Modifier.fillMaxWidth(),
                singleLine = true,
                shape = small,
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                placeholder = { Text("搜索人物、台词或章名") },
                trailingIcon = {
                    if (query.isNotEmpty())
                        Act(Icons.Rounded.Close, "清空") {
                            query = ""
                            page = 0
                        }
                },
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ChipOptions(ProofFilter.entries.map { it.label }, filter.ordinal) {
                    filter = ProofFilter.entries[it]
                    page = 0
                }
            }
            if (summary != null) Hint("匹配 ${summary.matches} 句 · 全书 ${summary.total} 句")
        }
        if (summary == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else {
            if (filter == ProofFilter.PEOPLE && summary.collisions.isNotEmpty())
                item {
                    Panel {
                        Heading("疑似重复人物", size = 16)
                        summary.collisions.take(8).forEach { Hint(it) }
                        TextButton({ vm.go(Screen.Cast, book.id) }) { Text("核对角色与别名") }
                    }
                }
            if (summary.rows.isEmpty())
                item {
                    Hint(if (summary.total == 0) "完成分析后，这里会列出全书台词。" else "此筛选下没有更多台词。")
                }
            items(summary.rows, key = { it.key() }) { row ->
                fun edit() {
                    vm.go(Screen.Chapter, book.id, row.place.chapter, row.place.line)
                }
                Panel {
                    Hint("第 ${row.no} 章 · 第 ${row.place.line} 句", tint = colors.secondary)
                    Heading(row.role, size = 16)
                    Text(row.text, Modifier.fillMaxWidth().clickable { edit() }, maxLines = 5)
                    if (row.reason.isNotBlank())
                        Hint(row.reason, tint = if (row.flagged) colors.error else colors.primary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(::edit) { Text("修订") }
                        TextButton(
                            {
                                vm.run("保存校对") { vm.io { vm.db.acceptProof(row, !row.checked) } }
                            },
                            enabled = !vm.working,
                        ) {
                            Text(if (row.checked) "撤销核对" else if (row.flagged) "解除标错" else "确认无误")
                        }
                    }
                }
            }
            if (page > 0 || summary.matches > PROOF_PAGE)
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ page-- }, enabled = page > 0) { Text("上一页") }
                        Hint("第 ${page+1} 页", Modifier.weight(1f))
                        TextButton(
                            { page++ },
                            enabled = (page + 1) * PROOF_PAGE < summary.matches,
                        ) {
                            Text("下一页")
                        }
                    }
                }
        }
    }
}
