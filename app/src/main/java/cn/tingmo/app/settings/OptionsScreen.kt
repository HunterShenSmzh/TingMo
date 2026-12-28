package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*

@Composable
internal fun LevelSetting(vm: Reader) {
    val prefs = vm.app.getSharedPreferences("listen", 0)
    var align by remember { mutableStateOf(prefs.getBoolean("align", true)) }
    Toggle("响度对齐", align) { enabled ->
        align = enabled
        vm.app.deck?.align(enabled) ?: prefs.edit().putBoolean("align", enabled).apply()
    }
}

@Composable
internal fun Sections(
    labels: List<String>,
    current: Int,
    compact: Boolean = false,
    pick: (Int) -> Unit,
) {
    Row(
        Modifier.padding(horizontal = if (compact) 0.dp else 16.dp, vertical = 4.dp)
            .fillMaxWidth()
            .clip(regular)
            .background(colors.surfaceContainer)
            .padding(4.dp)
    ) {
        labels.forEachIndexed { i, label ->
            val selected = i == current
            val weight = if (compact && label.length > 10) 1.4f else 1f
            Box(
                Modifier.weight(weight)
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (selected) colors.surface else Color.Transparent)
                    .selectable(selected, role = Role.Tab) { pick(i) }
                    .heightIn(min = 42.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    color = if (selected) colors.primary else colors.onSurfaceVariant,
                    fontSize = if (compact) 13.sp else 14.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
fun Settings(vm: Reader) {
    val cfg = vm.draft
    val hasChanges = cfg != vm.options
    var lab by remember { mutableStateOf(false) }
    if (lab) VoiceLab(vm) { lab = false }
    var template by rememberSaveable { mutableStateOf(false) }
    var prices by rememberSaveable { mutableStateOf(false) }
    if (prices)
        PricesDialog(cfg.prices, { prices = false }) {
            vm.draft = cfg.copy(prices = it)
            prices = false
        }
    val url = LocalUriHandler.current
    Bar("设置", if (vm.fromBook) vm::back else null) {
        ThemeButton(vm)
        if (hasChanges) TextButton({ vm.draft = vm.options }) { Text("撤销") }
        TextButton(
            onClick = { vm.save() },
            modifier = Modifier.semantics { if (hasChanges) stateDescription = "有未保存的更改" },
            enabled = vm.busy.isEmpty(),
            colors = if (hasChanges) ButtonDefaults.buttonColors() else ButtonDefaults.textButtonColors(),
        ) { Text("保存") }
    }
    if (template)
        TemplateDialog(cfg, { template = false }) { value ->
            vm.draft = cfg.copy(template = value)
            template = false
        }
    var section by rememberSaveable(vm.fromCast) { mutableIntStateOf(if (vm.fromCast) 1 else 0) }
    LaunchedEffect(vm.fromBook, vm.fromCast) {
        if (vm.fromCast) section = 1
        else if (vm.fromBook && (!cfg.llmReady || !cfg.speechReady)) section = 0
    }
    Sections(listOf("服务", "选声", "制作", "台本", "本机"), section) { section = it }
    key(section) {
        var opened by rememberSaveable { mutableStateOf<ServicePart?>(null) }
        val list = rememberLazyListState()
        LaunchedEffect(opened) { opened?.let { list.scrollToItem(it.ordinal + 1) } }
        LazyColumn(state = list, contentPadding = pagePadding, verticalArrangement = gap) {
            when (section) {
                0 ->
                    serviceSettings(
                        vm,
                        cfg,
                        url,
                        opened = opened,
                        show = { opened = if (it == opened) null else it },
                        openPrices = { prices = true },
                        openLab = { lab = true },
                        openTemplate = { template = true },
                    )
                1 -> voiceSettings(vm, cfg)
                2 -> productionSettings(vm, cfg)
                3 -> scriptSettings(vm, cfg)
                4 -> deviceSettings(vm)
            }
        }
    }
}

@Composable
private fun ManualVoiceBooks(vm: Reader, close: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val books =
        vm.data.books.filter {
            it.name.contains(query.trim(), true) || it.author.contains(query.trim(), true)
        }
    Modal("选择要配音的书", close) {
        OutlinedTextField(
            query,
            { query = it },
            Modifier.fillMaxWidth(),
            label = { Text("书名或作者") },
            singleLine = true,
        )
        if (books.isEmpty()) Hint("没有匹配的书籍")
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 390.dp)) {
            items(books, key = { it.id }) { book ->
                Row(
                    Modifier.fillMaxWidth()
                        .clickable {
                            close()
                            vm.go(Screen.Cast, book.id)
                        }
                        .padding(vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Cover(book, 36)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Heading(book.name, size = 16, limit = 2)
                        if (book.author.isNotBlank()) Hint(book.author, limit = 1)
                    }
                }
            }
        }
    }
}

private fun LazyListScope.voiceSettings(vm: Reader, cfg: Options) {
    if (cfg.usesFish) item { Panel { FishVoiceSettings(vm) } }
    if (cfg.usesHub) item { HubVoiceSettings(vm) }
    if (cfg.usesMimo) item { Panel { MiMoSpeechFields(vm) } }
    else if (cfg.usesCustom) item { CustomVoiceSettings(vm) }
    if (!cfg.externalVoice)
        item {
            val policy = cfg.casting
            fun set(value: VoicePolicy) {
                vm.draft = cfg.copy(casting = value)
            }
            @Composable
            fun choice(label: String, mode: VoiceMode, choose: (VoiceMode) -> Unit) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.widthIn(min = 48.dp), fontSize = 15.sp)
                    WrappedChips(VoiceMode.entries.map { it.label }, mode.ordinal) {
                        choose(VoiceMode.entries[it])
                    }
                }
            }
            var picking by remember { mutableStateOf(false) }
            if (picking) ManualVoiceBooks(vm) { picking = false }
            @Composable
            fun manual() {
                val dirty = cfg != vm.options
                FilledTonalButton(
                    { if (dirty) vm.save { picking = true } else picking = true },
                    Modifier.fillMaxWidth(),
                    enabled = vm.busy.isBlank() && vm.data.books.isNotEmpty(),
                ) {
                    Text(if (dirty) "保存设置并手选音色" else "手选音色")
                }
                if (vm.data.books.isEmpty()) Hint("请先导入书籍并分析章节。")
            }
            Panel {
                Heading("角色选声")
                SettingSwitch("自动设计专属音色", policy.enabled) { set(policy.copy(enabled = it)) }
                if (policy.enabled) {
                    Hint("保留已有音色，新主角用专属音色。")
                    choice("旁白", policy.narrator) { set(policy.copy(narrator = it)) }
                    choice("配角", policy.support) { set(policy.copy(support = it)) }
                    choice("客串", policy.guest) { set(policy.copy(guest = it)) }
                    Heading("每次制作最多新增", size = 16)
                    val limits = listOf(1, 5, 10, 20, 50)
                    WrappedChips(limits.map { "$it 个" }, limits.indexOf(policy.limit)) {
                        set(policy.copy(limit = limits[it]))
                    }
                    Hint("${cfg.llmName} 拟写与 MOSS 设计另计费。校对稿超限时改用公用音色。")
                    SettingDetails("选声规则") {
                        Hint("专属由 MOSS 建声，缺少描述时自动拟写。公用音色自动匹配。")
                        Hint("手选角色未指定声音时，自动配音会暂停，按校对稿配音则用公用音色。")
                        Hint("默认使用标准普通话，偏好只影响新音色。")
                    }
                    OutlinedTextField(
                        policy.direction,
                        { set(policy.copy(direction = it.take(400))) },
                        Modifier.fillMaxWidth(),
                        shape = small,
                        label = { Text("音色偏好 · 可选") },
                        placeholder = { Text("例如，旁白温润低沉，对白像日常交谈，避免夸张演绎") },
                        minLines = 2,
                        maxLines = 6,
                    )
                    manual()
                } else {
                    SettingSwitch("自动匹配公用音色", policy.publicWhenOff) {
                        set(policy.copy(publicWhenOff = it))
                    }
                    Hint("${policy.summary()}。已绑定角色保持原声。")
                    if (!policy.publicWhenOff) Hint("按校对稿配音时，未手选的角色自动匹配公用音色。")
                    manual()
                }
            }
        }
}

