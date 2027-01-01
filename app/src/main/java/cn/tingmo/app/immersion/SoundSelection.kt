package cn.tingmo.app

/** Only verified local IDs leave the selector. Music is deliberately offered in full. */
internal data class SoundCandidates(
    val shots: List<String>,
    val beds: List<String>,
    val stings: List<String>,
    val hints: Map<String, String>,
)

private val punctuation = Regex("[，。！？；：、,.!?;:\\n]+")
private val particles = Regex("[了着的]")
private val imagined = Regex(
    "没有|并未|未曾|没能|没敢|不敢|不能|不要|禁止|无声|悄无声息|听不到|听不见|" +
        "要是|如果|假如|倘若|本想|本要|差点|仿佛|好像|如同|宛如|回忆|想起|梦见|据说|听说"
)

// Related words supply alternatives. A literal local match always weighs more than a whole genre.
private val families = listOf(
    "步态 脚步 脚下 走进 走来 行步 迈步 踏上 走廊 踱步 足音 靴声 行走 快步",
    "脚步 足音 鞋子 靴子 皮鞋 鞋跟 高跟 裙子 连衣裙 裙摆 女仆 侍女",
    "跑过 奔跑 飞奔 冲下 快跑 狂奔 冲向 冲出 追赶 逃跑",
    "木门 木板 木楼 木桥 木廊 木质 木头 木制",
    "石板 石阶 石子 碎石 砂砾 卵石 砂石 石块 岩石 石头 瓦砾 崩塌 坍塌 滚落",
    "开门 推门 门扉 门轴 房门 门板 门闩 门锁 木门 铁门",
    "衣饰 布料 袖子 衣袖 袍子 长袍 斗篷 衣袍 披风 披肩 衣服 裙摆 服装 衣物",
    "珠宝 首饰 项链 戒指 指环 宝石 玉佩 手镯 饰品",
    "纸笔 信封 信件 书页 翻书 文件 卷轴 纸张 书本 书册 账册",
    "饮食 茶杯 喝茶 茶壶 喝酒 酒杯 茶碗 倒茶 瓷杯",
    "备餐 锅铲 厨房 炒菜 油锅 切菜 烹调 后厨",
    "剑锋 刀锋 拔剑 出鞘 抽刀 亮剑 长剑 利剑 兵刃 挥剑 刀刃 大剑 斩击 骑士 剑柄",
    "金属 铁链 铁索 锁链 铠甲 铠胄 甲胄 盔甲 甲片 甲叶 护甲",
    "盾牌 巨盾 挡下 格挡 盾面 剑盾 盾阵 招架",
    "骑士 战马 马蹄 马匹 骑兵 马车 马鞍 马背 骏马",
    "弓弦 箭矢 抽箭 箭雨 箭头 弓箭 放箭 射箭 弩箭",
    "军队 军阵 行军 士兵 大军 战场 队伍 军号 战鼓 对垒 冲锋 部队",
    "火炮 炮击 炮弹 炮火 爆炸 轰炸 炸响 弹坑 手雷 弹片 战壕",
    "武器 枪械 子弹 枪栓 枪机 枪膛 上膛 弹匣 拉栓 射击 连发 扫射",
    "丧尸 尸群 尸潮 感染者 活尸 变异体 嘶吼 低嘶 扑咬 徘徊",
    "提示音 系统通知 消息弹窗 系统提示 滴声 叮咚 扫码 支付 收款",
    "游戏 玩家 副本 道具 拾取 掉落 升级 等级 装备 经验 技能 属性 面板 任务 奖励",
    "校园 教室 上课 下课 操场 老师 黑板 课桌 学校 走廊 铃声 粉笔",
    "拖动 挪开 挪动 搬动 课桌 桌椅 椅子 桌子 凳子",
    "落石 碎石 石头 石子 石块 落地 坠地 弹跳 摔落 滚落",
    "铁链 锁链 拖着 拖行 链条 脚镣 铁索",
    "护罩 屏障 破裂 粉碎 炸开 崩碎 结界 裂开",
    "厮杀 击中 击退 打斗 击倒 交锋 重踢 拳头 拳击 拳砸 一拳 掌击 踢出",
    "传送 瞬移 闪现 瞬身 空间撕裂 移形 凭空消失 瞬间移动 转移魔法 位移魔法",
    "魔法 法术 魔力 法阵 咒语 咒术 术式 施法 召唤 法杖 结界 诅咒 魔导",
    "魔法 法术 施法 法阵 魔力 传送 瞬移 闪现 法器 魔法道具",
    "骷髅 骸骨 不死 亡灵 幽魂 怨灵 骨骼 鬼魂",
    "恶龙 巨龙 龙吟 龙翼 龙息 飞龙 龙族",
    "灵气 真气 修士 修炼 灵力 灵兽 灵剑 飞剑 道法 仙人 御剑 渡劫 丹田",
    "火焰 火光 火球 烈火 火把 炉火 篝火 燃起 燃烧 点燃",
    "雷鸣 雷声 闷雷 霹雳 炸雷 闪电 落雷 雷电 雷霆",
    "下雨 雨声 雨夜 雨幕 雨水 大雨 细雨 暴雨 雨滴 雨中 雨点",
    "枝叶 森林 树林 林间 林中 树丛 草丛 枯叶 树叶",
    "河水 河岸 溪水 小溪 水流 溪流 河流 水面",
    "船舱 甲板 海浪 潮水 海边 海面 海潮 港口 码头",
    "枪响 枪口 枪声 开枪 射击 步枪 手枪 扳机 子弹 弹壳",
    "星舰 太空 星际 飞船 战舰 舰桥 舱门 气闸 舰队 舰体 星球 跃迁",
    "机甲 动力 装甲 机械 引擎 机器人 齿轮 电机 机组",
    "列车 火车 站台 车厢 地铁 铁路 车站 候车",
    "轿车 汽车 车流 公路 车内 车门 轮胎 刹车 油门 开车",
    "病房 医院 护士 医生 急救 监护 抢救 担架",
    "监控 证据 取证 物证 侦查 安防 警察 警戒 嫌疑",
    "危机 紧张 危局 危险 威压 逼近 屏息 屏住 心跳 心脏 迫近 闷鼓",
    "惊悚 诡异 可怕 寒意 阴森 惊魂 幽影 恐惧 颤抖 背后 毛骨悚然",
    "谜团 谎言 真相 反转 秘密 隐瞒 谜底 疑点 揭开 线索 暴露",
    "重逢 故人 相遇 释然 惊喜 温暖 相拥 拥抱 笑容 信任",
    "分别 离别 永别 追忆 眼泪 悲伤 失去 哭泣 噩耗 作别 失望",
    "轻喜剧 滑稽 尴尬 好笑 大笑 笑话 误会 糟糕 狼狈",
    "酒馆 酒吧 酒肆 小酒馆 大堂 酒楼 客栈 酒客 江湖",
    "市井 市集 市场 闹市 集市 摊贩 叫卖 人流 商贩 赶集",
    "战场 战壕 枪声 炮火 交战 冲锋 战斗 轰炸 阵地",
    "皇宫 王宫 大殿 宫廷 宴席 晚宴 宴会 舞会 宫殿",
    "山门 仙门 宗门 修士 演武场 道场 修行 修炼",
    "小区 住宅 居民楼 楼下 街坊",
).map { it.split(' ') }

