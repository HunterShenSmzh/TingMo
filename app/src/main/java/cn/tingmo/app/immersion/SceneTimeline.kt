package cn.tingmo.app

internal val sceneNames =
    linkedMapOf(
        "rain" to "雨夜",
        "window_rain" to "窗外雨声",
        "sea" to "海浪",
        "wind" to "风声",
        "forest" to "林间",
        "night" to "夜虫",
        "env_thunder" to "远雷",
        "env_falls" to "飞瀑",
        "env_frogs" to "池塘蛙声",
        "env_leaves" to "树叶沙沙",
        "env_hearth" to "壁炉炉火",
        "env_clock" to "摆钟滴答",
        "env_rail" to "绿皮火车",
        "env_fountain" to "喷泉水声",
    )
internal val scoreNames = linkedMapOf("calm" to "静谧", "tense" to "悬念", "tender" to "温情")
internal val sceneIds: Set<String> = sceneNames.keys
internal val scoreIds: Set<String> = scoreNames.keys

internal data class ImmersionSettings(
    val scene: String = "",
    val score: String = "",
    val sceneVolume: Float = .14f,
    val scoreVolume: Float = .08f,
    val effects: Boolean = false,
    val effectsVolume: Float = .50f,
    val pureVoice: Boolean = false,
    val directed: Boolean = false,
    // Older packs grouped their looping scenes with actions until the first mixer change.
    val mixAmbience: Boolean? = null,
    val duck: Int = 0,
) {
    val extraLoops get() = mixAmbience ?: effects

    val sceneHints
        get() = !directed && !pureVoice && scene == "auto"

    val scoreHints
        get() = !directed && !pureVoice && score == "auto"

    val enabled
        get() = !pureVoice && (effects || extraLoops || scene.isNotEmpty() || score.isNotEmpty())

    val arrange
        get() = directed && enabled &&
            (effects || (extraLoops && scene !in sceneIds) || scene == "auto" || score == "auto")
}

// "none" ends a loop. A shot belongs solely to this cue and is never inherited.
internal data class SceneMix(
    val scene: String = "",
    val score: String = "",
    val shot: String = "",
    val bedLevel: Float = 1f,
    val scoreLevel: Float = 1f,
    val shotLevel: Float = 1f,
    val event: Int? = null,
    val upcoming: String = "",
)

internal val quotes = Regex("""“[^”]*(?:”|$)|「[^」]*(?:」|$)|『[^』]*(?:』|$)|"[^"]*(?:"|$)""")
private val clauses = Regex("""[，。！？；\n,!?;]""")
internal val hypothetical =
    Regex(
        "要是|如果|仿佛|犹如|好像|宛如|恍若|想起|回想|记得|回忆|梦见|梦到|那年|曾经|当年|小时候|昨天|明天|预报|但愿|似乎|说起|听说|想象|就像|希望|担心|据说|要下雨"
    )
private val interior = Regex("窗外|窗玻璃|屋檐|屋内|屋里|室内|房间里|隔着窗|敲打着?窗|拍打着?窗|打在窗|敲窗|打在玻璃")
private val shelter =
    Regex("(走|跑|冲|躲|回|钻|跨|踏|进)(进|入|到|了|回)?了?(小?屋|房间|房内|室内|酒馆|旅店|客栈|店里|商店|车里|车内|咖啡馆|大厅)|关上了?窗")
private val outside = Regex("(走出|跑出|冲出|离开)了?(房间|屋|酒馆|店|客栈|室内|大门)|来到街上|回到街上")
private val rain =
    Regex("雨夜|雨幕|雨中|雨水|雨声|雨丝|雨点|雨滴|大雨|小雨|暴雨|细雨|骤雨|下着雨|下起了?雨|雨(还|仍|正|越|一直|已经|下|打|落|淅|哗)|雷雨|倾盆|瓢泼")
private val rainStops =
    Regex("雨(终于|已经?|渐渐|也|总算|完全|慢慢)?(停|止|过天晴|歇|散去)|不再下雨|雨声(消失|停|渐弱)|天(色)?放晴|雨过天晴")