private fun LazyListScope.productionSettings(vm: Reader, cfg: Options) {
    item { ProductionPanel(vm) }
    item {
        Panel {
            if (cfg.usesFish) {
                Heading(cfg.engineName)
                Hint("逐句保存 MP3。合并朗读时接收 PCM，按句保存为 WAV，可在缓存管理中压缩。")
            } else if (cfg.usesCustom) {
                Heading(cfg.engineName)
                Hint("每句单独发送，按顺序接收 MP3 或 WAV。")
            } else if (cfg.usesHub) {
                Heading(cfg.engineName)
                Hint("按顺序合成，整段返回 WAV 后可播放。")
            } else {
                Heading("合成并发上限")
                Chips(listOf("单路", "2 路", "3 路", "4 路"), cfg.parallelism - 1) {
                    vm.draft = cfg.copy(parallelism = it + 1)
                }
                Hint("请求至少间隔 1.6 秒，连续出错后本批改为单路。")
            }
            if (!cfg.usesCustom) {
                SettingSwitch("合并同角色短句", cfg.merge) { vm.draft = cfg.copy(merge = it) }
                Hint("同角色、语种和情绪的句中片段会连读，最多合并 3 个短句。")
            }
            if (!cfg.externalVoice) {
                SettingSwitch("流式合成", cfg.streaming) { vm.draft = cfg.copy(streaming = it) }
                Hint("流式和合并音频使用 WAV，占用更多空间。")
            }
            SettingSwitch("每章完成后自动转 MP3", cfg.autoMp3) {
                vm.draft = cfg.copy(autoMp3 = it)
            }
            Hint("校验通过后删除 WAV。播放中会延后删除。")
        }
    }
}