private val atmosphere = listOf(
    listOf("寂静", "冷清", "空荡", "清冷", "无人", "打烊", "稀少", "空旷", "转静", "安静", "散市", "散去"),
    listOf("热闹", "喧声", "嘈杂", "喧闹", "人群", "熙攘", "笑声", "欢呼", "拥挤", "喧哗", "挤满", "鼎沸"),
    listOf("杀机", "压抑", "戒备", "诡异", "紧张", "对峙", "阴森", "危险", "不安", "急迫", "战备", "警报"),
    listOf("清晨", "天亮", "黎明", "早晨", "拂晓", "晨曦", "早市", "清早", "晨光"),
    listOf("深夜", "半夜", "夜半", "午夜", "夜深"),
    listOf("傍晚", "薄暮", "黄昏", "晚霞", "日落"),
)

// An isolated verb cannot establish a specialised setting. Exact aliases still win in a
// mixed-genre chapter, e.g. an aircraft suddenly appearing in a historical narrative.
private val settings = listOf(
    "工业与机械 科幻与机械 星际与未来 机甲 装甲 舰队 飞船 星际 宇宙 机器 科技 系统 模拟 电脑 机房 引擎 动力 工厂 机械 激光 电力 信号 无人机",
    "铁路 港口 航空 交通与旅途 公路与骑行 铁路 地铁 汽车 公路 飞机 机场 机舱 航班 车站 车厢 轮船 海港 轮胎 机车 列车 轿车 甲板",
    "医院与救援 医院 病房 监护仪 医生 护士 消防 救护 病床 医疗 急救 器械",
    "侦查与安防 警察 警官 警局 监控 安防 侦查 门禁 防暴 手铐 录音 警报 摄像",
    "球场与竞技 球赛 运动 场馆 体育 竞技 比赛 球场 球馆 球拍 训练场",
    "备餐与烹调 厨房 后厨 菜刀 烹饪 厨师 美食 做饭 炒菜 蔬菜 锅铲 食材",
    "市集 集市 市场 商贩 摊贩 商店 菜市 购物 顾客 超市 收银 商品 商场 店铺",
    "棋盘 棋牌 麻将 扑克 玩牌 赌局 赌桌 纸牌 赌场 骰子 筹码",
    "洗衣 空调 电视 电扇 打印 键盘 鼠标 电话 电梯 电器 马达 电动 办公室",
    "校园 教室 学园 学校 学院 操场 上课 下课 课桌 放学 老师 同学 课堂 课间 学生 考场",
    "酒馆 酒楼 酒肆 客栈 客店 酒吧 旅店 茶楼 酒客 酒坊 饭馆",
    "星舰 舰桥 舰队 宇宙 飞船 太空 舱外 机甲 战舰 航天 机库 星际 星港 轨道站 科幻实验",
    "手枪 步枪 枪械 近现代枪声 枪口 枪声 开枪 枪响 弹道 子弹 弹壳 弹匣 弹夹 拉栓 枪栓 机枪 扳机 火枪 枪弹 枪击 枪火 开火 扫射",
    "战壕 坦克 装甲车 军用车辆 炮兵 火炮 炮火 轰炸 空袭 炮弹 手雷 地雷 机枪 枪火 战机",
    "王宫 皇宫 宫廷 宫殿 国王 皇帝 大殿 百官 上朝 殿内 宫宴",
    "宗门 山门 修士 修炼 仙门 洞府 仙人 剑宗 修真 仙山 道场",
    "弹珠 玻璃珠 玻璃球",
    "丧尸 尸潮 尸群 活尸 感染者 僵尸 怪物 变异体",
    "系统与游戏 游戏 玩家 系统提示 等级 经验值 经验点 属性 物品栏 技能 装备栏 冷却 升级 副本 掉落 角色面板 提示音 抽卡 面板 扫码 付款 交易",
).map { it.split(' ') }

