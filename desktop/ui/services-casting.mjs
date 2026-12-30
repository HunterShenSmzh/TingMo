import { narratorVoice } from './services-routes.mjs'
import { voiceParameters, voiceSpec } from './services-custom.mjs'
import { matchReaders } from './services-casting-pins.mjs'

const prefix = '在线 · '
const ranks = ['旁白', '主角', '配角', '客串']
const stock = {
  Chinese: '风停了，我们收拾好桌上的书，一起去车站吧。到了以后我再告诉你下一班车的时间。',
  Japanese: '朝の空気が気持ちいいですね。本を持って、一緒に駅まで歩きましょう。',
  English: 'The train is nearly here. Take your books and we can walk to the station.',
  Korean: '아침 바람이 시원하네요. 책을 챙겨서 천천히 역까지 걸어가요.',
  French: 'Le train arrive bientôt. Prenons nos livres et allons à la gare à pied.',
  German: 'Der Zug kommt bald. Nehmen wir die Bücher und gehen zum Bahnhof.',
  Russian: 'Утром было тихо. Мы взяли книги и не спеша пошли к станции.',
  Spanish: 'Ya viene el tren. Vamos a recoger los libros y a caminar hasta la estación.',
}
const clean = (v, max) =>
  typeof v === 'string'
    ? v
        .replace(/[\p{Cc}]/gu, ' ')
        .trim()
        .slice(0, max)
        .toWellFormed()
    : ''
const gender = (s) =>
  /^(女|女声|女性|female)$/i.test(s) ? 2 : /^(男|男声|男性|male)$/i.test(s) ? 1 : 0
const age = (s) =>
  [
    /child|儿童|孩童/i,
    /juvenile|teen|少年|少女/i,
    /adult|青年|成年|年轻/i,
    /middle|中年/i,
    /elder|老年|老人/i,
  ].findIndex((re) => re.test(s))
const qualities = [
  /温柔|柔和|轻柔|温和|暖|治愈|亲切|gentle|warm|soft/i,
  /低沉|深沉|浑厚|磁性|厚重|低音|deep|bass/i,
  /清亮|明亮|清澈|清脆|甜美|甜润|清甜|clear|sweet|bright/i,
  /冷淡|冷静|疏离|清冷|克制|冷酷|理性|cool|cold/i,
  /稳重|沉稳|平静|平和|成熟|可靠|calm|steady|mature/i,
  /阳光|元气|活泼|热情|俏皮|开朗|轻快|lively|energetic/i,
  /童稚|可爱|稚嫩|天真|奶音|cute|child/i,
  /粗犷|沙哑|沧桑|嘶哑|烟嗓|raspy|husky/i,
  /大气|严肃|威严|强势|坚毅|有力|powerful|serious/i,
  /慵懒|轻声|低语|气声|轻缓|呢喃|whisper/i,
  /解说|旁白|有声书|讲述|narration|audiobook/i,
  /配音|角色|广播剧|戏剧|audio_drama|character_dubbing/i,
]
function score(actor, voice) {
  const g = gender(actor.gender),
    v = gender(voice.gender),
    a = age(actor.age),
    b = age(voice.age)
  const style = (actor.style || '') + ' ' + (actor.manner || '')
  const profile = voice.name + ' ' + voice.tags
  let points = !g ? 0 : g === v ? 300 : v ? -600 : 60
  if (a >= 0 && b >= 0) points += a === b ? 100 : -24 * Math.abs(a - b)
  if (voice.zh === true) points += 80
  else if (voice.zh === false) points -= 240
  points += voice.accent === 'standard-mandarin' ? 25 : voice.accent ? -38 : 0
  points += qualities.filter((pattern) => pattern.test(style) && pattern.test(profile)).length * 38
  if (actor.style && profile.includes(actor.style)) points += 28
  if (actor.role === '旁白' && qualities[10].test(profile)) points += 100
  if (actor.role !== '旁白' && qualities[11].test(profile)) points += 20
  return points
}
export function assignPublic(actors, pool, reserved = []) {
  const used = new Set(reserved)
  return actors.map((actor) => {
    let best,
      max = -Infinity
    for (const item of pool) {
      if (
        !item?.id ||
        item.hidden ||
        item.personal ||
        item.private ||
        (item.status && item.status !== 'ACTIVE') ||
        used.has(item.id)
      )
        continue
      const weight = score(actor, item)
      if (weight > max) {
        best = item
        max = weight
      }
    }
    if (!best) throw new Error('独立公用音色不足，请为「' + actor.role + '」手动选声。')
    used.add(best.id)
    return { actor, id: best.id, label: best.name }
  })
}
function rank(actor, appearances) {
  if (actor.role === '旁白') return 0
  const exact = ranks.indexOf(actor.priority)
  return exact > 0 ? exact : actor.lead || appearances >= 5 ? 1 : appearances >= 2 ? 2 : 3
}
function mode(policy, actor) {
  if (policy.mode !== 'design') return policy.mode
  return [policy.narrator, 'design', policy.support, policy.guest][actor.rank]
}

export function voiceContext(actor, cues) {
  const names = new Set([actor.role, ...(actor.aliases || [])])
  const byLanguage = new Map()
  for (const [i, cue] of cues.entries()) {
    if (!names.has(cue.role)) continue
    const language = cue.delivery?.language || cue.language
    const key = Object.hasOwn(stock, language) ? language : 'Chinese'
    if (!byLanguage.has(key)) byLanguage.set(key, [])
    byLanguage.get(key).push(i)
  }
  const [language, all] = [...byLanguage.entries()].sort(
    (a, b) => b[1].length - a[1].length,
  )[0] || ['Chinese', []]
  const selected =
    all.length <= 4 ? all : [0, 1, 2, 3].map((n) => all[Math.floor((n * (all.length - 1)) / 3)])
  const excerpts = selected
    .map(
      (i) =>
        clean(cues[i - 1]?.text?.slice(-80), 80) +
        clean(cues[i].text, 160) +
        clean(cues[i + 1]?.text, 80),
    )
    .filter(Boolean)
  const part = ranks[actor.rank ?? rank(actor, all.length)]
  return {
    name: actor.role,
    aliases: (actor.aliases || [])
      .slice(0, 6)
      .map((s) => clean(s, 64))
      .filter(Boolean),
    language,
    part,
    excerpts,
    age: clean(actor.age, 32),
    gender: clean(actor.gender, 32),
    style: clean(actor.style, 100),
    identity: clean(actor.identity, 120),
    manner: clean(actor.manner, 100),
  }
}