private val outsideRain = Regex("雨中|雨幕|冒着|淋着|淋湿|冲进雨")
private val soundStops = Regex("(风声?|虫鸣|虫声|鸟鸣|海浪声)(渐渐|终于|也|慢慢)?(停|消失|止|平息)")
private val quiet = Regex("一片寂静|万籁俱寂|鸦雀无声|归于平静|四周静了下来|一切都?安静了|场景切换|翌日|次日|几天后|多年后|第二天|次晨")
private val noSound = Regex("(没有|并未|并没|不是|听不见|听不到|不曾|没下|不会|不像|从未|哪有|不下|停止|消失)")
private val sea =
    Regex("潮水(涌|拍|涨)|海浪(声|拍|冲|涌|翻|滚|轻|一|不断)|浪涛声|海潮声|海浪|浪花拍|海风拂|海风吹|海面上|站在海边|来到海边|踏上沙滩")
private val breeze = Regex("狂风|风声(呼啸|呜咽)|大风(刮|呼)|寒风(呼啸|凛冽)|刮起了?风")
private val woods = Regex("走进了?(森林|树林|林间)|林中鸟鸣|鸟鸣声|林间传来|鸟儿(鸣叫|啼叫)|鸟鸣(阵阵|此起彼伏)")
private val crickets = Regex("虫鸣|虫声|蟋蟀(在叫|声|鸣叫|唧唧)|蝉鸣")
private val tension = Regex("杀机(四伏|毕露)|屏住了?呼吸|气氛(骤然|突然|陡然)?(紧张|凝固)|千钧一发|危机四伏|剑拔弩张")
private val warmth = Regex("紧紧(地)?(拥抱|相拥|抱住)|久别重逢|热泪盈眶|温柔地(拥抱|抚摸|抱住)")
private val peace = Regex("静谧的(夜|月|清晨)|岁月静好|安详地(入睡|睡去)|宁静的清晨|心中一片宁静")
private val resolve = Regex("松了(一)?口气|如释重负|危机解除|危险过去|放松下来|恢复平静")

// Older scripts, system speech and direct reading have no director tags. Never call a model
// to backfill them. Match only concrete changes in narration and leave character dialogue alone.
internal val uncertainAction =
    Regex(
        "没有|并未|未曾|没能|没敢|(?<![识特分告区别离个])别(?!人)|不要|不可|禁止|不能|不敢|不想|差点|差一点|打算|正要|准备|将要|想要|试图|还没|早已|回忆|那一次|命令|要求|不曾|从未|请你|愿意|要不要"
    )
private val endExtra =
    Regex(
        "熄灭|停止运转|停转|关停|关闭引擎|引擎关闭|引擎熄火|无人机降落|退出跃迁|脱离超空间|" +
            "离开了?(山洞|洞穴|地牢|河边|溪边|沙漠|城市|街道|长街|广场|沼泽|隧道|地铁|冰原|反应堆)|" +
            "走出(了)?(山洞|洞穴|地牢|人群|沼泽|隧道|地铁)|篝火熄|雨停了|风沙停|风暴平息|" +
            "反应堆停机|列车停下|人群散去|议论声停|军队远去|队伍走远|脚步声渐远"
    )

// A literal sting such as “镜中竟没有” can contain a negative itself. A conditional
// or negation outside that complete phrase still suppresses it.
private fun EffectLibrary.confirmedSting(fragment: String): String? {
    val id = match(fragment, false)?.takeIf { it in stings } ?: return null
    return id.takeIf {
        tags[id].orEmpty().any { phrase ->
            if (phrase !in fragment) return@any false
            val rest = fragment.replaceFirst(phrase, "")
            !hypothetical.containsMatchIn(rest) && !uncertainAction.containsMatchIn(rest)
        }
    }
}