private val everyday = setOf(
    "脚步", "小步快跑", "脚步远去", "奔跑急停", "落地", "身体摔倒", "踉跄后退", "拂袖",
    "敲门", "推门", "关门", "门轴吱呀", "纸张摩擦", "翻书", "衣袍猎猎", "木椅落座",
    "拖动椅子", "拍打肩膀", "倒水", "倒茶", "茶杯落桌", "玻璃碎裂", "手指轻叩桌面",
    "雨夜", "窗外雨声", "海浪", "风声", "林间", "夜虫", "篝火", "溪流", "广场人群",
    "暗鼓逼近", "闷鼓三击", "如释重负", "凝神一刻", "惊讶反弹", "心跳加压", "疑点乍现",
    "诡异八音盒", "危局骤紧", "奇景初现", "琴弦对峙", "决断三鼓", "噩耗余波", "退路已断",
    "故人归来", "一线生机", "无言作别", "意外惊喜", "冷场三拨", "绝地反击",
)

private class ChapterWords(parts: List<String>) {
    // A material and an action reinforce one another only within a clause, never across scenes.
    private val clauses = mutableMapOf<String, MutableList<Int>>()
    private val texts = parts.map { it.replace(particles, "") }
    val related = families.filter { group -> group.any { word -> parts.any { word in it } } }
    private val absent = settings.filterNot { group -> group.any { word -> parts.any { word in it } } }