async function describe(
  { state, call, ask, yuan, refresh },
  data,
  roles,
  actors,
  batchId,
  reserve,
  stopped,
  allowPublicFallback = false,
) {
  if (!state.chat || state.chat.disabled) throw new Error('请先在设置中配置可用的文字模型。')
  const names = new Set(roles.map((r) => r.name))
  const otherVoices = [
    ...new Set(
      actors
        .filter((a) => a.voice && !names.has(a.role))
        .map((a) => clean(a.brief || a.style, 120))
        .filter(Boolean),
    ),
  ].slice(0, 8)
  const params = { revision: state.revision, book: data.book.id, batchId, roles, otherVoices }
  const { cost } = await call('planBrief', params)
  if (state.limit && state.usage.spend + cost > state.limit)
    throw new Error('拟写声音描述预计超过今日上限。')
  if (
    stopped() ||
    !(await ask(
      '拟写 ' + roles.length + ' 位角色的声音描述？',
      '将把所选角色的档案、每人最多 4 段相邻原文、至多 8 条已有声音特征和偏好发送至 ' +
        new URL(state.chat.url).host +
        '。本次预计预留 ' +
        yuan(cost) +
        '。拟写后可核对和修改，不会创建私有音色。',
      '同意并拟写',
    ))
  )
    return null
  if (stopped()) return null
  await reserve(cost)
  if (stopped()) return null
  try {
    return await call('brief', { ...params, confirmed: true, allowPublicFallback })
  } finally {
    await refresh()
  }
}

export async function describeActor(deps, { data, role, actor }) {
  if (!role?.trim()) throw new Error('请先填写角色名。')
  const profile = { ...actor, role: role.trim() }
  const state = await deps.refresh()
  const context = voiceContext(profile, data.cues)
  const rows = await describe(
    { ...deps, state },
    data,
    [context],
    [],
    undefined,
    async () => {},
    () => false,
  )
  return rows?.[0].brief || ''
}

function chapterActors(data, resolve, log, known, narrator = '') {
  const group = new Map()
  const counts = new Map()
  const lines = data.cues.map((cue) => {
    const actor = resolve(data.book, cue.role) || { role: cue.role }
    const role = actor.role || cue.role
    counts.set(role, (counts.get(role) || 0) + 1)
    if (
      !cue.current &&
      !actor.voice &&
      !(role === '旁白' && narrator) &&
      (cue.speech || cue.text || '').trim()
    )
      group.set(role, { ...actor, role })
    if (actor.voice) known.push(actor)
    return { ...cue, role }
  })
  const tally = new Map(log.tally || [])
  if (log.chapter !== data.chapter) {
    for (const [role, n] of counts) tally.set(role, (tally.get(role) || 0) + n)
    log.tally = [...tally]
    log.chapter = data.chapter
  }
  const missing = [...group.values()]
    .map((actor) => {
      const count = Math.max(
        tally.get(actor.role) || 0,
        actor.appearances || 0,
        counts.get(actor.role) || 0,
      )
      const scope =
        data.book.series && !actor.local
          ? ['series', actor.seriesKey || data.book.series]
          : ['book', data.book.id]
      return {
        ...actor,
        count,
        rank: rank(actor, count),
        roleKey: JSON.stringify([...scope, actor.role]),
      }
    })
    .sort((a, b) => a.rank - b.rank || b.count - a.count)
  return { missing, lines }
}
const matched = (actor) => (actor.voice?.startsWith(prefix) ? actor.voice.slice(prefix.length) : '')
const sample = (context) =>
  context.language === 'Chinese' && context.part === '旁白'
    ? '清晨的薄雾散去，石桥上的人渐渐多了起来。河岸边的柳树已经抽出了嫩芽。'
    : stock[context.language]

const languages = {
  Chinese: 'zh',
  English: 'en',
  Japanese: 'ja',
  Korean: 'ko',
  Russian: 'ru',
  French: 'fr',
  Spanish: 'es',
  German: 'de',
}
const female = new Set(['冰糖', '茉莉', 'Mia', 'Chloe', 'Vivian', 'Serena', 'Ono_anna', 'Sohee'])
const english = new Set(['Mia', 'Milo', 'Chloe', 'Dean'])
function choosePreset(actor, language, voices, mimo, narrator) {
  const weight = (voice) => {
    const f = female.has(voice) || /^F[1-5]$/.test(voice)
    const matched = gender(actor.gender) === (f ? 2 : 1)
    return (
      (matched ? 4 : 0) +
      (mimo && (language === 'English') === english.has(voice) ? 2 : 0) +
      (mimo && voice !== narrator ? 1 : 0)
    )
  }
  return [...voices].sort((a, b) => weight(b) - weight(a))[0]
}

function actorDirection(model, actor, brief, used) {
  const japanese = model === 'irodori_tts'
  const description = japanese
    ? (gender(actor.gender) === 2 ? '女性' : gender(actor.gender) === 1 ? '男性' : '自然') +
      'の声。会話らしい口調で、抑揚と息継ぎを自然に。'
    : brief ||
      [actor.age, actor.gender, actor.style, '自然清晰的对白，语速适中'].filter(Boolean).join('，')
  const base = clean(description, 110).replaceAll(',', '，')
  if (!used.has(base)) return base
  const tones = japanese
    ? ['明るい', '柔らかい', '落ち着いた', '透明感のある', '深みのある', '少しかすれた']
    : ['清亮', '温和', '沉稳', '通透', '醇厚', '略带沙哑']
  const pitches = japanese ? ['少し高め', '中音域', '少し低め'] : ['稍高音区', '中音区', '略低音区']
  for (const pitch of pitches)
    for (const tone of tones) {
      const value = base + '。' + tone + '、' + pitch
      if (!used.has(value)) return value
    }
}

