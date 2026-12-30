// The editor, Web Audio player and offline exporter share narration anchors.
// Store fractions, never playback timestamps, so a retake can change the duration.
const quoted = /“[^”]*(?:”|$)|「[^」]*(?:」|$)|『[^』]*(?:』|$)|"[^"]*(?:"|$)/g
const imagined =
  /要是|如果|仿佛|犹如|好像|宛如|恍若|想起|回想|记得|回忆|梦见|梦到|那年|曾经|当年|小时候|昨天|明天|预报|但愿|似乎|说起|听说|想象|就像|希望|担心|据说|要下雨/
const uncertain =
  /没有|并未|未曾|没能|没敢|(?<![识特分告区别离个])别(?!人)|不要|不可|禁止|不能|不敢|不想|差点|差一点|打算|正要|准备|将要|想要|试图|还没|早已|那一次|命令|要求|不曾|从未|请你|愿意|要不要/
const quiet =
  /一片寂静|万籁俱寂|鸦雀无声|归于平静|四周静了下来|一切都?安静了|场景切换|翌日|次日|几天后|多年后|第二天|次晨/
const negative = /没有|并未|并没|不是|听不见|听不到|不曾|没下|不会|不像|从未|哪有|不下|停止|消失/
const rain =
  /雨夜|雨幕|雨中|雨水|雨声|雨丝|雨点|雨滴|大雨|小雨|暴雨|细雨|骤雨|下着雨|下起了?雨|雨(还|仍|正|越|一直|已经|下|打|落|淅|哗)|雷雨|倾盆|瓢泼/
const rainStops =
  /雨(终于|已经?|渐渐|也|总算|完全|慢慢)?(停|止|过天晴|歇|散去)|不再下雨|雨声(消失|停|渐弱)|天(色)?放晴|雨过天晴/
const inside =
  /窗外|窗玻璃|屋檐|屋内|屋里|室内|房间里|隔着窗|敲打着?窗|拍打着?窗|打在窗|敲窗|打在玻璃/
const shelter =
  /(走|跑|冲|躲|回|钻|跨|踏|进)(进|入|到|了|回)?了?(小?屋|房间|房内|室内|酒馆|旅店|客栈|店里|商店|车里|车内|咖啡馆|大厅)|关上了?窗/
const outdoors =
  /(走出|跑出|冲出|离开)了?(房间|屋|酒馆|店|客栈|室内|大门)|来到街上|回到街上|雨中|雨幕|冒着|淋着|淋湿|冲进雨/
const endLoop =
  /熄灭|停止运转|停转|关停|关闭引擎|引擎关闭|引擎熄火|无人机降落|退出跃迁|脱离超空间|离开了?(山洞|洞穴|地牢|河边|溪边|沙漠|城市|街道|长街|广场|沼泽|隧道|地铁|冰原|反应堆)|走出了?(山洞|洞穴|地牢|人群|沼泽|隧道|地铁)|篝火熄|雨停了|风沙停|风暴平息|反应堆停机|列车停下|人群散去|议论声停|军队远去|队伍走远|脚步声渐远/

const themes = [
  [/激战正酣|两军交锋|战斗打响|厮杀成一片|短兵相接/, 'bg_mb_tempest'],
  [/阴森诡异|气氛变得诡异|毛骨悚然|不寒而栗/, 'bg_depths'],
  [/两军对垒|大军压境|兵临城下/, 'bg_mb_siege'],
  [/扭转了?战局|战局逆转|反败为胜/, 'bg_mb_turn'],
  [/舰队突围|星舰开火|舰炮齐射/, 'bg_mb_rift'],
  [/夺路狂奔|一路狂奔|穷追不舍/, 'bg_chase'],
  [/凯旋归来|班师回朝/, 'bg_mb_triumph'],
  [/战火平息|硝烟散尽/, 'bg_mb_cost'],
  [/御剑凌空|御剑飞行|腾云驾雾/, 'bg_jade'],
  [/入定修炼|凝神入定|盘膝入定/, 'bg_me_cloud_stair'],
  [/封印骤然破裂|禁制崩塌/, 'bg_me_bidden_seal'],
  [/飞船进入轨道|穿过星云|浩瀚的星海/, 'bg_ml_orbit'],
  [/心动不已|怦然心动|两人相视一笑/, 'bg_ml_crush'],
  [/哄堂大笑|笑得前仰后合/, 'bg_ml_mishap'],
  [/泣不成声|泪如雨下|悲痛欲绝/, 'bg_broken'],
  [/重新踏上旅途|踏上新的旅程/, 'bg_ml_return'],
  [
    /杀机(四伏|毕露)|屏住了?呼吸|气氛(骤然|突然|陡然)?(紧张|凝固)|千钧一发|危机四伏|剑拔弩张/,
    'tense',
  ],
  [/紧紧(地)?(拥抱|相拥|抱住)|久别重逢|热泪盈眶|温柔地(拥抱|抚摸|抱住)/, 'tender'],
  [/静谧的(夜|月|清晨)|岁月静好|安详地(入睡|睡去)|宁静的清晨|心中一片宁静/, 'calm'],
]

function changeScene(part, scene, bed) {
  const raining = scene === 'rain' || scene === 'window_rain'
  if (quiet.test(part)) return ''
  if (/(风声?|虫鸣|虫声|鸟鸣|海浪声)(渐渐|终于|也|慢慢)?(停|消失|止|平息)/.test(part))
    return raining ? scene : ''
  if (rainStops.test(part) && raining) return ''
  if (negative.test(part)) return scene
  if (bed && bed.id !== 'rain' && bed.id !== 'window_rain') return bed.id
  const entered = shelter.test(part)
  if (rain.test(part) || bed)
    return entered || inside.test(part) || (scene === 'window_rain' && !outdoors.test(part))
      ? 'window_rain'
      : 'rain'
  if (entered) return raining ? 'window_rain' : ''
  if (outdoors.test(part) && raining) return 'rain'
  if (
    /潮水(涌|拍|涨)|海浪|浪涛声|海潮声|浪花拍|海风拂|海风吹|海面上|站在海边|来到海边|踏上沙滩/.test(
      part,
    )
  )
    return 'sea'
  if (/狂风|风声(呼啸|呜咽)|大风(刮|呼)|寒风(呼啸|凛冽)|刮起了?风/.test(part)) return 'wind'
  if (
    /走进了?(森林|树林|林间)|林中鸟鸣|鸟鸣声|林间传来|鸟儿(鸣叫|啼叫)|鸟鸣(阵阵|此起彼伏)/.test(
      part,
    )
  )
    return 'forest'
  if (/虫鸣|虫声|蟋蟀(在叫|声|鸣叫|唧唧)|蝉鸣/.test(part)) return 'night'
  return scene
}

// Anchor at the first specific trigger. Avoid scanning all ~2,000 sounds per sentence.
function vocabulary(assets) {
  const buckets = new Map()
  for (const asset of assets) {
    if (asset.kind === 'music') continue
    for (const tag of asset.tags || []) {
      if (!tag) continue
      if (!buckets.has(tag[0])) buckets.set(tag[0], [])
      buckets.get(tag[0]).push({ tag, asset })
    }
  }
  for (const row of buckets.values()) row.sort((a, b) => b.tag.length - a.tag.length)
  return (part, actual) => {
    let bed, hit
    for (let i = 0; i < part.length && (!bed || !hit); i++) {
      const row = buckets.get(part[i])
      if (!row) continue
      for (const { tag, asset } of row) {
        if (!part.startsWith(tag, i)) continue
        if (asset.kind === 'beds') {
          if (actual) bed ??= asset
        } else if (!hit) {
          // Some exact sting phrases contain a negative themselves.
          if (!actual) {
            if (asset.kind !== 'stings') continue
            const rest = part.replace(tag, '')
            if (imagined.test(rest) || uncertain.test(rest)) continue
          }
          hit = { asset, at: i }
        }
      }
    }
    return { bed, hit }
  }
}

// Resolve variants once in narration order. Seeking, replay and export never reroll.
export function rotateTakes(events, assets, memory = {}) {
  const groups = new Map(),
    families = new Map()
  for (const { kind, id, family } of assets) {
    if (kind !== 'shots' || !family) continue
    if (!groups.has(family)) groups.set(family, [])
    groups.get(family).push(id)
    families.set(id, family)
  }
  const previous = new Map(Object.entries(memory.lastTakes || {}))
  for (const id of memory.recent || []) {
    const family = families.get(id)
    if (family && !previous.has(family)) previous.set(family, id)
  }
  return events.map((event) => {
    const family = families.get(event.id)
    if (!family || event.manual || event.kind !== 'shots') return event
    const variants = groups.get(family)
    const last = variants.indexOf(previous.get(family))
    const id = last < 0 ? event.id : variants[(last + 1) % variants.length]
    previous.set(family, id)
    return id === event.id ? event : { ...event, id }
  })
}

const anchor = (kind, id, line = 1, fraction = 0) => ({
  kind,
  id,
  line,
  fraction,
  offset: 0,
  span: 0,
  depth: 1,
})

export function localPlan(cues, assets, memory = {}) {
  if (!cues.length || !assets.length) return []
  const byId = new Map(assets.map((asset) => [asset.id, asset]))
  const match = vocabulary(assets)
  const events = []
  let scene = byId.get(memory.scene)?.kind === 'beds' ? memory.scene : ''
  let score = byId.get(memory.score)?.kind === 'music' ? memory.score : ''
  let playingBed = '',
    playingScore = ''
  for (const [index, cue] of cues.entries()) {
    const line = index + 1
    const text = cue.text || ''
    const savedScene = scene,
      savedScore = score
    let shot
    if (!cue.role || cue.role === '旁白') {
      // Preserve string indices even across quoted dialogue.
      const narration = text.replace(quoted, (quote) => ' '.repeat(quote.length))
      for (const fragment of narration.matchAll(/[^，。！？；\n,!?;]+/g)) {
        const part = fragment[0]
        const actual = !imagined.test(part) && !uncertain.test(part)
        const { bed, hit } = match(part, actual)
        if (!shot && hit)
          shot = anchor(hit.asset.kind, hit.asset.id, line, (fragment.index + hit.at) / text.length)
        if (imagined.test(part)) continue
        if (actual && endLoop.test(part) && byId.get(scene)?.pack === 'effects') scene = ''
        if (!actual && !rainStops.test(part)) continue
        const next = changeScene(part, scene, bed)
        if (!next || byId.get(next)?.kind === 'beds') scene = next
        else if (next === 'window_rain' && byId.has('rain')) scene = 'rain'
        if (negative.test(part)) continue
        if (
          quiet.test(part) ||
          /松了(一)?口气|如释重负|危机解除|危险过去|放松下来|恢复平静/.test(part)
        ) {
          score = ''
        } else {
          const theme = themes.find(([rule]) => rule.test(part))?.[1]
          if (byId.get(theme)?.kind === 'music') score = theme
          else if (
            ['bg_depths', 'bg_mb_siege', 'bg_mb_tempest'].includes(theme) &&
            byId.has('tense')
          )
            score = 'tense'
        }
      }
    }
    const hints = cue.hints || cue
    if (hints.keepScene) scene = savedScene
    if (hints.keepScore) score = savedScore
    if (hints.scene === 'none') scene = ''
    else if (byId.get(hints.scene)?.kind === 'beds') scene = hints.scene
    if (hints.score === 'none') score = ''
    else if (byId.get(hints.score)?.kind === 'music') score = hints.score

    if (scene !== playingBed) events.push(anchor('beds', scene, line))
    if (score !== playingScore) events.push(anchor('music', score, line))
    if (shot) events.push(shot)
    playingBed = scene
    playingScore = score
  }
  // A local cue belongs to the moment that prompted it. If the first
  // dramatic turn is later, keep the preceding narration on the quiet theme.
  const first = events.find((event) => event.kind === 'music')
  if (first?.line > 1 && first.id !== 'calm' && byId.has('calm'))
    events.unshift(anchor('music', 'calm'))
  return rotateTakes(events, assets, memory)
}

const clamp = (v, high) => Math.min(high, Math.max(0, Number.isFinite(v) ? v : 0))

export function soundTimeline(cues, assets, events, settings = {}) {
  const {
    pureVoice,
    scene,
    score,
    effects,
    sceneVolume = 0.14,
    scoreVolume = 0.08,
    effectsVolume = 0.5,
  } = settings
  if (pureVoice || (!scene && !score && !effects) || !cues.length || !assets.length) return []
  const byId = new Map(assets.map((asset) => [asset.id, asset]))
  const starts = [],
    durations = []
  let end = 0
  for (const cue of cues) {
    starts.push(end)
    const duration =
      Number.isFinite(cue.durationMs) && cue.durationMs > 0
        ? cue.durationMs
        : 250 + (cue.speech || cue.text || '').length * 210
    durations.push(duration)
    end += duration + Math.max(0, Number(cue.pauseMs) || 0)
  }

  const timed = []
  for (const event of events) {
    const { kind, id, line, fraction = 0, offset = 0 } = event
    if (!Number.isInteger(line) || line < 1 || line > starts.length) continue
    const hit = kind === 'shots' || kind === 'stings'
    if (
      !(hit ? effects : kind === 'beds' ? scene === 'auto' : kind === 'music' && score === 'auto')
    )
      continue
    if (id ? byId.get(id)?.kind !== kind : hit || id !== '') continue
    const start = starts[line - 1]
    const atMs = Math.max(
      hit ? start : 0,
      start +
        Math.floor(clamp(fraction, 1) * durations[line - 1]) +
        (Number.isFinite(offset) ? offset : 0),
    )
    if (atMs < end) timed.push({ ...event, atMs })
  }
  timed.sort((a, b) => a.atMs - b.atMs)
  const first = timed.find((event) => event.kind === 'music')
  const defaultMusic =
    byId.get('calm')?.kind === 'music' ? 'calm' : assets.find((asset) => asset.kind === 'music')?.id
  // 1.7 keeps a musical bed under the entire chapter, including the opening
  // before the first directed change. Fixed choices always supersede the plan.
  if (score && score !== 'auto' && byId.get(score)?.kind === 'music')
    timed.unshift({ ...anchor('music', score), atMs: 0 })
  else if (score === 'auto' && first) first.atMs = 0
  else if (score === 'auto' && defaultMusic)
    timed.unshift({ ...anchor('music', defaultMusic), atMs: 0 })
  if (scene && scene !== 'auto' && byId.get(scene)?.kind === 'beds')
    timed.unshift({ ...anchor('beds', scene), atMs: 0 })
  timed.sort((a, b) => a.atMs - b.atMs)

  const result = [],
    loops = new Map()
  let lastHit = -Infinity
  for (const event of timed) {
    const { kind, atMs, manual, depth = 1, span = 0 } = event
    let { id } = event
    const hit = kind === 'shots' || kind === 'stings'
    const volume = hit ? effectsVolume : kind === 'music' ? scoreVolume : sceneVolume
    const gain =
      clamp(volume, 1) *
      ([0, 1, 0.85, 0.6, 0.38][depth] || 1) *
      (kind === 'beds' && scene === 'auto' ? 0.64 : 1)
    if (!gain) continue
    let endMs = end
    if (hit) {
      if (!manual && atMs - lastHit < 1500) continue
      lastHit = atMs
      endMs = Math.min(
        end,
        atMs + (span > 0 ? span : Math.round(byId.get(id).seconds * 1000) || 850),
      )
    } else {
      if (kind === 'music') id ||= defaultMusic
      const last = loops.get(kind)
      if (kind === 'beds' && span > 0) endMs = Math.min(end, atMs + span)
      if (last && last.id === id && last.gain === gain && last.endMs >= atMs) {
        last.endMs = endMs
        continue
      }
      if (last) last.endMs = Math.min(last.endMs, atMs)
      if (!id) {
        loops.delete(kind)
        continue
      }
    }
    const item = { ...event, id, endMs, gain }
    if (!hit) loops.set(kind, item)
    result.push(item)
  }
  return result.filter((item) => item.endMs > item.atMs)
}