    fun unsupported(name: String, category: String) =
        absent.any { group -> group.any { it in name || it in category } }

    fun mentions(term: String) = term.length >= 2 && term.take(2) in clauses

    // Score the mood of the specific place, not every mood mentioned in a long chapter.
    fun ambienceFit(name: String, detail: String, words: List<String>): Int {
        // A trigger can mention a contrasting mood. Prefer what the recording sounds like.
        val moods = atmosphere.filter { group -> group.any { it in name || it in detail } }
        if (moods.isEmpty()) return 0
        val near = mutableSetOf<Int>()
        for (group in related) {
            if (group.none { term -> words.any { term in it } }) continue
            for (term in group) {
                val indices = clauses[term.take(2)] ?: continue
                for (i in indices) if (term in texts[i]) near.add(i)
            }
        }
        if (near.isEmpty()) return 0
        fun nearby(group: List<String>) = near.any { i ->
            (maxOf(i - 1, 0)..minOf(i + 1, texts.lastIndex)).any { j -> group.any { it in texts[j] } }
        }
        return when {
            moods.any(::nearby) -> 54
            atmosphere.any(::nearby) -> -16
            else -> 0
        }
    }

    init {
        for ((i, text) in texts.withIndex()) {
            for (p in 1 until text.length) {
                val matches = clauses.getOrPut(text.substring(p - 1, p + 1)) { mutableListOf() }
                if (matches.lastOrNull() != i) matches.add(i)
            }
        }
    }

    /** Exact alias, or the strongest co-occurrence of distinct character pairs in one clause. */
    fun match(words: List<String>, frequency: Map<String, Int>): Int {
        val votes = mutableMapOf<Int, Int>()
        val found = mutableSetOf<String>()
        for (raw in words) {
            val term = raw.replace(particles, "")
            if (term.length < 2) continue
            for (p in 1 until term.length) {
                val pair = term.substring(p - 1, p + 1)
                val lines = clauses[pair] ?: continue
                if (p == 1 && lines.any { term in texts[it] }) return 100 + term.length
                // A pair such as “发出” occurs in dozens of unrelated descriptions.
                val weight = (18 - (frequency[pair] ?: 0)).coerceIn(0, 16)
                if (weight > 0 && found.add(pair))
                    for (line in lines) votes[line] = (votes[line] ?: 0) + weight
            }
        }
        return minOf(votes.values.maxOrNull() ?: 0, 80)
    }
}