async function fishSelections({ call, ask }, state, entries, used, stopped) {
  if (!entries.length) return []
  if (
    stopped() ||
    !(await ask(
      '查询 Fish 公用音色？',
      '将向 Fish 查询相应语种的公用音色供 ' +
        entries.length +
        ' 位角色选声。每种语言按需查询，最多 100 页，每页 40 项。候选足够后停止。仅发送语种和分页参数，不提交书籍原文或人物资料。',
      '同意查询',
    ))
  )
    return null
  const output = []
  const pools = new Map()
  for (const entry of entries) {
    const language = languages[entry.context.language]
    const pool = pools.get(language) || { rows: new Map(), cursor: '', more: true, count: 0 }
    pools.set(language, pool)
    while (![...pool.rows.keys()].some((id) => !used.has(id)) && pool.more && pool.count++ < 100) {
      if (stopped()) return null
      const result = await call('voices', {
        protocol: 'fish',
        revision: state.revision,
        automatic: true,
        personal: false,
        language,
        cursor: pool.cursor,
      })
      const before = pool.rows.size
      for (const row of result.voices) pool.rows.set(row.id, row)
      pool.more = !!result.next && (pool.rows.size > before || !result.voices.length)
      pool.cursor = result.next
    }
    const [chosen] = assignPublic([entry.actor], [...pool.rows.values()], used)
    used.add(chosen.id)
    output.push({ ...entry, ...chosen })
  }
  return output
}

async function prepareFishRoles(call, state, entries, book, batchId) {
  const { designRank, designLimit, voices } = state.speech
  const eligible = entries.filter(
    ({ actor: a }) =>
      a.rank > 0 &&
      a.rank <= designRank &&
      !['对白', '第一人称说话人'].includes(a.role) &&
      !a.role.startsWith('未具名·'),
  )
  if (!eligible.length) return
  const scope = { book, batchId, revision: state.revision }
  const { roles, created, session } = await call('fishActorState', {
    ...scope,
    roles: eligible.map(({ actor }) => actor.roleKey),
  })
  let left = Math.max(0, designLimit - created)
  for (const [i, item] of eligible.entries()) {
    const { stage, voice } = roles[i]
    if (stage === 'new') {
      if (!left) continue
      left--
    }
    if (stage === 'designing' || stage === 'failed')
      throw new Error(
        '「' + item.actor.role + '」的 Fish 设计结果待核对，请检查账单后手动绑定已有音色。',
      )
    item.fish = { stage, voice, params: { ...scope, session, roleKey: item.actor.roleKey } }
  }
  const additional = entries.filter((e) => e.actor.rank > 0 && !voices.includes(e.fish?.voice))
  if (additional.length + voices.length > 150)
    throw new Error('选用音色将超过当前服务的 150 项上限，请先整理。')
}

async function fishRole(
  { call, ask, fishReview, yuan },
  profile,
  entry,
  reserve,
  stopped,
  needsVoice,
) {
  const { actor, context, fish } = entry
  const { role } = actor
  const { stage, voice, params } = fish
  if (stage === 'ready') return voice
  const purchase = async (op, cost, options) => {
    if (stopped()) return
    needsVoice(actor)
    await reserve(cost)
    if (stopped()) return
    needsVoice(actor)
    return call(op, { ...params, ...options, confirmed: true })
  }
  let result
  if (stage === 'submitted') {
    if (
      !(await ask(
        '核对「' + role + '」的私有音色？',
        '将查询 Fish 账号中已提交的音色，核对上次保存结果。不会重新设计或创建。',
        '查询结果',
      )) ||
      stopped()
    )
      return
    result = await call('fishActorCheck', { ...params, confirmed: true })
  } else {
    let preview
    if (stage === 'draft') preview = await call('fishActorLoad', params)
    else {
      const phrase = sample(context)
      const brief = await fishReview({
        role,
        account: entry.account,
        sample: phrase,
        yuan,
        cost: profile.designPrice,
        brief: entry.brief || actorDirection(profile.model, actor, '', new Set()),
      })
      if (!brief || stopped()) return
      entry.brief = brief
      preview = await purchase('fishActorDesign', profile.designPrice, {
        brief,
        sample: phrase,
        language: languages[context.language],
      })
    }
    if (!preview || stopped()) return
    if (
      !(await fishReview({
        role,
        bytes: preview.bytes,
        cost: profile.registerPrice,
        yuan,
        account: entry.account,
      }))
    )
      return
    result = await purchase('fishActorCreate', profile.registerPrice)
  }
  if (!result || stopped()) return
  if (result.failed) throw new Error('Fish 私有音色训练失败，请先核对用量和账号，再手动选声。')
  if (!result.ready) throw new Error('Fish 正在训练私有音色，稍后继续制作即可查询已有结果。')
  return result.id
}

