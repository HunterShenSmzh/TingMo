package cn.tingmo.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.json.JSONArray

@Composable
internal fun FindBooks(vm: Reader) {
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val profiles by
        produceState<List<SourceProfile>?>(null, revision) {
            value = vm.io { vm.db.sourceProfiles() }
        }
    val enabled = remember(profiles) { profiles.orEmpty().filter { it.enabled }.map { it.rule } }
    val prefs = remember { vm.app.getSharedPreferences("book-search", 0) }
    var selected by remember { mutableStateOf(prefs.getStringSet("hosts", null)?.toSet()) }
    val sources =
        remember(enabled, selected) {
            val hosts = selected
            if (hosts == null) enabled.take(SEARCH_PARALLEL)
            else enabled.filter { it.origin in hosts }
        }
    val focus = LocalFocusManager.current
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val search = vm.bookSearch
    DisposableEffect(search) { onDispose { search.stop() } }
    LaunchedEffect(vm) {
        val secrets = vm.apiSecrets
        val message = vm.io { vm.sourceFeeds.refresh(secrets) }
        if (message.isNotEmpty()) vm.say(message)
    }
    var keyword by rememberSaveable { mutableStateOf("") }
    var history by remember {
        val json = JSONArray(prefs.getString("history", "[]") ?: "[]")
        mutableStateOf(List(json.length()) { json.getString(it) })
    }
    var manage by rememberSaveable { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var sectionPicker by remember { mutableStateOf<Boolean?>(null) }
    val sections = remember(sources) { sources.flatMap { it.sections } }
    var status by remember { mutableStateOf(false) }
    var matchedOnly by remember(search.keyword) { mutableStateOf(false) }
    var versions by remember { mutableStateOf<SourceGroup?>(null) }
    var open by remember { mutableStateOf<SourceChoice?>(null) }
    fun saveHistory(words: List<String>) {
        history = words
        prefs.edit().putString("history", JSONArray(words).toString()).apply()
    }
    fun submit(word: String) {
        if (word.isBlank()) return
        focus.clearFocus()
        keyword = word.trim()
        if (sources.isEmpty()) {
            if (enabled.isEmpty()) manage = true else picking = true
            return
        }
        matchedOnly = false
        search.search(keyword, sources)
        saveHistory((listOf(keyword) + history.filterNot { it == keyword }).take(12))
        scope.launch { list.scrollToItem(0) }
    }
    fun manager() {
        focus.clearFocus()
        search.stop()
        manage = true
    }
    LaunchedEffect(sources, profiles == null) {
        if (
            profiles != null &&
                search.progress.values.any { it.rule !in sources }
        ) {
            search.clear()
            versions = null
            open = null
            status = false
        }
    }
    Bar("找书") {
        TextButton(::manager) {
            Icon(Icons.Rounded.Tune, null, Modifier.size(19.dp))
            Spacer(Modifier.width(5.dp))
            Text("书源管理")
        }
    }
    if (profiles == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        list,
        contentPadding = pagePadding,
        verticalArrangement = gap,
    ) {
        if (enabled.isEmpty()) {
            item {
                Panel {
                    Surface(shape = small) {
                        Harbour(Modifier.fillMaxWidth().height(125.dp), wide = true)
                    }
                    Heading(if (profiles.isNullOrEmpty()) "添加第一个书源" else "书源已全部停用")
                    Hint("选择书源后，输入书名或作者即可同时搜索多个站点。预览目录和正文，再把喜欢的书加入书架。")
                    MainButton(
                        if (profiles.isNullOrEmpty()) "添加书源" else "管理书源",
                        Modifier.fillMaxWidth(),
                        icon = Icons.Rounded.Add,
                        click = ::manager,
                    )
                }
            }
        } else {
            item {
                Panel {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        OutlinedTextField(
                            keyword,
                            { keyword = it.take(100) },
                            Modifier.weight(1f),
                            placeholder = { Text("书名或作者") },
                            singleLine = true,
                            shape = small,
                            trailingIcon =
                                if (keyword.isBlank() && search.keyword.isBlank()) null
                                else
                                    ({
                                        Act(Icons.Rounded.Close, "清空搜索") {
                                            keyword = ""
                                            search.clear()
                                        }
                                    }),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { submit(keyword) }),
                        )
                        MainButton("搜索", Modifier.widthIn(min = 68.dp), keyword.isNotBlank()) {
                            submit(keyword)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable {
                                focus.clearFocus()
                                picking = true
                            }
                            .heightIn(min = 42.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.TravelExplore,
                            null,
                            Modifier.size(20.dp),
                            tint = colors.primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        val label =
                            when {
                                sources.isEmpty() -> "选择书源"
                                sources.size == 1 -> sources.single().name
                                sources.size == enabled.size -> "全部书源 · ${sources.size} 个"
                                else -> "已选 ${sources.size} / ${enabled.size} 个书源"
                            }
                        Heading(label, Modifier.weight(1f), 15, 1)
                        Icon(Icons.Rounded.ExpandMore, "选择书源", tint = colors.onSurfaceVariant)
                    }
                    if (sections.isNotEmpty()) {
                        HorizontalDivider()
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                        ) {
                            if (sections.any { !it.ranking })
                                TextButton({ sectionPicker = false }) {
                                    Icon(Icons.Rounded.GridView, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("分类浏览")
                                }
                            if (sections.any { it.ranking })
                                TextButton({ sectionPicker = true }) {
                                    Icon(Icons.Rounded.Leaderboard, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("排行榜")
                                }
                        }
                    }
                }
            }
            if (search.keyword.isEmpty()) {
                if (history.isNotEmpty()) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Heading("搜索历史", Modifier.weight(1f))
                            TextButton({ saveHistory(emptyList()) }) { Text("清空") }
                        }
                    }
                    items(history, key = { "word:$it" }) { word ->
                        Surface({ submit(word) }, shape = small, color = colors.surface) {
                            Row(
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 15.dp, vertical = 13.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Rounded.History,
                                    null,
                                    Modifier.size(20.dp),
                                    tint = colors.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(12.dp))
                                Heading(word, Modifier.weight(1f), 15, 1)
                                Icon(
                                    Icons.Rounded.NorthWest,
                                    null,
                                    Modifier.size(18.dp),
                                    tint = colors.primary,
                                )
                            }
                        }
                    }
                } else
                    item {
                        Hint("仅向所选站点发送搜索词。结果按书名和作者归组，点开可选来源、预览目录。")
                    }
            } else {
                item { SearchSummary(search) { status = true } }
                if (
                    !search.isCategory &&
                        search.groups.isNotEmpty() &&
                        search.matched < search.groups.size
                )
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Hint("书名或作者匹配 ${search.matched} 本", Modifier.weight(1f))
                            FilterChip(
                                matchedOnly,
                                { matchedOnly = !matchedOnly },
                                label = { Text("只看匹配") },
                                enabled = search.matched > 0,
                            )
                        }
                    }
                if (search.atLimit) item { Hint("本次结果已达上限，请缩小书源范围或更换关键词。") }
                val results =
                    if (matchedOnly) search.groups.filter { search.matches(it.hit) }
                    else search.groups
                items(results, key = { "result:${it.key}" }) { group ->
                    SearchResult(group) {
                        if (group.choices.size == 1) open = group.choices.first()
                        else versions = group
                    }
                }
                if (search.groups.isEmpty() && search.running == 0)
                    item {
                        Panel {
                            Heading("没有获取到书籍")
                            Hint("可以换个关键词，或查看各站点的返回情况。")
                            OutlinedButton({ status = true }) { Text("查看书源状态") }
                        }
                    }
                if (
                    search.running == 0 &&
                        search.progress.values.any { it.more && it.error.isEmpty() }
                )
                    item {
                        OutlinedButton(
                            {
                                search.progress.values
                                    .filter { it.more && it.error.isEmpty() }
                                    .forEach { search.retry(it.rule.origin) }
                            },
                            Modifier.fillMaxWidth(),
                        ) {
                            Text("加载更多")
                        }
                    }
            }
        }
    }
    if (manage) SourceManager(vm, onSaved = { manage = false }) { manage = false }
    if (picking)
        PickSources(enabled, sources, { picking = false }) { ids ->
            if (ids != sources.map { it.origin }.toSet()) search.clear()
            selected = ids
            prefs.edit().putStringSet("hosts", ids).apply()
            picking = false
        }
    sectionPicker?.let { ranking ->
        SectionPicker(sources, ranking, { sectionPicker = null }) { rule, section ->
            sectionPicker = null
            focus.clearFocus()
            keyword = ""
            search.explore(rule, section)
            scope.launch { list.scrollToItem(0) }
        }
    }
    if (status)
        SearchStatus(
            vm,
            search,
            { hosts ->
                if (hosts.isNotEmpty()) {
                    selected = hosts
                    prefs.edit().putStringSet("hosts", hosts).apply()
                }
                status = false
            },
        ) {
            status = false
        }
    versions?.let { group ->
        Modal("选择来源", { versions = null }) {
            Heading(group.hit.title)
            Hint(group.hit.author)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 410.dp)) {
                items(group.choices, key = { it.hit.resultKey(it.rule.origin) }) { choice ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { open = choice }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Heading(choice.rule.name, size = 16)
                            Hint(choice.rule.summary, limit = 2)
                        }
                        Icon(Icons.Rounded.ChevronRight, "选择此来源")
                    }
                }
            }
        }
    }
    open?.let { choice ->
        SourceBrowse(vm, choice.rule, choice.hit, fromFind = true) { open = null }
    }
}

@Composable
private fun SearchResult(group: SourceGroup, click: () -> Unit) {
    Surface(click, shape = regular, color = colors.surface) {
        Row(
            Modifier.fillMaxWidth().padding(15.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BookJacket(group.hit.title, 52)
            Column(
                Modifier.weight(1f).padding(horizontal = 13.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Heading(group.hit.title, size = 17)
                if (group.hit.author.isNotBlank()) Hint(group.hit.author, limit = 1)
                val count = group.choices.distinctBy { it.rule.origin }.size
                Hint(
                    when {
                        count > 1 -> "$count 个书源"
                        group.choices.size > 1 -> "${group.choices.size} 个版本"
                        else ->
                            group.choices.first().rule.run {
                                name + if (searchOnly) " · 仅搜索" else ""
                            }
                    },
                    tint = colors.primary,
                    limit = 1,
                )
            }
            Icon(
                Icons.Rounded.ChevronRight,
                if (group.choices.all { it.rule.searchOnly }) "查看书目信息" else "查看目录",
                tint = colors.onSurfaceVariant,
            )
        }
    }
}