internal class SoundSelection(
    private val effects: EffectLibrary,
    private val ambience: Map<String, String>,
    private val ambienceTags: Map<String, List<String>> = emptyMap(),
) {
    private data class Candidate(val id: String, val group: String, val score: Int, val keep: Boolean)

    private val pairFrequency = buildMap<String, Int> {
        for ((id, name) in effects.automaticNames + ambience) {
            val distinct = mutableSetOf<String>()
            for (raw in listOf(name, effects.descriptions[id].orEmpty()) + tags(id)) {
                val term = raw.replace(particles, "")
                for (p in 1 until term.length) distinct.add(term.substring(p - 1, p + 1))
            }
            for (pair in distinct) put(pair, (get(pair) ?: 0) + 1)
        }
    }

    fun select(
        lines: List<String>,
        preferred: Set<String> = emptySet(),
        recent: List<String> = emptyList(),
    ): SoundCandidates {
        val all = lines.flatMap { it.split(punctuation) }.filter { it.isNotBlank() }
        val (unlikely, present) = all.partition { imagined.containsMatchIn(it) }
        val physical = ChapterWords(present)
        val emotion = if (unlikely.isEmpty()) physical else ChapterWords(all)
        val omitted = unlikely.joinToString("\n")
        val frequency = recent.groupingBy { it }.eachCount()
        val hints = mutableMapOf<String, String>()

        fun pick(names: Map<String, String>, minimum: Int, maximum: Int, mood: Boolean = false): List<String> {
            val dictionary = if (mood) emotion else physical
            val repeated = names.values.groupingBy { it }.eachCount()
            val sorted = names.mapNotNull { (id, name) ->
                val words = listOf(name) + tags(id)
                val relevance = dictionary.match(words, pairFrequency)
                if (!mood && relevance < 100 && words.any { it in omitted }) return@mapNotNull null
                val category = effects.categories[id].orEmpty()
                if (!mood && relevance < 100 && id !in preferred &&
                    dictionary.unsupported(name, category) && (id in effects.loops || !dictionary.mentions(name)))
                    return@mapNotNull null
                val details = effects.descriptions[id].orEmpty()
                val acoustic = if (details.isBlank()) 0 else
                    dictionary.match(listOf(details.substringBefore("，非")), pairFrequency).coerceAtMost(36) / 2
                val description = words.joinToString("|") + "|" + details
                val themes = dictionary.related.fold(0) { weight, group ->
                    weight + when {
                        group.any { it in name } -> 18
                        group.any { it in description } -> 9
                        else -> 0
                    }
                }
                val keep = relevance >= 100 || id in preferred || name in everyday
                val noun = if (dictionary.mentions(name)) 18 else 0
                val place = if (id in effects.loops) dictionary.ambienceFit(name, details, words) else 0
                val score = relevance + acoustic + place + minOf(themes, 48) + noun +
                    (if (id in preferred) 32 else 0) + (if (name in everyday) 4 else 0) -
                    minOf(3, frequency[id] ?: 0) * 3
                Candidate(id, category.ifBlank { id.substringBefore('_') }, score, keep)
            }.sortedWith(compareByDescending<Candidate> { it.score }.thenBy { it.id })
                .distinctBy { effects.families[it.id] ?: it.id }

            // Keep concrete mentions, carryovers and general-purpose sounds. Spread the remaining
            // slots between categories, so a single fight cannot crowd out a later quiet scene.
            val limit = sorted.count { it.keep || it.score >= 14 }.coerceIn(minimum, maximum)
            val chosen = linkedSetOf<String>()
            for (item in sorted) if (item.keep && chosen.size < limit) chosen.add(item.id)
            val groups = mutableMapOf<String, Int>()
            for (item in sorted) {
                if (chosen.size >= limit) break
                if (item.id in chosen || (item.score <= 0 && !mood)) continue
                val used = groups[item.group] ?: 0
                if (used < limit / 4) {
                    chosen.add(item.id)
                    groups[item.group] = used + 1
                }
            }
            for (item in sorted) {
                if (chosen.size >= limit) break
                if (item.score > 0 || mood || names.size <= minimum) chosen.add(item.id)
            }
            val result = sorted.map { it.id }.filter { it in chosen }
            for (id in result) {
                val name = names.getValue(id)
                val detail = effects.descriptions[id]
                if (detail != null && detail != name && detail != effects.categories[id]) {
                    hints[id] = detail.take(14)
                } else if (repeated.getValue(name) > 1 || (mood && name.length <= 4)) {
                    tags(id).firstOrNull { it.length in 2..10 && name !in it && it !in name }
                        ?.let { hints[id] = it }
                }
            }
            return result
        }

        val actions = effects.automaticNames.filterKeys { it !in effects.loops && it !in effects.stings }
        val beds = ambience + effects.names.filterKeys { it in effects.loops }
        val stings = effects.names.filterKeys { it in effects.stings }
        return SoundCandidates(pick(actions, 80, 150), pick(beds, 15, 30), pick(stings, 30, 50, true), hints)
    }

    private fun tags(id: String) = effects.tags[id] ?: ambienceTags[id].orEmpty()
}