async function suggestForRole(
  { ask, call, yuan },
  { state, actor, params, reserve, stopped, needsVoice, moss },
) {
  const quote = () => (moss ? moss('mossSource', params) : call('sampleSuggest', params))
  let sources = await quote()
  let failure = ''
  if (sources.query) {
    const { protocol, host, plain, profileId, routeScope, search } = sources.query
    const hub = protocol === 'hub'
    if (
      stopped() ||
      !(await ask(
        '为「' + actor.role + '」查询制样候选？',
        '将访问 ' +
          host +
          (hub
            ? ' 的就绪实例目录。'
            : ' 的公共音色列表，只发送语言和页码。每页 40 项，最多 100 页，找到未使用的音色即停止。') +
          '在本机按角色匹配，不发送人物资料和书稿。制样需另行确认。' +
          (plain ? '使用明文 HTTP。' : ''),
        '仅查询候选',
      )) ||
      stopped()
    )
      return null
    needsVoice(actor)
    try {
      const { discovery } = await call('sampleDiscover', {
        ...(params.reader ? params : {}),
        search,
        revision: state.revision,
        confirmed: true,
        profileId,
        routeScope,
        protocol,
        language: params.language,
      })
      params = { ...params, discovery, voiceAge: age(actor.age) }
    } catch (error) {
      if (!params.reader?.fallback || /已改变|已失效|已变化|已更改/.test(error.message)) throw error
      failure = '首选查询未成功，未发送制样请求。'
      params = { ...params, queryFailed: true }
    }
    if (stopped()) return null
    sources = await quote()
  }
  if (moss && sources.sampleId) return sources
  const { primary, fallback } = sources
  const target = state.routes.find((r) => r.id === (params.reader?.profileId || ''))
  if (!target) throw new Error('独立朗读服务已变更，请重新选择。')
  const identity = ({ profileId, routeScope, voice }) => ({ profileId, routeScope, voice })
  for (const backup of [false, true]) {
    const proposal = backup ? fallback : primary
    if (!proposal) continue
    if (stopped()) return null
    needsVoice(actor)
    const detail = proposal.local
      ? '使用 Windows 系统语音在本机朗读中性样句，请确认所选语音包支持该语言。'
      : '将向 ' +
        proposal.host +
        ' 发送中性样句和合成参数，本次预估 ' +
        yuan(proposal.cost) +
        '。' +
        (proposal.sampleDesign ? '按声音设计费率计费，不注册音色。' : '') +
        (proposal.direction ? '上方声音描述将按模板发送。' : '') +
        (proposal.attributes
          ? '模板参数为 ' +
            Object.values(proposal.attributes).join(' · ') +
            '。不会发送角色名和书稿。'
          : '')
    if (
      !(await ask(
        '为「' +
          actor.role +
          '」' +
          (backup
            ? '改用备用音色制样？'
            : moss || params.reader
              ? '生成待审核样音？'
              : '生成并绑定样音？'),
        (backup
          ? params.queryFailed
            ? failure
            : failure
              ? '首选未返回可用样音，可能已计费。' + failure + '。'
              : '首选来源没有可用的独立音色。'
          : '') +
          proposal.model +
          ' · ' +
          (proposal.voiceName ? proposal.voiceName + ' · ' : '') +
          proposal.voice.slice(5) +
          '。' +
          detail +
          (moss
            ? '生成的样音会加密暂存在本机，确认上传前可试听。MOSS 私有注册将另计约 ' +
              yuan(sources.cost) +
              '，需要单独确认。'
            : (params.reader
                ? '下一步可先试听，确认绑定后加密保存在本机。'
                : '请确认有权使用该声音。样音加密保存在本机，') +
              '之后合成「' +
              params.targetVoice.slice(5) +
              '」时会与朗读稿一同发送至 ' +
              target.host +
              '。') +
          (target.plain || proposal.plain ? '其中包含明文 HTTP 接口。' : ''),
        moss || params.reader ? '仅生成样音' : backup ? '同意备用制样并绑定' : '同意制样并绑定',
      ))
    )
      return null
    if (stopped()) return null
    needsVoice(actor)
    if (params.reader)
      await reserve(proposal.cost, {
        ...(proposal.local ? { local: true } : { host: proposal.host }),
        revision: state.revision,
        confirmed: true,
      })
    else await reserve(proposal.cost)
    if (stopped()) return null
    needsVoice(actor)
    try {
      return await (moss || call)(moss ? 'mossSourceMake' : 'sampleMake', {
        ...params,
        ...identity(proposal),
        confirmed: true,
        ...(backup
          ? {
              fallbackOf: identity(
                primary || params.reader?.primary || state.sampleSources.primary,
              ),
              fallbackConfirmed: true,
            }
          : {}),
      })
    } catch (error) {
      if (
        backup ||
        !fallback ||
        /已记录 Hub 任务|继续取回|账号已更改|已变化|已更改|正在处理/.test(error.message)
      )
        throw error
      failure = error.message
    }
  }
  return null
}

// Compare only values the template actually sends. Two display names don't
// make independent voices if the engine receives the same parameters.
function customPicker(profile, known, used, count) {
  const { fields, ids, description } = voiceSpec(profile.template)
  const pool = profile.voices
  const fixed = !fields.length || (ids && pool.length > 1)
  const signature = (actor, id, brief) => {
    const values = voiceParameters(profile, { ...actor, actorBrief: brief })
    return JSON.stringify([ids ? id : '', ...fields.map((field) => values[field])])
  }
  const selected = known.filter((a) => !a.profileId && matched(a))
  const signatures = new Set(selected.map((a) => signature(a, matched(a), a.brief)))
  const descriptions = new Set(selected.map((a) => a.brief).filter(Boolean))
  const available = ids ? pool.filter((id) => !used.has(id)) : used.size ? [] : pool.slice(0, 1)
  if (fixed && count > available.length)
    throw new Error('自定义模板的独立音色不足，请补充音色 ID、加入角色字段，或切换单人制作。')
  return (entry) => {
    const { actor } = entry
    const id = fixed ? available.shift() : pool[0]
    if (!entry.brief && description) entry.brief = actorDirection('', actor, '', descriptions) || ''
    const key = signature(actor, id, entry.brief)
    if (signatures.has(key))
      throw new Error('「' + actor.role + '」与已有音色参数相同，请补充音色 ID 或区分角色描述。')
    signatures.add(key)
    descriptions.add(entry.brief)
    return id
  }
}

