package cn.tingmo.app

val rankNames = listOf("自动", "主角", "配角", "客串")

/** Deterministic, book-scoped casting. Only an explicit choice may use a private voice. */
object Casting {
    private val groups =
        listOf(
                "温柔 柔和 轻柔 温和 暖 治愈 亲切 gentle warm soft",
                "低沉 深沉 浑厚 磁性 厚重 低音 deep bass",
                "清亮 明亮 清澈 清脆 甜美 甜润 甜蜜 clear sweet bright",
                "冷淡 冷静 疏离 清冷 克制 冷酷 理性 cool cold",
                "稳重 沉稳 平静 平和 成熟 可靠 calm steady mature",
                "阳光 元气 活泼 热情 俏皮 开朗 轻快 lively energetic",
                "童稚 可爱 稚嫩 天真 奶音 cute child",
                "粗犷 沙哑 沧桑 嘶哑 烟嗓 raspy husky",
                "大气 严肃 威严 强势 坚毅 有力 powerful serious",
                "慵懒 轻声 低语 气声 轻缓 呢喃 whisper",
                "解说 旁白 有声书 讲述 narration audiobook",
                "配音 角色 广播剧 戏剧 audio_drama character_dubbing",
            )
            .map { it.split(' ') }

    fun tags(s: String) =
        groups.indices.filterTo(mutableSetOf()) { i -> groups[i].any { s.contains(it, true) } }

    fun assign(
        actors: List<Actor>,
        all: List<Voice>,
        only: Set<String>? = null,
        reserved: Set<String> = emptySet(),
        distinct: Boolean = false,
    ): List<Actor> {
        fun eligible(a: Actor) =
            a.voice.isBlank() && !a.designPending && (only == null || a.name in only)
        if (actors.none(::eligible)) return actors
        val pool = all.filter { !it.personal && it.available && !it.hidden && it.id.isNotBlank() }.distinctBy { it.id }
        require(pool.isNotEmpty()) { "请在设置中同步中文音色库" }
        val profiles = pool.associate { it.id to tags(it.tags + " " + it.name) }
        val used =
            actors
                .filter { it.voice.isNotBlank() }
                .groupBy { it.voice }
                .mapValues { it.value.size }
                .toMutableMap()
        val leads =
            actors
                .filter { it.rank <= 1 && it.voice.isNotBlank() }
                .mapTo(mutableSetOf()) { it.voice }
        val sorted =
            actors.sortedWith(
                compareBy<Actor> { it.rank }
                    .thenByDescending { it.appearances }
                    .thenByDescending { it.gender != "neutral" }
                    .thenByDescending { it.style.length }
            )
        return sorted.map { a ->
            if (!eligible(a)) return@map a
            val wants = tags(a.style)
            val candidates = if (distinct) pool.filter { it.id !in used && it.id !in reserved } else pool
            check(candidates.isNotEmpty()) { "公用音色不足，请补充独立音色或为「${a.name}」手动选声" }
            val winner = candidates.maxBy { v ->
                val style = profiles.getValue(v.id)
                val times = used[v.id] ?: 0
                var s =
                    when {
                        a.gender == "neutral" -> 0
                        a.gender == v.gender -> 300
                        v.gender == "neutral" -> 60
                        else -> -600
                    }
                if (a.age != "unknown")
                    s +=
                        when {
                            a.age == v.age -> 100
                            v.age == "unknown" -> 0
                            else -> -24 * kotlin.math.abs(ages.indexOf(a.age) - ages.indexOf(v.age))
                        }
                if (v.accent == "standard-mandarin") s += 25 else if (v.accent.isNotBlank()) s -= 38
                s += wants.count { it in style } * 38
                if (a.style.isNotBlank() && (a.style in v.tags || a.style in v.name)) s += 28
                if (a.name == NARRATOR && 10 in style) s += 100
                if (a.name != NARRATOR && 11 in style) s += 20
                // Only break close matches. An unsuitable voice is worse than reuse.
                if (v.id in reserved && v.id !in used) s -= 32
                if (v.id in leads) s -= 290
                if (a.rank <= 1 && style.isNotEmpty() && leads.any { profiles[it] == style })
                    s -= 35
                s -
                    times *
                        when (a.rank) {
                            0,
                            1 -> 290
                            2 -> 180
                            else -> 100
                        }
            }
            used[winner.id] = (used[winner.id] ?: 0) + 1
            if (a.rank <= 1) leads.add(winner.id)
            a.copy(voice = winner.id)
        }
    }
}
