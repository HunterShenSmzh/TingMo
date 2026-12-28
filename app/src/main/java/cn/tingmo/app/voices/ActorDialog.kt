package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*

@Composable
internal fun VoiceOption(v: Voice, choice: String, preview: VoicePreview, select: () -> Unit) {
    Surface(
        onClick = select,
        color = if (choice == v.id) colors.primaryContainer else colors.surfaceContainer,
        shape = small,
    ) {
        Row(
            Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Heading(v.name, size = 15)
                Hint(v.detail, limit = 2)
            }
            if (choice == v.id) Icon(Icons.Rounded.Check, null, tint = colors.primary)
            if (v.personal || v.sample.isNotBlank())
                Act(
                    if (preview.current == v.id) Icons.Rounded.StopCircle
                    else Icons.Rounded.PlayCircle,
                    if (preview.current == v.id) "停止试听" else "试听",
                ) {
                    preview.listen(v)
                }
        }
    }
}

@Composable
fun ActorDialog(vm: Reader, actor: Actor, data: PageData = vm.data, cfg: Options = vm.options, close: () -> Unit) {
    val id = data.book!!.id
    var name by remember { mutableStateOf(actor.name) }
    var alias by remember { mutableStateOf(actor.aliases.joinToString("，")) }
    var query by remember { mutableStateOf("") }
    var choice by remember { mutableStateOf(actor.voice) }
    var gender by remember { mutableIntStateOf(0) }
    var priority by remember { mutableIntStateOf(actor.priority) }
    val preview = rememberVoicePreview(vm)
    var showId by remember { mutableStateOf(false) }
    var design by remember { mutableStateOf(false) }
    var brief by remember { mutableStateOf(actor.brief) }
    var expanded by remember { mutableStateOf(false) }
    var confirmDraft by remember { mutableStateOf(false) }
    var draftError by remember { mutableStateOf("") }
    var release by remember { mutableStateOf(false) }
    val current = actor.copy(name = name.trim(), priority = priority, brief = brief.trim())
    val policy = vm.options.casting
    if (release)
        Confirm(
            "允许下次重新创建？",
            "请先刷新 MOSS 私有音色列表，核对是否已有该角色的音色。若云端已创建，再次生成会重复计费。",
            "允许重试",
            { release = false },
        ) {
            release = false
            vm.change(id, { vm.db.releaseVoice(id, actor.name) })
            close()
        }
    if (confirmDraft)
        Confirm(
            "用 ${vm.options.llmName} 拟写声音描述？",
            "发送该角色的资料和本书台词较多一章的少量原文，按模型用量计费。结果会填入编辑框，保存前可修改。本次不创建音色。",
            "拟写描述",
            { confirmDraft = false },
        ) {
            confirmDraft = false
            val cfg = vm.options
            draftError = ""
            vm.run("拟写声音描述") {
                try {
                    brief = vm.io {
                        val ctx = vm.db.voiceContext(id, current)
                        vm.app.api
                            .describe(listOf(ctx), data.people, cfg) { vm.db.spend(id, it) }
                            .getValue(actor.name)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    draftError = e.userMessage()
                }
            }
        }
    val series = data.series.takeUnless { actor.name in data.readers }
    val follows by
        produceState<Boolean?>(null, id, series?.id, actor.name) {
            if (series != null) value = vm.io { actor.name !in vm.db.localVoices(id) }
        }
    val syncable =
        series != null &&
            actor.voice != choice &&
            choice.isNotBlank() &&
            current.name.isNotBlank() &&
            !current.name.startsWith("未具名·") &&
            current.name != "第一人称说话人"
    var sync by remember { mutableStateOf<Boolean?>(null) }
    val share = sync ?: (follows == true)
    val filtered =
        remember(query, gender, data.voices) {
            data.voices.filter { v ->
                !v.hidden &&
                    v.available &&
                    (gender == 0 ||
                        (gender == 3 && v.personal) ||
                        (gender in 1..2 && v.gender == genders[gender])) &&
                    v.matchesVoice(query)
            }
        }
    val voice = data.voices.firstOrNull { it.id == choice }
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            Modifier.padding(horizontal = 12.dp, vertical = 20.dp)
                .widthIn(max = 580.dp)
                .fillMaxSize()
                .imePadding(),
            shape = regular,
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading(actor.name.ifBlank { "新角色" }, Modifier.weight(1f), 20)
                    Act(Icons.Rounded.Close, "关闭", click = close)
                }
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        if (actor.name.isEmpty())
                            OutlinedTextField(
                                name,
                                { name = it.take(32) },
                                Modifier.fillMaxWidth(),
                                label = { Text("角色名") },
                                singleLine = true,
                            )
                        if (actor.name != NARRATOR) {
                            Chips(rankNames, priority) { priority = it }
                            Hint("手动分级优先。自动分级参考主角标记和台词数。已有声音继续沿用，清空音色 ID 并保存才会重新分配。")
                        }
                        if (actor.name != NARRATOR)
                            OutlinedTextField(
                                alias,
                                { alias = it },
                                Modifier.fillMaxWidth(),
                                label = { Text("别名，逗号分隔") },
                                singleLine = true,
                            )
                        if (actor.designPending) {
                            Hint("上次创建结果不明，请先在声音工作室刷新私有音色并选用。如确认未创建，可允许重试。", tint = colors.error)
                            TextButton({ release = true }) { Text("已核对，允许下次重试") }
                        }
                        if (choice.isBlank()) Hint("当前选声方式 · " + policy.mode(current).label)
                        if (policy.enabled || brief.isNotEmpty()) {
                            TextButton({ expanded = !expanded }) {
                                Text(if (expanded) "收起描述" else "编辑专属音色描述")
                            }
                            if (expanded) {
                                OutlinedTextField(
                                    brief,
                                    { brief = it.take(800) },
                                    Modifier.fillMaxWidth(),
                                    minLines = 2,
                                    maxLines = 6,
                                    readOnly = vm.busy.isNotBlank(),
                                    label = { Text("专属音色描述") },
                                    placeholder = { Text("留空可在自动设计时交给 ${vm.options.llmName}") },
                                )
                                if (actor.appearances > 0)
                                    OutlinedButton(
                                        { confirmDraft = true },
                                        enabled = vm.busy.isBlank() && vm.options.llmReady,
                                    ) {
                                        Text("用 ${vm.options.llmName} 拟写")
                                    }
                                if (vm.busy == "拟写声音描述") Hint("${vm.options.llmName} 正在拟写…")
                                if (draftError.isNotBlank()) Hint(draftError, tint = colors.error)
                                Hint("保存后供下一次专属设计使用。仅改描述保留已绑定的音色和音频。")
                            }
                        }
                        OutlinedButton(
                            {
                                preview.stop()
                                design = true
                            },
                            Modifier.fillMaxWidth(),
                            shape = small,
                        ) {
                            Text(if (actor.designPending) "核对私有音色" else "用文字设计音色")
                        }
                        if (cfg.moss.isNotBlank()) VoiceShelfPicker(vm, cfg, "") {
                            choice = it.id
                            showId = false
                        }
                        if (voice?.personal == true && !showId) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Heading(voice.name, Modifier.weight(1f), size = 16)
                                TextButton({ showId = true }) { Text("编辑 ID") }
                            }
                        } else
                            OutlinedTextField(
                                choice,
                                { choice = it.trim() },
                                Modifier.fillMaxWidth(),
                                label = { Text("音色 ID · 可粘贴私有音色") },
                                singleLine = true,
                            )
                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(
                            query,
                            { query = it },
                            Modifier.fillMaxWidth(),
                            placeholder = { Text("搜索音色、年龄、风格") },
                            singleLine = true,
                            shape = small,
                            leadingIcon = { Icon(Icons.Rounded.Search, null) },
                        )
                        Chips(listOf("全部", "男声", "女声", "私有"), gender) { gender = it }
                        if (filtered.isEmpty()) Hint("暂无匹配音色，可在设置中同步音色库。")
                    }
                    items(filtered, key = { it.id }) { v ->
                        VoiceOption(v, choice, preview) {
                            choice = v.id
                            showId = false
                        }
                    }
                }
                if (preview.message.isNotBlank()) Hint(preview.message, tint = colors.primary)
                if (syncable) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(share, { sync = it }, enabled = follows != null)
                        Text(
                            "同步到系列「${series?.title}」",
                            Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Hint(if (share) "跟随系列的同名角色和别名一起更新，独立音色保留。" else "仅修改本卷，其他卷保持原音色。")
                }
                val aliases =
                    alias
                        .split('，', ',', '、')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                val conflict =
                    data.people.any {
                        it.name != actor.name &&
                            (listOf(it.name) + it.aliases).any { n ->
                                n == name.trim() || n in aliases
                            }
                    }
                if (conflict) Hint("角色名或别名已被占用", tint = colors.error)
                else if (actor.voice != choice && actor.appearances > 0)
                    Hint("保存后可在角色卡片重配旧音频。", tint = colors.secondary)
                MainButton(
                    "保存 · " +
                        (voice?.name?.let { if (it.length > 12) it.take(11) + "…" else it }
                            ?: choice.take(12).ifBlank {
                                if (policy.mode(current) == VoiceMode.MANUAL) "待手选" else "自动选声"
                            }),
                    Modifier.fillMaxWidth(),
                    vm.busy.isBlank() &&
                        voice?.available != false &&
                        (!syncable || follows != null) &&
                        !conflict &&
                        name.isNotBlank() &&
                        aliases.size <= 16 &&
                        aliases.all { it.length <= 20 },
                ) {
                    val a =
                        current.copy(
                            voice = choice,
                            aliases = aliases,
                            locked = choice.isNotEmpty(),
                            designPending = actor.designPending && choice.isBlank(),
                        )
                    vm.change(
                        id,
                        {
                            if (syncable) vm.db.chooseMossVoice(id, a, series.id, share)
                            else vm.db.changeActor(id, a)
                        },
                    )
                    close()
                }
            }
        }
    }
    if (design)
        VoiceLab(
            vm,
            current,
            choose = { v ->
                choice = v.id
                showId = false
                query = ""
                gender = 3
                design = false
            },
        ) {
            design = false
        }
}