async function matchExternal(
  deps,
  { state, missing, lines, known, data, task, resolve, bind, reserve, checkpoint, stopped },
) {
  const { ask, call, refresh, yuan } = deps
  const profile = state.speech
  const { protocol, model, voices } = profile
  const hub = protocol === 'hub' ? state.hubModels.find((m) => m.id === model) : null
  const makePrompt =
    hub?.type === 'prompt' || (protocol === 'mimo' && model === 'mimo-v2.5-tts-voicedesign')
  const preset = hub?.type === 'preset' || (protocol === 'mimo' && model === 'mimo-v2.5-tts')
  const fish = protocol === 'fish' && !profile.fishInline
  const normalize = (id) => (fish ? id.toLowerCase() : id)
  const already = state.routes.find((r) => !r.id)?.references ?? []
  const suggest = profile.requiresReference && state.sampleSources?.suggest && !profile.hubDirectory
  if (suggest && state.sampleSources.unavailable)
    throw new Error('已记住的制样来源失效，请在「独立制样」重新选择或清除偏好。')
  const used = new Set(
    known
      .filter((a) => !a.profileId)
      .map(matched)
      .filter(Boolean)
      .map(normalize),
  )
  const entries = missing.map((actor) => ({
    actor,
    context: voiceContext(actor, lines),
    brief: actor.brief || '',
  }))
  const custom =
    protocol === 'custom' && !profile.requiresReference
      ? customPicker(profile, known, used, entries.length)
      : null
  if (protocol === 'custom' && profile.requiresReference && voiceSpec(profile.template).ids) {
    const available = voices.filter(
      (id) => !used.has(id) && (suggest || already.includes(prefix + id)),
    )
    if (available.length < entries.length)
      throw new Error('模板还会发送音色 ID，请先补充对应服务支持的 ID 或绑定独立样音。')
  }
  const needsVoice = (actor) => {
    const current = resolve(data.book, actor.role) || {}
    if (
      current.voice ||
      (current.role && actor.role !== current.role) ||
      (current.brief || '') !== (actor.brief || '')
    )
      throw new Error('角色选声或描述已变化，请重新核对。')
  }
  if (hub && profile.hubDirectory) {
    const host = new URL(profile.url).host
    if (
      stopped() ||
      !(await ask(
        '读取 ' + host + ' 的 Hub 音色库？',
        '仅查询当前服务器的音色目录，人物名称和档案在本机匹配。核对后再绑定参考音。' +
          (profile.url.startsWith('http:') ? '该服务器使用明文 HTTP。' : ''),
        '查询并匹配',
      ))
    )
      return false
    if (stopped()) return false
    const used = new Map()
    for (const actor of known)
      if (matched(actor)) {
        const pair = { voice: actor.voice, profileId: actor.profileId || '' }
        used.set(JSON.stringify(pair), pair)
      }
    const plan = await call('hubMatchPlan', {
      revision: state.revision,
      confirmed: true,
      used: [...used.values()],
      people: missing.map(({ role, aliases, gender, age, style, manner }) => ({
        role,
        aliases,
        gender,
        age,
        style,
        manner,
      })),
    })
    const rows = plan.rows.map((row, i) => ({ ...row, role: missing[i].role }))
    if (stopped() || !(await deps.hubReview({ host, rows })) || stopped()) return false
    missing.forEach(needsVoice)
    await call('hubMatchApply', { revision: state.revision, ticket: plan.ticket, confirmed: true })
    await refresh()
    for (const [i, row] of rows.entries()) {
      if (stopped()) return false
      needsVoice(missing[i])
      await bind(data.book, row.role, {
        voice: prefix + row.voice,
        profileId: '',
        brief: missing[i].brief || '',
      })
      await checkpoint()
    }
    return !stopped()
  }
  if (fish && profile.autoDesign)
    await prepareFishRoles(call, state, entries, data.book.id, task.batchId)
  const writing = entries.filter(
    (e) =>
      profile.describe &&
      !e.brief &&
      e.actor.rank > 0 &&
      e.actor.rank <= 2 &&
      (!fish || e.fish?.stage === 'new'),
  )
  for (let i = 0; i < writing.length; i += 6) {
    const group = writing.slice(i, i + 6)
    const result = await describe(
      { ...deps, state },
      data,
      group.map((e) => e.context),
      known,
      task.batchId,
      reserve,
      stopped,
    )
    if (!result || stopped()) return false
    for (const row of result) group[row.id - 1].brief = row.brief
  }
  let chosen = []
  const catalog = []
  if (fish) used.add(normalize(voices[0]))
  for (const entry of entries) {
    if (stopped()) return false
    const { actor, context, brief } = entry
    const available = voices.filter(
      (v) =>
        !used.has(normalize(v)) &&
        (!profile.requiresReference || suggest || already.includes(prefix + v)),
    )
    let id
    if (custom) id = custom(entry)
    else if (actor.rank === 0 && !profile.requiresReference) id = voices[0]
    else if (entry.fish) {
      id = await fishRole(deps, profile, entry, reserve, stopped, needsVoice)
      if (!id || stopped()) return false
      if (used.has(normalize(id))) throw new Error('此 Fish 私有音色已分配，请核对后手动选声。')
    } else if (fish) {
      catalog.push(entry)
      continue
    } else if (makePrompt) id = actorDirection(model, actor, brief, used)
    else if (preset)
      id = choosePreset(actor, context.language, available, protocol === 'mimo', voices[0])
    else
      id =
        available.find((v) => already.includes(prefix + v)) ||
        (suggest || (!profile.requiresReference && !used.size) ? available[0] : null)
    if (!id && suggest) {
      for (let n = 1; n <= 150; n++) {
        const slot = '角色样音 ' + String(n).padStart(2, '0')
        if (!used.has(normalize(slot)) && !voices.includes(slot)) {
          id = slot
          break
        }
      }
    }
    if (!id)
      throw new Error(
        '可分配的独立音色不足，请在设置中为「' + actor.role + '」补充音色或绑定样音。',
      )
    used.add(normalize(id))
    chosen.push({ ...entry, id })
  }
  const found = await fishSelections(deps, state, catalog, used, stopped)
  if (!found || stopped()) return false
  chosen.push(...found)
  const next = [...new Set([...voices, ...chosen.map((v) => v.id)])]
  if (next.length > 150) throw new Error('选用音色将超过当前服务的 150 项上限，请先整理。')
  const pin = chosen.filter(
    (e) => (suggest || (profile.hubPin && e.actor.rank <= 2)) && !already.includes(prefix + e.id),
  )
  const grouped =
    suggest && state.sampleSources?.batch && pin.length >= 2 && !!task.batchId && !!deps.hubReview
  if (pin.length && !state.secure)
    throw new Error('当前系统无法保护固定样音，请在设置中取消固定样音或检查本机密钥保护。')
  const examples = chosen
    .slice(0, 4)
    .map((e) => e.actor.role + ' · ' + clean(e.label || (custom && e.brief) || e.id, 32))
    .join('，')
  if (
    !(await ask(
      '为 ' + chosen.length + ' 位角色保存选声？',
      model +
        '。' +
        examples +
        (chosen.length > 4 ? ' 等。' : '。') +
        (custom && voiceSpec(profile.template).description
          ? '合成时按模板发送选用的角色声音描述，逐句设置优先。'
          : '') +
        (suggest && next.length > voices.length
          ? '会在当前朗读配置中新增 ' + (next.length - voices.length) + ' 个本机样音名称。'
          : '') +
        (pin.length
          ? '其中 ' +
            pin.length +
            ' 位将' +
            (grouped ? '分组' : '逐人') +
            '确认固定样音的合成费用与去向。'
          : '') +
        '其他角色绑定与旧录音不会改变。',
      '确认选用',
    ))
  )
    return false
  if (stopped()) return false
  chosen.forEach((e) => needsVoice(e.actor))
  if (next.length !== voices.length) {
    await call('save', {
      kind: 'speech',
      config: { ...profile, voices: next },
      revision: state.revision,
    })
    state = await refresh()
  }
  const batchScope = { book: data.book.id, batchId: task.batchId }
  const pinnedRequest = ({ actor, id, context }) => ({
    targetVoice: prefix + id,
    narrator: actor.rank === 0,
    roleKey: actor.roleKey,
    voiceAge: age(actor.age),
    voiceGender: gender(actor.gender),
    language: hub?.id === 'irodori_tts' ? 'Japanese' : context.language,
  })
  let approved,
    individual = false
  for (const entry of chosen) {
    if (stopped()) return false
    const { actor, id, context, brief } = entry
    needsVoice(actor)
    const voice = prefix + id
    if (pin.includes(entry)) {
      const params = {
        profileId: '',
        revision: state.revision,
        voice,
        language: hub?.id === 'irodori_tts' ? 'Japanese' : context.language,
        narrator: actor.rank === 0,
        pin: true,
        roleKey: actor.roleKey,
        voiceAge: age(actor.age),
        voiceGender: gender(actor.gender),
        book: data.book.id,
        batchId: task.batchId,
      }
      let draft
      if (grouped && !individual && !approved?.entries.includes(entry)) {
        const start = pin.indexOf(entry)
        const entries = pin.slice(start, start + 8)
        if (entries.length > 1) {
          const plan = await call('sampleBatchPlan', {
            revision: state.revision,
            ...batchScope,
            rows: entries.map(pinnedRequest),
          })
          let decision
          try {
            if (stopped()) return false
            const target = state.routes.find((r) => !r.id)
            decision = await deps.hubReview({
              group: true,
              host: target.host,
              plain: target.plain,
              rows: plan.rows.map((row, i) => ({ ...row, role: entries[i].actor.role })),
            })
            if (stopped() || !decision) return false
            if (decision === 'single') individual = true
            else if (decision === true) approved = { ticket: plan.ticket, entries }
            else return false
          } finally {
            if (approved?.ticket !== plan.ticket)
              await call('sampleBatchDrop', {
                revision: state.revision,
                ticket: plan.ticket,
              }).catch(() => {})
          }
        }
      }
      if (approved?.entries.includes(entry)) {
        await reserve(0)
        if (stopped()) return false
        needsVoice(actor)
        draft = await call('sampleBatchMake', {
          revision: state.revision,
          ...batchScope,
          ticket: approved.ticket,
          targetVoice: voice,
          confirmed: true,
          authorized: true,
        })
      } else if (suggest) {
        draft = await suggestForRole(deps, {
          state,
          actor,
          params: { ...params, targetId: '', targetVoice: voice },
          reserve,
          stopped,
          needsVoice,
        })
        if (!draft) return false
      } else {
        const plan = await call('samplePlan', params)
        if (
          !(await ask(
            '为「' + actor.role + '」固定样音？',
            '将向 ' +
              plan.host +
              ' 发送此声音描述与中性样句，预估 ' +
              yuan(plan.cost) +
              '。样音加密保存在本机，之后将与朗读稿一同发往该 Hub。' +
              (profile.url.startsWith('http:') ? '当前使用明文 HTTP。' : ''),
            '制样并绑定',
          ))
        )
          return false
        if (stopped()) return false
        await reserve(plan.cost)
        if (stopped()) return false
        try {
          draft = await call('sampleMake', { ...params, confirmed: true })
        } catch (error) {
          if (stopped()) return false
          if (!deps.backupReview || /已记录 Hub 任务|继续取回/.test(error.message)) throw error
          needsVoice(actor)
          const pick = await deps.backupReview({ state, role: actor.role, reason: error.message })
          if (!pick || stopped()) return false
          const secondary = {
            ...params,
            ...pick,
            fallbackOf: {
              profileId: plan.profileId,
              routeScope: plan.routeScope,
              voice: plan.voice,
            },
          }
          const quote = await call('samplePlan', secondary)
          if (
            stopped() ||
            !(await ask(
              '为「' + actor.role + '」使用备用样音？',
              (quote.local
                ? '将在本机朗读中性样句，请确认系统音色支持所选语言。使用 '
                : '将向 ' + quote.host + ' 发送中性样句，使用 ') +
                quote.model +
                ' 的「' +
                quote.voice.slice(5) +
                '」另计约 ' +
                yuan(quote.cost) +
                '。首选服务可能已计费。请确认有权将样音用于本书。绑定后会随朗读稿发送至 ' +
                plan.host +
                '。' +
                (quote.plain || plan.plain ? '其中有明文 HTTP 接口。' : ''),
              '同意制样并绑定',
            ))
          )
            return false
          if (stopped()) return false
          needsVoice(actor)
          await reserve(quote.cost)
          if (stopped()) return false
          needsVoice(actor)
          draft = await call('sampleMake', {
            ...secondary,
            confirmed: true,
            fallbackConfirmed: true,
          })
        }
      }
      try {
        if (stopped()) return false
        needsVoice(actor)
        await call('sampleAttach', {
          revision: state.revision,
          targetId: '',
          targetVoice: voice,
          ticket: draft.ticket,
          confirmed: true,
        })
        state = await refresh()
      } finally {
        await call('sampleDiscard', { ticket: draft.ticket }).catch(() => {})
      }
    }
    needsVoice(actor)
    await bind(data.book, actor.role, { voice, profileId: '', brief })
    await checkpoint()
  }
  return !stopped()
}

