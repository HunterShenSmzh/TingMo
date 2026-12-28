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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

@Composable
fun CastScreen(vm: Reader) {
    val data = vm.data
    val book = data.book!!
    var shared by remember { mutableStateOf(false) }
    val series = data.series
    if (series != null && shared) SeriesProfiles(vm, series, book) { shared = false }
    var edit by remember { mutableStateOf<Actor?>(null) }
    var merge by remember { mutableStateOf<Actor?>(null) }
    var name by remember { mutableStateOf("") }
    var inherit by remember { mutableStateOf(false) }
    var lab by remember { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf("") }
    val voices = data.voices.associateBy { it.id }
    val policy = vm.options.casting
    fun needsChoice(a: Actor) =
        !vm.options.externalVoice &&
            a.voice.isBlank() &&
            !a.designPending &&
            policy.mode(a) == VoiceMode.MANUAL
    val hub = vm.options.externalVoice
    val custom = vm.options.usesCustom
    val fish = vm.options.usesFish
    val scope = vm.options.voiceScope
    val model = vm.options.hub.model
    val public =
        data.people
            .filter {
                !hub &&
                    it.voice.isBlank() &&
                    !it.designPending &&
                    policy.mode(it) == VoiceMode.PUBLIC
            }
            .mapTo(mutableSetOf()) { it.name }
    val active by vm.app.active.collectAsStateWithLifecycle()
    val editable = active == null && vm.busy.isBlank()
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val pending by
        produceState<Map<String, Int>>(
            emptyMap(),
            book.id,
            hub,
            scope,
            revision,
            data.people,
            active == null,
        ) {
            if (active == null)
                value = vm.io { vm.db.revoiceCounts(book.id, hub, data.people, scope) }
        }
    var plan by remember(book.id, hub, scope) { mutableStateOf<RevoicePlan?>(null) }
    plan?.let { job ->
        val actor = data.people.firstOrNull { it.name == job.role }
        val label =
            if (fish) actor?.fishVoice()?.fishLabel().orEmpty()
            else if (hub) ""
            else voices[actor?.voice]?.name ?: actor?.voice.orEmpty().take(24)
        RevoiceConfirm(vm, job, label, { plan = null }) {
            plan = null
            vm.startRevoice(job)
        }
    }
    val people =
        data.people.filter {
            filter.isBlank() ||
                it.name.contains(filter, true) ||
                it.aliases.any { a -> a.contains(filter, true) }
        }
    if (lab) VoiceLab(vm) { lab = false }
    if (inherit)
        Modal("沿用其他卷的角色", { inherit = false }) {
            Hint("仅导入没有同名或别名冲突的角色、音色和分级。当前书的角色、台本和缓存保持原样。")
            data.books
                .filter { it.id != book.id }
                .forEach { source ->
                    TextButton({
                        inherit = false
                        var count = 0
                        vm.change(book.id, { count = vm.db.inherit(book.id, source.id) }) {
                            vm.say("已沿用 $count 个角色")
                        }
                    }) {
                        Text(source.name)
                    }
                }
        }
    Bar("角色与音色", vm::back) {
        ThemeButton(vm)
        Act(Icons.Rounded.PersonAdd, "添加角色") { edit = Actor("") }
    }
    LazyColumn(contentPadding = pagePadding, verticalArrangement = gap) {
        item {
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading("全书 ${data.people.size} 人", Modifier.weight(1f), size = 17)
                    Hint(
                        "已绑定 ${data.people.count { it.binding(hub,scope).isNotBlank() }} 人",
                        tint = colors.primary,
                    )
                }
                if (hub) Hint(vm.options.engineName)
                else if (policy.enabled) Hint(policy.summary())
                if (data.people.none { it.name != NARRATOR }) Hint("分析后自动添加角色，也可手动添加。")
                if (series != null)
                    OutlinedButton({ shared = true }, Modifier.fillMaxWidth()) {
                        Text("系列角色档案")
                    }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ShortAction("选声设置", Icons.Rounded.Tune, Modifier.weight(1f)) {
                        vm.go(Screen.Settings)
                    }
                    if (!hub)
                        ShortAction("声音工作室", Icons.Rounded.Mic, Modifier.weight(1f)) { lab = true }
                }
                if (data.books.size > 1) TextButton({ inherit = true }) { Text("沿用其他卷") }
                if (public.isNotEmpty() && voices.values.any { !it.personal }) {
                    OutlinedButton(
                        {
                            vm.change(
                                book.id,
                                {
                                    val assigned = Casting.assign(
                                        data.people, data.voices, public, vm.db.seriesVoiceIds(book.id)
                                    )
                                    vm.db.actors(book.id, assigned.filter { it.name in public })
                                },
                            )
                        },
                        enabled = editable,
                    ) {
                        Text("匹配公用音色 · ${public.size} 人")
                    }
                }
                if (data.people.size > 5)
                    OutlinedTextField(
                        filter,
                        { filter = it },
                        Modifier.fillMaxWidth(),
                        label = { Text("搜索角色、别名") },
                        singleLine = true,
                    )
            }
        }
        val missing = people.count(::needsChoice)
        if (missing > 0) item {
            Hint("$missing 人需手选 · 按校对稿配音时自动匹配公用音色", tint = colors.primary)
        }
        items(
            people.sortedWith(compareByDescending<Actor>(::needsChoice).thenBy { it.rank }),
            key = { it.name },
        ) { a ->
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(46.dp)
                            .background(
                                if (a.name == NARRATOR) colors.surfaceContainer
                                else colors.primaryContainer,
                                CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Heading(a.name.take(1), size = 19)
                    }
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Heading(a.name)
                        val attributes = listOf(a.gender.zh(), a.age.zh(), a.style)
                            .filter { it.isNotBlank() }.joinToString(" · ")
                        if (attributes.isNotEmpty()) Hint(attributes, limit = 2)
                    }
                    if (a.locked)
                        Icon(
                            Icons.Rounded.Lock,
                            null,
                            tint = colors.primary,
                            modifier = Modifier.size(16.dp),
                        )
                    Act(Icons.Rounded.Edit, "编辑${a.name}") {
                        if (editable) edit = a else vm.say("请先暂停制作再修改")
                    }
                }
                if (a.name != NARRATOR)
                    Hint(
                        (if (a.priority == 0) "自动 · " else "") +
                            rankNames[a.rank] +
                            if (a.appearances > 0) " · ${a.appearances} 句" else ""
                    )
                val binding = a.hubBinding(scope)
                if (hub && binding.isNotBlank() && !fish) {
                    val prompt = when {
                        custom -> CustomVoice.decode(binding).prompt
                        model.allowsPrompt -> HubVoice.forActor(a, vm.options.hub).prompt
                        else -> ""
                    }
                    if (prompt.isNotBlank()) Hint(prompt, limit = 2)
                }
                if (!hub && a.designPending && active == null)
                    Hint("请刷新私有音色，核对创建结果", tint = colors.error)
                if (!hub && a.voice.isNotEmpty() && data.people.count { it.voice == a.voice } > 1)
                    Hint("与其他角色共用音色", tint = colors.secondary)
                if (a.aliases.isNotEmpty()) Hint("别名   ${a.aliases.joinToString("、")}")
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val label =
                        if (!hub) when {
                            a.designPending -> if (active != null) "正在创建专属音色" else "待核对"
                            a.voice.isNotBlank() -> voices[a.voice]?.name ?: "已绑定音色"
                            policy.mode(a) == VoiceMode.CUSTOM ->
                                if (a.brief.isBlank()) "自动设计专属音色" else "按描述设计专属音色"
                            needsChoice(a) -> "需要选声"
                            else -> "自动匹配公用音色"
                        }
                        else if (fish) a.fishVoice()?.fishLabel() ?: "自动选声"
                        else if (binding.isBlank()) "自动选声"
                        else if (custom) with(CustomVoice.decode(binding)) {
                            when {
                                ref.isNotBlank() -> "已绑定参考音"
                                id.isNotBlank() -> id
                                prompt.isNotBlank() -> "描述生成"
                                else -> "接口默认"
                            }
                        }
                        else
                            with(HubVoice.decode(binding)) {
                                if (ref.isNotEmpty()) "已绑定参考音"
                                else if (speaker.isNotEmpty()) speaker
                                else if (pin) "固定样音" else if (model.allowsPrompt) "描述生成" else "模型默认"
                            }
                    Text(
                        label,
                        Modifier.weight(1f),
                        color = if (needsChoice(a)) colors.error else colors.onSurfaceVariant,
                        fontSize = 14.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (a.name != NARRATOR && data.people.size > 2)
                        TextButton({
                            merge = a
                            name = ""
                        }) {
                            Text("合并")
                        }
                    TextButton({ edit = a }, enabled = editable) { Text("选音色") }
                }
                val count = pending[a.name] ?: 0
                if (count > 0 && a.binding(hub, scope).isNotBlank()) {
                    FilledTonalButton(
                        {
                            val cfg = vm.options
                            vm.run("计算重配用量") {
                                plan = vm.io { vm.db.revoicePlan(book.id, a.name, cfg) }
                            }
                        },
                        Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        enabled = editable,
                        shape = small,
                    ) {
                        Icon(Icons.Rounded.GraphicEq, null, Modifier.size(19.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("重配旧音频 · $count 句")
                    }
                } else if (count > 0) Hint("已保留 $count 句旧音频，选定音色后可重配")
            }
        }
    }
    edit?.let { actor ->
        if (custom || fish) CustomActorDialog(vm, actor) { edit = null }
        else if (hub) HubActorDialog(vm, actor) { edit = null }
        else ActorDialog(vm, actor) { edit = null }
    }
    merge?.let { actor ->
        Modal("合并「${actor.name}」", { merge = null }) {
            Hint("将全书台词转给目标角色，原角色名会加入其别名。对应音频需要重新合成。")
            val choices = data.people.map { it.name }.filter { it != actor.name && it != NARRATOR }
            Chips(choices, choices.indexOf(name)) { name = choices[it] }
            MainButton("确认合并", Modifier.fillMaxWidth(), name.isNotBlank()) {
                val target = name
                vm.change(book.id, { vm.db.changeActor(book.id, actor, target) })
                merge = null
            }
        }
    }
}
