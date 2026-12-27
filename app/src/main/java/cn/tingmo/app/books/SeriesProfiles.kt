package cn.tingmo.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun SeriesProfiles(vm: Reader, series: Series, book: Book, close: () -> Unit) {
    val rev by vm.db.changes.collectAsStateWithLifecycle()
    val state by
        produceState<Triple<List<SeriesPerson>, List<Actor>, Set<String>>?>(null, book.id, rev) {
            value = vm.io {
                Triple(
                    vm.db.seriesPeople(series.id),
                    vm.db.cast(book.id),
                    vm.db.localVoices(book.id),
                )
            }
        }
    val (people, cast, exceptions) = state ?: return
    var query by remember { mutableStateOf("") }
    val voices by
        produceState<List<Voice>>(emptyList(), vm.options.moss, vm.options.externalVoice, rev) {
            if (!vm.options.externalVoice)
                value = vm.io {
                    (vm.db.personal(vm.options.moss) + vm.db.voices()).distinctBy { it.id }
                }
        }
    var selected by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf<String?>(null) }
    people
        .firstOrNull { it.actor.name == picking }
        ?.let { p ->
            SeriesVoicePicker(vm, series, p.actor, voices, { picking = null })
        }
    people
        .firstOrNull { it.actor.name == selected }
        ?.let { p ->
            val a = cast.singleOrNull { people.match(it) == p }
            EditProfile(
                vm,
                series,
                book,
                p,
                a,
                a?.name in exceptions,
                voiceLabel(vm.options, p.actor, voices),
                { picking = p.actor.name },
            ) {
                selected = null
            }
            return
        }
    Modal("系列角色档案", close) {
        Hint("当前卷 · ${book.name}")
        Hint("点角色编辑档案。全系列选声会同步到同名角色和已识别的别名。")
        OutlinedTextField(
            query,
            { query = it },
            Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("搜索角色、别名") },
        )
        val results = people.filter { p ->
            p.actor.name.contains(query, true) || p.actor.aliases.any { it.contains(query, true) }
        }
        if (results.isEmpty()) Hint("暂无匹配角色")
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
            items(results, key = { it.actor.name }) { p ->
                val a = cast.singleOrNull { people.match(it) == p }
                val mode =
                    when {
                        a?.name in exceptions -> "本卷独立"
                        p.actor
                            .binding(vm.options.externalVoice, vm.options.voiceScope)
                            .isEmpty() -> "待选声"
                        p.actor.locked -> "系列已锁定"
                        else -> "系列音色"
                    }
                Row(
                    Modifier.fillMaxWidth()
                        .clickable { selected = p.actor.name }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Heading(p.actor.name, size = 16)
                        if (
                            p.actor
                                .binding(vm.options.externalVoice, vm.options.voiceScope)
                                .isNotBlank()
                        )
                            Hint(
                                voiceLabel(vm.options, p.actor, voices),
                                limit = 1,
                                tint = colors.primary,
                            )
                        Hint((listOf(mode) + p.actor.aliases).joinToString(" · "), limit = 2)
                        if (p.profile.isNotBlank()) Hint(p.profile, limit = 2)
                    }
                    TextButton({ picking = p.actor.name }) { Text("全系列选声") }
                }
            }
        }
    }
}

@Composable
private fun EditProfile(
    vm: Reader,
    s: Series,
    book: Book,
    p: SeriesPerson,
    local: Actor?,
    independent: Boolean,
    label: String,
    pick: () -> Unit,
    close: () -> Unit,
) {
    var aliases by remember { mutableStateOf(p.actor.aliases.joinToString("、")) }
    var traits by remember { mutableStateOf(p.traits) }
    var relations by remember { mutableStateOf(p.relations) }
    var habits by remember { mutableStateOf(p.habits) }
    var choice by remember { mutableStateOf(VoiceChoice.KEEP) }
    var voiceTab by remember { mutableStateOf(p.actor.name == NARRATOR) }
    val names = aliases.split("、", "，", ",").map { it.trim() }.filter(String::isNotEmpty).distinct()
    SeriesForm(
        p.actor.name,
        close,
        save = {
            MainButton("保存档案", Modifier.fillMaxWidth(), !vm.working) {
                val updated =
                    SeriesPerson(
                        p.actor.copy(aliases = names),
                        traits.trim(),
                        relations.trim(),
                        habits.trim(),
                    )
                vm.run("保存角色档案") {
                    vm.io { vm.db.savePerson(s.id, updated, book.id, choice) }
                    close()
                }
            }
        },
    ) {
        if (p.actor.name != NARRATOR)
            WrappedChips(listOf("系列档案", "音色"), if (voiceTab) 1 else 0) { voiceTab = it == 1 }
        if (!voiceTab) {
            OutlinedTextField(
                aliases,
                { aliases = it },
                Modifier.fillMaxWidth(),
                label = { Text("别名，用顿号分隔") },
                maxLines = 3,
            )
            OutlinedTextField(
                traits,
                { traits = it.take(120) },
                Modifier.fillMaxWidth(),
                label = { Text("性格与身份") },
                maxLines = 3,
            )
            OutlinedTextField(
                relations,
                { relations = it.take(120) },
                Modifier.fillMaxWidth(),
                label = { Text("人物关系") },
                maxLines = 3,
            )
            OutlinedTextField(
                habits,
                { habits = it.take(120) },
                Modifier.fillMaxWidth(),
                label = { Text("语言习惯") },
                maxLines = 3,
            )
            Hint("制作时会将档案发给所选文本模型。")
        } else {
            Heading("系列音色 · $label", size = 16)
            FilledTonalButton(
                {
                    choice = VoiceChoice.KEEP
                    pick()
                },
                Modifier.fillMaxWidth(),
            ) {
                Text("全系列选声")
            }
            if (local != null && !local.designPending) {
                Heading(book.name, size = 16)
                Hint(if (independent) "当前使用本卷独立音色" else "当前跟随系列音色")
                val options = buildList {
                    add(VoiceChoice.KEEP to "保持现状")
                    if (independent) add(VoiceChoice.FOLLOW to "跟随系列")
                    else add(VoiceChoice.LOCAL to "本卷独立")
                    if (local.voice.isNotEmpty() || local.hubVoices.isNotEmpty())
                        add(VoiceChoice.SHARE to "设为系列音色")
                }
                WrappedChips(
                    options.map { it.second },
                    options.indexOfFirst { it.first == choice },
                ) {
                    choice = options[it].first
                }
                if (choice == VoiceChoice.SHARE) Hint("将本卷已绑定的音色用于所有跟随系列的卷，独立音色不变。")
                Hint("手动重配才会替换录音。")
            } else Hint(if (local == null) "当前卷未出现该角色，仍可为其他卷和后续新卷选声。" else "本卷上次设计结果待核对，暂不跟随修改。")
        }
    }
}