async function registerFromSource(
  deps,
  { state, actor, params, reserve, stopped, ensureMissing, moss, log, checkpoint },
) {
  const { ask, yuan, call } = deps
  const draft = await suggestForRole(deps, {
    state,
    actor,
    params,
    reserve,
    stopped,
    needsVoice: ensureMissing,
    moss,
  })
  if (!draft || stopped()) return false
  const review = await deps.mossReview({
    role: actor.role,
    account: state.routes.find((r) => r.id === params.reader?.profileId)?.label,
    bytes: draft.bytes,
    cost: draft.cost,
    yuan,
  })
  if (review === 'discard') {
    if (
      await ask(
        '丢弃这条本机待审样音？',
        '已发生的制样费用不会退回。再次制作需要重新制样。',
        '丢弃样音',
      )
    )
      await moss('mossSourceDrop', { ...params, sampleId: draft.sampleId, confirmed: true })
    return false
  }
  if (review !== true || stopped()) return false
  ensureMissing(actor)
  const plan = await moss('mossPlan', {
    ...params,
    sampleId: draft.sampleId,
    mode: 'register',
    authorized: true,
    price: draft.cost,
  })
  try {
    if (Math.abs(draft.cost - plan.cost) > 0.000001)
      throw new Error('注册费率发生变化，请重新核对。')
    if (stopped()) return false
    if (params.reader)
      await reserve(plan.cost, { host: 'api.moss.cn', revision: state.revision, confirmed: true })
    else await reserve(plan.cost)
    if (stopped()) return false
    ensureMissing(actor)
    const { voice } = await moss('mossSubmit', { planId: plan.planId, confirmed: true })
    log.created++
    await checkpoint()
    if (voice.status !== 'ACTIVE')
      throw new Error('MOSS 已接收注册，请稍后在声音工作室刷新并核对状态。')
    return voice.id
  } finally {
    await call('mossDiscard', { planId: plan.planId }).catch(() => {})
  }
}