private fun SceneMix.advance(line: Cue, effects: EffectLibrary, expanded: Boolean): SceneMix {
    var ambient = scene
    var music = score
    var shot = ""
    var extra = ""
    val extension = effects !== EffectLibrary.Empty
    if (line.role == NARRATOR && (extension || !(line.hints.keepScene && line.hints.keepScore))) {
        val narration = quotes.replace(line.text, "")
        for (fragment in clauses.split(narration)) {
            if (fragment.isBlank()) continue
            val imagined = hypothetical.containsMatchIn(fragment)
            val uncertain = uncertainAction.containsMatchIn(fragment)
            if (extension && shot.isEmpty() && (imagined || uncertain))
                shot = effects.confirmedSting(fragment).orEmpty()
            if (imagined) continue
            if (extension && !uncertain) {
                if (shot.isEmpty()) shot = effects.match(fragment, false).orEmpty()
                if (quiet.containsMatchIn(fragment) || endExtra.containsMatchIn(fragment))
                    extra = "none"
                effects.match(fragment, true)?.let { extra = it }
            }
            val raining = ambient == "rain" || ambient == "window_rain"
            if (quiet.containsMatchIn(fragment)) {
                ambient = "none"
                music = "none"
            }
            if (soundStops.containsMatchIn(fragment)) {
                if (!raining) ambient = "none"
            } else if (rainStops.containsMatchIn(fragment)) {
                if (raining) ambient = "none"
            } else if (!noSound.containsMatchIn(fragment)) {
                val inside = shelter.containsMatchIn(fragment)
                val outdoors =
                    outside.containsMatchIn(fragment) || outsideRain.containsMatchIn(fragment)
                val installed = if (expanded && !uncertain)
                    ambienceTags.entries.firstOrNull { (_, words) -> words.any { it in fragment } }?.key
                else null
                ambient =
                    when {
                        installed != null -> installed
                        rain.containsMatchIn(fragment) ->
                            if (
                                interior.containsMatchIn(fragment) ||
                                    inside ||
                                    (ambient == "window_rain" && !outdoors)
                            )
                                "window_rain"
                            else "rain"
                        inside -> if (raining) "window_rain" else "none"
                        outdoors && raining -> "rain"
                        sea.containsMatchIn(fragment) -> "sea"
                        breeze.containsMatchIn(fragment) -> "wind"
                        woods.containsMatchIn(fragment) -> "forest"
                        crickets.containsMatchIn(fragment) -> "night"
                        else -> ambient
                    }
            }
            if (!noSound.containsMatchIn(fragment)) {
                music =
                    when {
                        resolve.containsMatchIn(fragment) -> "none"
                        !uncertainAction.containsMatchIn(fragment) && featured.containsMatchIn(fragment) ->
                            themes.first { it.first.containsMatchIn(fragment) }.second
                        tension.containsMatchIn(fragment) -> "tense"
                        warmth.containsMatchIn(fragment) -> "tender"
                        peace.containsMatchIn(fragment) -> "calm"
                        else -> music
                    }
            }
        }
    }
    if (line.hints.keepScene) ambient = scene
    if (line.hints.keepScore) music = score
    if (line.scene in sceneIds || line.scene == "none") ambient = line.scene
    if (line.score in scoreIds || line.score == "none") music = line.score
    if (extra == "none" && isExtra(ambient)) ambient = "none"
    else if (isExtra(extra) && line.scene !in sceneIds) ambient = extra
    return if (ambient == scene && music == score && shot == this.shot) this
    else SceneMix(ambient, music, shot)
}

// Keep offline cues specific. A generic verb or a single genre word is rarely a turning point.
private val themes = listOf(
    Regex("激战正酣|两军交锋|战斗打响|厮杀成一片|短兵相接") to "bg_mb_tempest",
    Regex("阴森诡异|气氛变得诡异|毛骨悚然|不寒而栗") to "bg_depths",
    Regex("两军对垒|大军压境|兵临城下") to "bg_mb_siege",
    Regex("扭转了?战局|战局逆转|反败为胜") to "bg_mb_turn",
    Regex("舰队突围|星舰开火|舰炮齐射") to "bg_mb_rift",
    Regex("夺路狂奔|一路狂奔|穷追不舍") to "bg_chase",
    Regex("凯旋归来|班师回朝") to "bg_mb_triumph",
    Regex("战火平息|硝烟散尽") to "bg_mb_cost",
    Regex("御剑凌空|御剑飞行|腾云驾雾") to "bg_jade",
    Regex("入定修炼|凝神入定|盘膝入定") to "bg_me_cloud_stair",
    Regex("封印骤然破裂|禁制崩塌") to "bg_me_bidden_seal",
    Regex("飞船进入轨道|穿过星云|浩瀚的星海") to "bg_ml_orbit",
    Regex("心动不已|怦然心动|两人相视一笑") to "bg_ml_crush",
    Regex("哄堂大笑|笑得前仰后合") to "bg_ml_mishap",
    Regex("泣不成声|泪如雨下|悲痛欲绝") to "bg_broken",
    Regex("重新踏上旅途|踏上新的旅程") to "bg_ml_return",
)
private val featured = Regex(themes.joinToString("|") { it.first.pattern })