private fun LazyListScope.scriptSettings(vm: Reader, cfg: Options) {
    item {
        Panel {
            Heading("台本偏好")
            Hint("长章自动分段，疑似错标会额外复核并计费。")
            SettingSwitch("识别无引号对白", cfg.freeDialogue) {
                vm.draft = cfg.copy(freeDialogue = it)
            }
            Hint("无引号对白较多时开启，可能误判旁白。")
            SettingSwitch("按语境标注多音字和人名", cfg.pronunciation) {
                vm.draft = cfg.copy(pronunciation = it)
            }
            SettingSwitch("由模型标记句中和句末停顿", cfg.rhythm) { vm.draft = cfg.copy(rhythm = it) }
            SettingSwitch("识别外语台词", cfg.language) { vm.draft = cfg.copy(language = it) }
            OutlinedTextField(
                cfg.direction,
                { vm.draft = cfg.copy(direction = it.take(500)) },
                Modifier.fillMaxWidth(),
                shape = small,
                label = { Text("导演提示 · 可选") },
                placeholder = { Text("例如，角色语气克制，悬念处稍作停顿") },
                minLines = 3,
                maxLines = 7,
            )
            OutlinedTextField(
                cfg.dict,
                { vm.draft = cfg.copy(dict = it) },
                Modifier.fillMaxWidth(),
                shape = small,
                label = { Text("多音字典 · 每行一条") },
                placeholder = { Text("银行=yin2 hang2\n单于=chan2 yu2") },
                minLines = 3,
            )
            Hint("偏好和字典仅用于新拆分或合成的内容。")
            MainButton("保存设置", Modifier.fillMaxWidth(), vm.busy.isEmpty()) { vm.save() }
        }
    }
}

private fun LazyListScope.deviceSettings(vm: Reader) {
    item { Panel { ThemeOptions(vm) } }
    item {
        Panel {
            Heading("播放")
            LevelSetting(vm)
        }
    }
    item { ReaderThemeTools(vm) }
    item { ArchivePanel(vm) }
    item { PrivacyPanel(vm) }
    item { AboutTingMo() }
}

private const val REPOSITORY = "https://github.com/HunterShenSmzh/TingMo"

@Composable
private fun AboutTingMo() {
    val handler = LocalUriHandler.current
    var failed by remember { mutableStateOf<String?>(null) }
    fun open(link: String) {
        try {
            handler.openUri(link)
        } catch (_: IllegalArgumentException) {
            failed = link
        } catch (_: SecurityException) {
            failed = link
        }
    }
    Panel {
        Heading("听墨  ${BuildConfig.VERSION_NAME}")
        ProjectLink("软件更新", "在 GitHub 查看最新正式版") { open("$REPOSITORY/releases/latest") }
        HorizontalDivider()
        ProjectLink("GitHub 仓库", REPOSITORY.substringAfter("github.com/")) { open(REPOSITORY) }
    }
    failed?.let { link ->
        Modal("无法打开链接", { failed = null }) {
            Hint("长按复制下面的地址，在浏览器中打开。")
            SelectionContainer { Text(link) }
        }
    }
}

@Composable
private fun ProjectLink(title: String, detail: String, open: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(small)
            .clickable(role = Role.Button, onClick = open)
            .heightIn(min = 56.dp).padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Hint(detail)
        }
        Icon(
            Icons.AutoMirrored.Rounded.OpenInNew,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = colors.primary,
        )
    }
}

@Composable
private fun SettingSwitch(title: String, check: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .toggleable(value = check, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), fontSize = 15.sp)
        Switch(check, null)
    }
}