export async function matchVoices(
  deps,
  { data, task, actors = [], resolve, bind, reserve, checkpoint, stopped, automaticPublic = false },
) {
  const { call, ask, refresh, review, yuan } = deps
  let state = await refresh()
  if (task.directVoice || task.scriptOnly || task.soloVoice) return true
  state = await matchReaders(
    deps,
    { state, data, task, actors, resolve, bind, reserve, checkpoint, stopped },
    {
      voiceContext,
      gender,
      age,
      assignPublic,
      choosePreset,
      registerFromSource,
      suggestForRole,
      rank,
      fishRole,
      fishSelections,
      actorDirection,
      sample,
    },
  )
  if (!state) return false
  if (task.cast === true || task.cast === 'local') return !stopped()
  if (state.speech?.autoCast && !task.directVoice && !task.scriptOnly) {
    if (state.speech.disabled) throw new Error('请先配置已选语音服务的密钥。')
    const known = [...actors]
    const narrator = narratorVoice(state, '旁白', '')
    if (narrator) known.push({ role: '旁白', voice: narrator, profileId: '' })
    const log = (task.voiceMatch ??= { created: 0 })
    const { missing, lines } = chapterActors(data, resolve, log, known, narrator)
    if (!missing.length) return true
    if (stopped()) return false
    return matchExternal(deps, {
      state,
      missing,
      lines,
      known,
      data,
      task,
      resolve,
      bind,
      reserve,
      checkpoint,
      stopped,
    })
  }
  const policy = state.voicePolicy
  if (
    !policy ||
    policy.mode === 'off' ||
    state.speech?.protocol !== 'moss' ||
    task.directVoice ||
    task.scriptOnly
  )
    return true
  if (state.speech.disabled) throw new Error('请先在在线语音设置中配置 MOSS。')
  const known = [...actors]
  const preferred = policy.mode === 'public' ? deps.defaultVoice?.() : ''
  const narrator =
    preferred?.startsWith(prefix) && state.speech.voices.includes(preferred.slice(prefix.length))
      ? preferred
      : ''
  if (narrator) known.push({ role: '旁白', voice: narrator, profileId: '' })
  const log = (task.voiceMatch ??= { created: 0 })
  const { missing, lines } = chapterActors(data, resolve, log, known, narrator)
  if (!missing.length) return true
  if (stopped()) return false
  if (missing.length > 150) throw new Error('待选角色超过 150 位，请分段制作。')
  let matchSession
  const moss = (op, params) =>
    call(op, { protocol: 'moss', revision: state.revision, matchSession, ...params })
  const {
    roles: assigned,
    cachedPublic,
    session,
    created,
  } = await moss('mossRoles', { roles: missing.map((a) => a.roleKey), batchId: task.batchId })
  matchSession = session
  log.created = Math.max(created, log.created || 0)
  const failed = new Set(log.invalidBriefs || [])
  const reasons = new Set()
  const invalid = '声音描述不完整，已保留本次拟写占用的设计名额，改用公用音色。'
  const recovered = [],
    manual = [],
    shared = [],
    designs = []
  let full = false
  for (const [i, a] of missing.entries()) {
    const { voice, pending } = assigned[i]
    if (pending)
      throw new Error('「' + a.role + '」的创建结果待核对，请在 MOSS 声音工作室刷新私有列表。')
    if (voice) {
      if (voice.hidden || voice.status !== 'ACTIVE')
        throw new Error('「' + a.role + '」的专属音色暂不可用，请先核对私有音色。')
      recovered.push({ actor: a, id: voice.id })
      continue
    }
    const strategy = mode(policy, a)
    if (strategy === 'manual' && !task.reviewed) {
      manual.push(a.role)
      continue
    }
    if (strategy === 'manual') reasons.add('按校对稿配音，未手动选声的角色改用公用音色。')
    if (strategy === 'design') {
      if (failed.has(a.roleKey)) {
        reasons.add(invalid)
        shared.push(a)
        continue
      }
      if (log.created + (log.skipped || 0) + designs.length < policy.limit) {
        if (
          !state.sampleSources?.suggest &&
          !a.brief?.trim() &&
          (!state.chat || state.chat.disabled)
        ) {
          reasons.add('未配置可用的文字模型，缺少声音描述的角色改用公用音色。')
          shared.push(a)
          continue
        }
        designs.push(a)
        continue
      }
      if (policy.overflow === 'pause') {
        full = true
        continue
      }
    }
    shared.push(a)
  }
  if (manual.length)
    throw new Error(
      '请在角色档案中为「' + manual.slice(0, 4).join('、') + '」手动选声，再继续制作。',
    )
  const reserved = new Set(known.map(matched).filter(Boolean))
  const ensureMissing = (actor) => {
    const current = resolve(data.book, actor.role) || {}
    if (
      current.voice ||
      (current.role && current.role !== actor.role) ||
      (current.brief || '') !== (actor.brief || '')
    )
      throw new Error('「' + actor.role + '」的绑定或描述已变化，请重新核对。')
  }
  const apply = async (entries) => {
    if (!entries.length) return
    entries.forEach(({ actor }) => ensureMissing(actor))
    await moss('mossAdmit', {
      assignments: entries.map((e) => ({ roleKey: e.actor.roleKey, id: e.id })),
      confirmed: true,
    })
    state = await refresh()
    for (const { actor, id, brief } of entries) {
      ensureMissing(actor)
      const binding = { voice: prefix + id, profileId: '', brief: brief || actor.brief || '' }
      await bind(data.book, actor.role, binding)
      reserved.add(id)
      known.push({ ...actor, ...binding })
      await checkpoint()
    }
  }
  if (stopped()) return false
  if (recovered.length) {
    if (
      !(await ask(
        '恢复已有专属音色？',
        '本机有 ' + recovered.length + ' 位角色已完成的 MOSS 声音。将恢复现有绑定，不会重新创建。',
        '恢复绑定',
      ))
    )
      return false
    await apply(recovered)
  }
  let pool
  async function getPublic(count, note) {
    if (stopped()) return null
    if (pool) return pool
    if (cachedPublic != null) return moss('mossPublic', { cachedOnly: true })
    if (
      !(await ask(
        '为 ' + count + ' 位角色匹配公用音色？',
        note +
          '将向 MOSS 查询可用的中文公用音色。匹配在本机完成，不发送书籍原文和人物资料。已用音色和私有音色不会参与。',
        '查询并匹配',
      ))
    )
      return null
    if (stopped()) return null
    return moss('mossPublic', { confirmed: true })
  }
  async function usePublic(actors, note, remaining) {
    if (actors.length) {
      pool = await getPublic(actors.length, note)
      if (!pool || stopped()) return false
    }
    const publicSelections = assignPublic(actors, pool, reserved)
    const needed =
      new Set([...state.speech.voices, ...publicSelections.map((v) => v.id)]).size + remaining
    if (needed > 18000) throw new Error('当前在线音色列表容量不足，请先在 MOSS 设置中整理。')
    if (!actors.length) return !stopped()
    if (
      !(automaticPublic && policy.mode === 'public' && cachedPublic != null && !note) &&
      !(await ask(
        '保存公用音色绑定？',
        note +
          publicSelections
            .slice(0, 6)
            .map((e) => e.actor.role + ' · ' + e.label)
            .join('，') +
          (publicSelections.length > 6 ? ' 等 ' + publicSelections.length + ' 位角色。' : '。') +
          '保留已有选声和录音。',
        '保存绑定',
      ))
    )
      return false
    if (stopped()) return false
    await apply(publicSelections)
    return !stopped()
  }
  if (!(await usePublic(shared, [...reasons].join(''), designs.length))) return false
  if (state.sampleSources?.suggest && designs.length) {
    if (state.sampleSources.unavailable)
      throw new Error('已记住的制样来源失效，请在「独立制样」重新选择或清除偏好。')
    if (!state.secure || !deps.mossReview)
      throw new Error('当前无法保护或核对角色样音，请检查本机设置。')
    for (const actor of designs) {
      if (stopped()) return false
      ensureMissing(actor)
      const params = {
        book: data.book.id,
        batchId: task.batchId,
        roleKey: actor.roleKey,
        narrator: actor.rank === 0,
        voiceAge: age(actor.age),
        voiceGender: gender(actor.gender),
        language: voiceContext(actor, lines).language,
      }
      const id = await registerFromSource(deps, {
        state,
        actor,
        params,
        reserve,
        stopped,
        ensureMissing,
        moss,
        log,
        checkpoint,
      })
      if (!id) return false
      await apply([{ actor, id }])
    }
    designs.length = 0
  }
  for (let start = 0; start < designs.length; start += 6) {
    if (stopped()) return false
    let batch = designs.slice(start, start + 6).map((actor) => ({
      actor,
      context: voiceContext(actor, lines),
      brief: actor.brief?.trim() || '',
    }))
    const writing = batch.filter((e) => !e.brief)
    if (writing.length && policy.ai && state.chat && !state.chat.disabled) {
      const rows = await describe(
        { ...deps, state },
        data,
        writing.map((e) => e.context),
        known,
        task.batchId,
        reserve,
        stopped,
        true,
      )
      if (!rows) return false
      if (rows.invalidBrief === true) {
        const actors = writing.map((e) => e.actor)
        for (const actor of actors) failed.add(actor.roleKey)
        log.invalidBriefs = [...failed]
        log.skipped = (log.skipped || 0) + actors.length
        await checkpoint()
        if (
          stopped() ||
          !(await usePublic(actors, invalid, designs.length - start - actors.length))
        )
          return false
        batch = batch.filter((entry) => entry.brief)
        if (!batch.length) continue
      } else {
        if (stopped()) return false
        rows.forEach((row) => {
          writing[row.id - 1].brief = row.brief
        })
      }
    }
    const price = state.speech.designPrice ?? 0.2
    for (const entry of batch) {
      entry.sample = sample(entry.context)
      entry.cost = Math.ceil(Array.from(entry.sample).length * price * 100) / 1e6
    }
    const cost = batch.reduce((total, e) => total + e.cost, 0)
    if (
      stopped() ||
      !(await review({ batch, cost, yuan, policy, created: log.created, automatic: task.auto }))
    )
      return false
    for (const entry of batch) {
      if (stopped()) return false
      const { actor, brief } = entry
      ensureMissing(actor)
      const plan = await moss('mossPlan', {
        roleKey: actor.roleKey,
        name: clean(actor.role, 50),
        brief,
        sample: entry.sample,
        mode: 'create',
        price,
        book: data.book.id,
        batchId: task.batchId,
      })
      try {
        if (plan.cost !== entry.cost) throw new Error('设计价格发生变化，请重新确认。')
        if (stopped()) return false
        await reserve(plan.cost)
        if (stopped()) return false
        ensureMissing(actor)
        const { voice } = await moss('mossSubmit', { planId: plan.planId, confirmed: true })
        log.created++
        await checkpoint()
        await apply([{ actor, id: voice.id, brief }])
      } finally {
        await call('mossDiscard', { planId: plan.planId }).catch(() => {})
      }
    }
  }
  if (full) throw new Error('已达本批自动设计上限，请手动选声、提高上限或允许改用公用音色。')
  return !stopped()
}