internal class SceneTimeline(private val rawActions: Boolean = false) {
    var cast = ReactionCast.Empty
    var scores: Set<String> = scoreIds
    var expandedAmbience = false
        set(value) {
            if (field == value) return
            field = value
            carry(if (value || seed.scene !in ambienceTags) seed else seed.copy(scene = ""))
        }
    private var effects = EffectLibrary.Empty

    fun useEffects(library: EffectLibrary) {
        if (library === effects) return
        effects = library
        carry(
            if (isExtra(seed.scene) && seed.scene !in library.names) seed.copy(scene = "") else seed
        )
    }

    private var source: List<Cue>? = null
    private val resolved = ArrayList<SceneMix>()
    private val previousTake = mutableMapOf<String, String>()
    private var openingTakes = emptyMap<String, String>()
    private var seed = SceneMix()
    private var current = seed

    fun clear() = carry(SceneMix())

    fun carry(mix: SceneMix, follow: Boolean = false) {
        openingTakes = if (follow) previousTake.toMap() else emptyMap()
        source = null
        resolved.clear()
        previousTake.clear()
        previousTake.putAll(openingTakes)
        seed = mix
        current = seed
    }

    fun last() = current

    fun at(lines: List<Cue>, index: Int, settings: ImmersionSettings): SceneMix {
        if (!settings.enabled || index !in lines.indices) return SceneMix()
        val old = source
        if (lines !== old) {
            var same = 0
            if (old != null) {
                val end = minOf(resolved.size, old.size, lines.size)
                while (same < end) {
                    val a = old[same]
                    val b = lines[same]
                    if (
                        a !== b &&
                            (a.text != b.text ||
                                a.role != b.role ||
                                a.scene != b.scene ||
                                a.score != b.score ||
                                a.hints.keepScene != b.hints.keepScene ||
                                a.hints.keepScore != b.hints.keepScore)
                    )
                        break
                    same++
                }
            }
            if (same < resolved.size) {
                resolved.subList(same, resolved.size).clear()
                previousTake.clear()
                previousTake.putAll(openingTakes)
                for (mix in resolved) effects.families[mix.shot]?.let { previousTake[it] = mix.shot }
            }
            source = lines
        }
        while (resolved.size <= index) {
            val next = (resolved.lastOrNull() ?: seed).advance(lines[resolved.size], effects, expandedAmbience)
            val take = if (!rawActions && next.shot in reactionActions) {
                cast.group(next.shot, lines[resolved.size], effects)
                    ?.let { effects.reaction(it, previousTake) }.orEmpty()
            } else effects.rotate(next.shot, previousTake)
            resolved += if (take == next.shot) next else next.copy(shot = take)
        }
        current = resolved[index]
        fun pick(mode: String, auto: String, allowed: Set<String>) =
            (if (mode == "auto") auto else mode).takeIf { it in allowed }.orEmpty()
        return SceneMix(
            if (settings.extraLoops && settings.scene !in sceneIds && current.scene in effects.names)
                current.scene
            else pick(settings.scene, current.scene, sceneIds),
            if (settings.score.startsWith("usr_m_")) settings.score else pick(settings.score, when {
                current.score in scores -> current.score
                current.score in setOf("bg_depths", "bg_mb_siege", "bg_mb_tempest") -> "tense"
                else -> ""
            }, scores),
            if (settings.effects) current.shot else "",
        )
    }
}
