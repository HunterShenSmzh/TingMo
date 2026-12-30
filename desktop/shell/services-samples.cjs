'use strict'

const { randomUUID, createHash } = require('node:crypto')
const { mkdir, open, writeFile, unlink, lstat } = require('node:fs/promises')
const { join } = require('node:path')
const { online, decodeSpeech, pcm16, validateVoices } = require('./services-audio.cjs')
const { waveInfo } = require('./recordings.cjs')
const { route, routes, routeScope, checkEmotion } = require('./services-profiles.cjs')
const { models, HubSession, identifier } = require('./services-hub.cjs')
const { textValue } = require('./services-hub-models.cjs')
const { checkedWave } = require('./services-hub-tools.cjs')
const { shelf } = require('./services-shelf.cjs')
const { usageScope } = require('./services-usage.cjs')
const {
  searchable,
  candidates,
  lookup,
  sampleIdentity,
  publicRoutes,
} = require('./services-sample-tools.cjs')
const readers = require('./services-sample-reader.cjs')
const { voiceSpec } = require('../ui/services-custom.mjs')
const { customBody } = require('./services-template.cjs')

const stock = {
  Chinese: '午后天气晴朗，我们去河边散步吧。路上经过一家小店，还能给朋友带些点心。',
  English: 'The sun is out. Let us take a walk by the river and bring our friends a small gift.',
  Japanese: 'いい天気ですね。川沿いを散歩して、帰りにお菓子を買いましょう。',
  Korean: '햇살이 따뜻하네요. 강가를 따라 걷고 돌아오는 길에 간식도 사요.',
  French: 'Il fait beau. Allons nous promener au bord de la rivière avant le dîner.',
  German: 'Die Sonne scheint. Wir können vor dem Abendessen am Fluss spazieren gehen.',
  Spanish: 'Hace buen tiempo. Vamos a pasear junto al río antes de la cena.',
  Russian: 'Сегодня солнечно. Давай прогуляемся вдоль реки и купим угощение для друзей.',
}
const valid = (id) => typeof id === 'string' && /^[a-f0-9-]{36}$/.test(id)
const emotionSlot = '\u0000index-emotion'
const sampleRef = (profile, voice) =>
  voice === emotionSlot
    ? profile.emotionId
      ? { id: profile.emotionId }
      : undefined
    : profile.references?.find((r) => r.voice === voice)
const digest = (bytes) => createHash('sha256').update(bytes).digest('hex')
const signature = (p, voice) =>
  digest(JSON.stringify([p.protocol, p.url, p.auth, p.model, p.template, p.secret || '', voice]))

function normalized(input) {
  const wav = decodeSpeech({ protocol: 'hub' }, { bytes: Buffer.from(input) })
  const { sampleRate, frames } = waveInfo(wav)
  const size = Math.floor((frames * 24000) / sampleRate)
  if (size < 48000 || size > 480000) throw new Error('样音长度须为 2 至 20 秒。')
  const out = Buffer.alloc(size * 2)
  let active = 0,
    sum = 0,
    squares = 0
  const read = (i) => wav.readInt16LE(44 + Math.min(frames - 1, i) * 2)
  for (let n = 0; n < size; n++) {
    const start = (n * sampleRate) / 24000,
      end = ((n + 1) * sampleRate) / 24000
    const pos = Math.floor(start)
    let sample
    if (sampleRate < 24000) sample = read(pos) * (1 + pos - start) + read(pos + 1) * (start - pos)
    else {
      sample = 0
      for (let i = pos; i < end; i++)
        sample += read(i) * (Math.min(i + 1, end) - Math.max(i, start))
      sample /= end - start
    }
    const value = Math.round(sample)
    out.writeInt16LE(value, n * 2)
    sum += value
    squares += value * value
    if ((n + 1) % 480 === 0) {
      if (squares * 480 - sum * sum > 400 * 480 * 480) active++
      sum = 0
      squares = 0
    }
  }
  if (active < 5) throw new Error('样音过于安静或接近恒定信号，请更换来源或音色。')
  return pcm16(out, 24000)
}

// System voices are confined to the sample picker. They are never HTTP routes.
const localId = '@system'
const localPrefix = '本机 · '
const systemProfile = {
  protocol: 'system',
  url: 'system://local/',
  model: 'Windows 系统语音',
  price: 0,
}
const designPrefix = '@moss-design:'
const designVoices = [
  '自然人声，平和温润，中音区，语速适中，吐字清楚。',
  '女声，清亮明快，偏高音区，语调自然，咬字清晰。',
  '男声，低沉浑厚，偏低音区，语速舒缓，沉稳从容。',
  '女声，柔和圆润，中低音区，语速舒缓，语气温和。',
  '男声，清朗温和，中高音区，节奏轻快，吐字清楚。',
]
function sampleRoute(data, id) {
  if (id === localId) return systemProfile
  if (typeof id === 'string' && id.startsWith(designPrefix)) {
    const base = route(data, id.slice(designPrefix.length))
    if (base?.protocol !== 'moss' || !base.secret) throw new Error('请重新选择 MOSS 声音设计来源。')
    return {
      ...base,
      model: 'moss-voice-design-2.0',
      price: base.designPrice,
      voices: designVoices,
      sampleDesign: true,
    }
  }
  return lookup(data, id)
}
function designRoutes(data, routes) {
  return routes
    .filter((r) => r.protocol === 'moss')
    .map((r) => {
      const id = designPrefix + r.id
      const source = sampleRoute(data, id)
      return {
        id,
        protocol: source.protocol,
        label: r.label + ' · MOSS 声音设计',
        model: source.model,
        price: source.price,
        host: r.host,
        scope: routeScope(source, id),
        references: [],
        voices: source.voices.map((v) => online + v),
      }
    })
}
const safeName = (name) =>
  typeof name === 'string' &&
  name.length <= 128 &&
  !!name.trim() &&
  name === name.trim() &&
  name.isWellFormed() &&
  !/[\p{Cc}/\\]|:\/\/|sk-|bearer\s/iu.test(name)
async function localRoute(service) {
  const voices = await service.narrator?.voices?.()
  if (!Array.isArray(voices)) return null
  const names = [...new Set(voices.filter(safeName))].slice(0, 150)
  if (!names.length) return null
  return {
    id: localId,
    protocol: 'system',
    scope: routeScope(systemProfile, localId),
    label: 'Windows',
    model: systemProfile.model,
    host: '本机',
    voices: names.map((name) => localPrefix + name),
    references: [],
    price: 0,
  }
}
async function checkInstalled(service, source) {
  if (source?.profileId !== localId) return
  if (!(await localRoute(service))?.voices.includes(source.voice))
    throw new Error('系统音色不可用，请在 Windows 语音设置中核对。')
}
function prepare(data, p, variant = false, source = sampleRoute(data, p.profileId)) {
  const local = source === systemProfile
  const scope = routeScope(source, p.profileId)
  if (p.routeScope && p.routeScope !== scope) throw new Error('制样服务已变化，请重新选择。')
  if (local) {
    if (
      p.routeScope !== scope ||
      typeof p.voice !== 'string' ||
      !p.voice.startsWith(localPrefix) ||
      !safeName(p.voice.slice(localPrefix.length))
    )
      throw new Error('请重新选择本机系统音色。')
  } else if (
    !source ||
    source.publicOnly ||
    source.requiresReference ||
    typeof p.voice !== 'string' ||
    !p.voice.startsWith(online) ||
    source.references?.some((r) => r.voice === p.voice.slice(online.length)) ||
    (!variant && !source.voices.includes(p.voice.slice(online.length)))
  )
    throw new Error('请选用无需参考音的制样服务及音色。')
  if (!Object.hasOwn(stock, p.language) || typeof p.language !== 'string')
    throw new Error('请选择样音语言。')
  if (
    (source.protocol === 'fish' && !source.model.endsWith('-free')) ||
    (['custom', 'fish'].includes(source.protocol) && source.price !== 0) ||
    source.metering === 'NONE'
  )
    throw new Error('制样仅支持免费 Fish 模型和免费自定义接口。')
  const language =
    source.protocol === 'hub' && source.model === 'irodori_tts' ? 'Japanese' : p.language
  const text =
    language === 'Chinese' && p.narrator === true
      ? '午后的阳光落在树梢上。河面泛起细小的波光，远处，一只白鹭飞过石桥。'
      : stock[language]
  const n = source.protocol === 'fish' ? Buffer.byteLength(text) : Array.from(text).length
  if (p.fallbackOf) {
    const primary = sampleRoute(data, p.fallbackOf.profileId)
    if (
      !primary ||
      p.fallbackOf.routeScope !== routeScope(primary, p.fallbackOf.profileId) ||
      p.profileId === p.fallbackOf.profileId ||
      (routeScope(primary) === routeScope(source) && p.voice === p.fallbackOf.voice)
    )
      throw new Error('请重新选择不同的首选与备用制样服务。')
    if (
      p.pin &&
      primary.references?.some((ref) => ref.sampleSource === sampleIdentity(source, p.voice))
    )
      throw new Error('该备用声音已用于当前配置中的其他音色，请选用不同的来源音色。')
  }
  if (p.pin && p.targetVoice) {
    const { profile, voice } = target(data, p)
    if (
      (!p.reader &&
        (profile !== data.speech ||
          !profile.autoCast ||
          !profile.requiresReference ||
          profile.hubDirectory)) ||
      profile.references?.some(
        (r) => r.voice === voice || r.sampleSource === sampleIdentity(source, p.voice),
      )
    )
      throw new Error('目标音色已绑定、来源重复或自动选声已更改，请重新核对。')
  }
  return {
    text,
    language,
    narrator: p.narrator === true,
    profileId: p.profileId ?? '',
    routeScope: scope,
    plain: source.url.startsWith('http:'),
    voice: p.voice,
    ...(local ? { local: true } : {}),
    ...(source.sampleDesign ? { sampleDesign: true } : {}),
    ...(variant ? { variant: true } : {}),
    host: local ? '本机' : new URL(source.url).host,
    model: source.model,
    cost: Math.ceil(n * source.price * 100) / 1e6,
  }
}
function batchSource(source) {
  return (
    source === systemProfile ||
    !!(
      source &&
      source.price === 0 &&
      source.metering !== 'NONE' &&
      !source.emotionId &&
      !source.requiresReference &&
      (source.protocol === 'hub' ||
        source.protocol === 'custom' ||
        (source.protocol === 'fish' && source.model.endsWith('-free') && !source.fishInline))
    )
  )
}
function selection(data, p, independent = false) {
  const source = (v, fallbackOf) => {
    if (typeof v?.routeScope !== 'string' || !v.routeScope || typeof v.profileId !== 'string')
      throw new Error('请重新选择制样服务。')
    const account = sampleRoute(data, v.profileId)
    if (account?.publicOnly) {
      if (
        fallbackOf ||
        (!independent && p.suggest !== true) ||
        p.discover !== true ||
        v.routeScope !== routeScope(account, v.profileId)
      )
        throw new Error('Fish 公共匹配仅支持逐人确认的首选来源。')
      return {
        profileId: v.profileId,
        routeScope: v.routeScope,
        ...(independent ? {} : { voice: online + '制作时从公共库匹配' }),
      }
    }
    const automatic = independent && v.voice == null
    if (independent && account?.protocol === 'custom') {
      const spec = voiceSpec(account.template)
      if (!spec.ids && !spec.fields.length)
        throw new Error('自定义角色制样需要音色 ID、声音描述、年龄、性别或角色占位符。')
    }
    const first =
      automatic && account !== systemProfile
        ? account.voices.find((v) => !account.references?.some((ref) => ref.voice === v))
        : undefined
    const {
      profileId,
      voice,
      routeScope: scope,
    } = prepare(data, {
      profileId: v.profileId,
      routeScope: v.routeScope,
      voice: first ? online + first : v.voice,
      language: 'Chinese',
      fallbackOf,
    })
    return { profileId, ...(automatic ? {} : { voice }), routeScope: scope }
  }
  const primary = source(p.primary)
  const result = { primary, fallback: p.fallback ? source(p.fallback, primary) : null }
  if (independent && p.discover) {
    if (primary.voice || !searchable(sampleRoute(data, primary.profileId)))
      throw new Error('动态匹配需要未预选声音的免费 Fish 或零单价 Hub 来源。')
    result.discover = true
  }
  if (p.suggest === true) {
    if (data.speech?.protocol === 'moss') {
      if (
        data.voicePolicy?.mode !== 'design' ||
        [primary, result.fallback].some(
          (v) => v && sampleRoute(data, v.profileId).protocol === 'moss',
        )
      )
        throw new Error('请启用 MOSS 按角色等级设计，并选用其他协议或本机作为制样来源。')
      if (!Number.isFinite(p.registerPrice) || p.registerPrice < 0 || p.registerPrice > 1000000)
        throw new Error('请填写 MOSS 单次注册价格，免费填 0。')
      result.registerPrice = p.registerPrice
    } else if (!data.speech?.requiresReference || !data.speech.autoCast || data.speech.hubDirectory)
      throw new Error('请为需要样音的朗读服务启用角色自动选声，并关闭 Hub 目录匹配。')
    result.suggest = true
    if (p.discover === true) {
      if (p.batch === true || !searchable(sampleRoute(data, primary.profileId)))
        throw new Error('动态查询仅支持逐人核对零单价 Hub 或免费 Fish 来源。')
      result.discover = true
    }
    if (p.batch === true) {
      if (
        data.speech?.protocol === 'moss' ||
        [primary, result.fallback].some((v) => v && !batchSource(sampleRoute(data, v.profileId)))
      )
        throw new Error('逐批补齐仅可使用本机系统语音、零单价 Hub、免费 Fish 或免费自定义来源。')
      result.batch = true
    }
  }
  return result
}
const sourceKey = (data) => routeScope(data.speech) || 'default'
function activeSources(data) {
  const preference = data.sampleTargets ? data.sampleTargets[sourceKey(data)] : data.sampleSources
  if (!preference) return null
  try {
    return selection(data, preference)
  } catch {
    return { unavailable: true, ...(preference.suggest === true ? { suggest: true } : {}) }
  }
}

function roleReader(data, reader) {
  const choice = readers.normalize(data, reader, selection)
  if (
    readers.targetProfile(data, choice).protocol === 'moss' &&
    [choice.primary, choice.fallback].some(
      (s) => s && sampleRoute(data, s.profileId)?.protocol === 'moss',
    )
  )
    throw new Error('请为 MOSS 私有注册选择其他协议或本机作为制样来源。')
  return choice
}
function acceptsDirection(profile) {
  return (
    (profile.protocol === 'hub' && models.find((m) => m.id === profile.model)?.type === 'prompt') ||
    (profile.protocol === 'mimo' && profile.model === 'mimo-v2.5-tts-voicedesign')
  )
}
// Offer a copy of the model's local preferences. A role stores that choice
// separately, so later global changes cannot redirect pending samples.
function readerPreferences(data, targets) {
  const list = []
  for (const target of targets) {
    const profile = route(data, target.id)
    if (!profile.acceptsReference && !profile.requiresReference && profile.protocol !== 'moss')
      continue
    const preference =
      data.sampleTargets?.[routeScope(profile)] ?? (!target.id && data.sampleSources)
    if (!preference?.primary) continue
    try {
      const primary = preference.discover
        ? { ...preference.primary, voice: undefined }
        : preference.primary
      const choice = roleReader(data, {
        ...preference,
        primary,
        profileId: target.id,
        routeScope: target.scope,
      })
      list.push(choice)
    } catch {
      // Stale voices or account settings must be selected again manually.
    }
  }
  return list
}
async function verifyReader(service, data, p, consume = false) {
  const reader = roleReader(data, p.reader)
  await service.samples.readerTickets.verify(service, data, p, reader, sampleRoute, consume)
  return reader
}

// Choose unused source voices in the order explicitly saved for this reader.
// This only quotes a proposal. Each synthesis and fallback still needs consent.
async function suggest(service, data, p) {
  const choice = p.reader
    ? { ...(await verifyReader(service, data, p)), suggest: true }
    : activeSources(data)
  if (
    !choice?.suggest ||
    choice.unavailable ||
    !p.targetVoice ||
    (!p.reader && p.targetId !== '') ||
    p.emotion ||
    p.pin !== true
  )
    throw new Error('请先为当前朗读服务记住可用于自动选声的制样来源。')
  const { profile, voice } = target(data, p)
  if (profile.references?.some((r) => r.voice === voice))
    throw new Error('目标已绑定样音，请重新核对。')
  const used = new Set((profile.references || []).map((r) => r.sampleSource))
  return proposals(service, data, p, choice, used)
}

// Only opt-in template slots receive these values. Raw character names,
// character notes and book identifiers stay out of the sample request.
function sampleAttributes(profile, p) {
  if (profile.protocol !== 'custom' || !p.pin) return
  const { fields } = voiceSpec(profile.template)
  const result = {}
  if (fields.includes('role')) {
    const key = typeof p.roleKey === 'string' && p.roleKey.length <= 512 && p.roleKey
    result.role =
      p.narrator === true
        ? '旁白'
        : key
          ? 'speaker-' + digest(JSON.stringify([routeScope(profile), key])).slice(0, 12)
          : '对白'
  }
  if (fields.includes('age'))
    result.age =
      (Number.isInteger(p.voiceAge) &&
        ['child', 'juvenile', 'adult', 'middle', 'elder'][p.voiceAge]) ||
      'unknown'
  if (fields.includes('gender'))
    result.gender = p.voiceGender === 1 ? 'male' : p.voiceGender === 2 ? 'female' : 'neutral'
  if (Object.keys(result).length) return result
}
function sampleSpeech(plan) {
  return {
    role: plan.narrator ? '旁白' : '对白',
    language: plan.language,
    mood: '自然',
    prompt: plan.direction || '自然平稳，吐字清晰',
    ...(plan.direction ? { style: plan.direction } : {}),
    ...plan.attributes,
  }
}
// A local label is not a new voice. Compare the actual rendered selector,
// excluding changes in the stock sentence and language. Explicit IDs remain
// unique even when a template also sends an age, style or speaker parameter.
function planIdentity(profile, plan) {
  if (
    profile.protocol !== 'custom' ||
    !(plan.attributes || plan.direction) ||
    voiceSpec(profile.template).ids
  )
    return sampleIdentity(profile, plan.voice)
  const body = customBody(
    profile,
    {
      ...sampleSpeech(plan),
      text: 'sample',
      language: 'Chinese',
    },
    plan.voice.slice(online.length),
    1,
  )
  return sampleIdentity(profile, JSON.stringify(body))
}

function nextDirection(account, p, available) {
  if (
    !(
      account.protocol === 'custom' &&
      p.pin &&
      voiceSpec(account.template).description &&
      !voiceSpec(account.template).ids
    ) &&
    !account.sampleDesign &&
    !(account.protocol === 'mimo' && account.model === 'mimo-v2.5-tts-voicedesign') &&
    !(account.protocol === 'hub' && models.find((m) => m.id === account.model)?.type === 'prompt')
  )
    return
  if (account.model === 'irodori_tts') {
    const gender = p.voiceGender === 1 ? '男性' : p.voiceGender === 2 ? '女性' : '人'
    for (const quality of ['明るい', '穏やかな', '温かい', '深みのある', '爽やかな'])
      for (const pace of ['ゆっくり', '自然な速さで', '軽快に']) {
        const voice = online + quality + gender + 'の声で、' + pace + '話す。'
        if (available(voice)) return voice
      }
    return
  }
  const gender = p.voiceGender === 1 ? '男声' : p.voiceGender === 2 ? '女声' : '自然人声'
  const part = p.narrator ? '有声书旁白' : '自然对白'
  const qualities = ['清亮', '温柔', '低沉', '圆润', '通透', '沉稳', '朴实', '柔和', '明快', '平和']
  const registers = ['中音区', '偏低音区', '偏高音区', '中低音区', '中高音区']
  for (const pace of ['语速适中', '语速舒缓', '节奏轻快'])
    for (const range of registers)
      for (const tone of qualities) {
        const voice = online + [part, gender, tone, range, pace, '吐字清晰。'].join('，')
        if (available(voice)) return voice
      }
}
async function proposals(service, data, p, choice, used) {
  const skipLookup = p.reader && choice.discover && choice.fallback && p.queryFailed === true
  if (choice.discover && !p.discovery && !skipLookup) {
    const { profileId, routeScope } = choice.primary
    const account = sampleRoute(data, profileId)
    const search = account.protocol === 'fish' || p.reader ? randomUUID() : undefined
    if (search)
      service.samples.search = {
        id: search,
        revision: data.revision,
        profileId,
        language: p.language,
        expires: Date.now() + 5 * 60 * 1000,
        used: new Set(used),
        readerTicket: p.readerTicket,
      }
    return {
      query: {
        search,
        profileId,
        routeScope,
        protocol: account.protocol,
        host: new URL(account.url).host,
        plain: account.url.startsWith('http:'),
      },
    }
  }
  const quote = async (
    source,
    fallbackOf,
    account = source && sampleRoute(data, source.profileId),
  ) => {
    if (!source) return null
    const voices =
      account === systemProfile
        ? (await localRoute(service))?.voices || []
        : account.voices
            .filter((v) => !account.references?.some((r) => r.voice === v))
            .map((v) => online + v)
    const gender = p.voiceGender === 1 ? '男声' : p.voiceGender === 2 ? '女声' : ''
    const preferred =
      account.sampleDesign && gender
        ? voices.filter((v) => v.slice(online.length).startsWith(gender))
        : []
    const fixed = p.reader && source.voice
    const spec = account.protocol === 'custom' && voiceSpec(account.template)
    const description = spec && spec.description && !spec.ids
    const attributes = sampleAttributes(account, p)
    const available = (voice) => {
      if (!voice || used.has(sampleIdentity(account, voice))) return false
      if (!spec || spec.ids) return true
      return !used.has(
        planIdentity(account, {
          voice,
          attributes,
          narrator: p.narrator === true,
          direction: description ? voice.slice(online.length) : undefined,
        }),
      )
    }
    const selected = (
      fixed
        ? [source.voice]
        : description
          ? []
          : account.publicVoices
            ? voices
            : [...preferred, source.voice, ...voices]
    ).find((v) => voices.includes(v) && available(v))
    const voice = selected || (!fixed && nextDirection(account, p, available))
    if (!voice) return null
    const plan = prepare(data, { ...p, ...source, voice, fallbackOf }, !selected, account)
    if (attributes) plan.attributes = attributes
    if (description) {
      const direction = voice.slice(online.length)
      if (!textValue(direction, 128)) throw new Error('请核对制样声音描述。')
      plan.direction = direction
    }
    const label = account.publicVoices?.find((v) => voice === online + v.id)?.name
    if (label) plan.voiceName = label
    return plan
  }
  let primary = null
  const profiles = skipLookup
    ? []
    : choice.discover
      ? await candidates(service, data, choice.primary, p)
      : [sampleRoute(data, choice.primary.profileId)]
  for (const account of profiles) {
    const source = { ...choice.primary, routeScope: routeScope(account, choice.primary.profileId) }
    primary = await quote(source, undefined, account)
    if (primary) {
      used.add(planIdentity(account, primary))
      if (choice.discover) primary.discovered = true
      break
    }
  }
  const fallback = await quote(
    choice.fallback,
    choice.discover ? choice.primary : primary || choice.primary,
  )
  if (!primary && !fallback) throw new Error('已没有独立的来源音色，请补充音色或更换制样服务。')
  return { primary, fallback }
}

async function generate(service, data, p, plan) {
  await checkInstalled(service, plan)
  let source = sampleRoute(data, plan.profileId)
  if (plan.discovered) {
    const choice = p.reader ? roleReader(data, p.reader) : activeSources(data)
    if (!choice?.discover) throw new Error('制样偏好已变化，请重新查询。')
    const profiles = await candidates(service, data, choice.primary, p)
    source = profiles.find((profile) => profile.model === plan.model)
    const session = service.samples.discovery
    if (!session || session.discovery !== p.discovery || session.submitted)
      throw new Error('本次制样已提交，请先核对结果。')
    session.submitted = true
  }
  if (!source || routeScope(source, plan.profileId) !== plan.routeScope)
    throw new Error('制样服务已变化。')
  // Only stock text and reviewed voice directions reach the generating service.
  const speech = { text: plan.text, rate: 0, volume: 100 }
  const wav = plan.local
    ? await service.narrator.render(
        { ...speech, voice: plan.voice.slice(localPrefix.length), skipCache: true },
        true,
      )
    : source.sampleDesign
      ? await service.designSample(source, {
          text: plan.text,
          voice: plan.voice.slice(online.length),
          revision: data.revision,
          book: p.pin === true ? p.book : undefined,
          batchId: p.pin === true ? p.batchId : undefined,
        })
      : await service.performRender(
          plan.variant ? { ...source, voices: [plan.voice.slice(online.length)] } : source,
          {
            ...speech,
            voice: plan.voice,
            profileId: plan.profileId,
            routeScope: plan.routeScope,
            book: p.pin === true ? p.book : undefined,
            batchId: p.pin === true ? p.batchId : undefined,
            serviceRevision: data.revision,
            ...sampleSpeech(plan),
          },
          true,
        )
  const bytes = normalized(wav)
  return {
    bytes,
    text: plan.text,
    sampleSource: planIdentity(source, plan),
    fingerprint: digest(bytes),
  }
}
function target(data, p) {
  if (p.reader) return readers.checkDestination(data, p)
  const profile = route(data, p.targetId)
  if (profile && p.emotion === true) {
    checkEmotion(profile)
    return { profile, voice: emotionSlot }
  }
  if (
    !(profile?.requiresReference || profile?.acceptsReference) ||
    typeof p.targetVoice !== 'string' ||
    !p.targetVoice.startsWith(online) ||
    !profile.voices.includes(p.targetVoice.slice(online.length))
  )
    throw new Error('请选择支持参考音的 Hub、MiMo、Fish 或自定义配置。')
  return { profile, voice: p.targetVoice.slice(online.length) }
}

class Samples {
  constructor(directory, storage) {
    this.directory = join(directory, 'service-samples')
    this.storage = storage
    this.readerTickets = new readers.ReaderTickets()
  }
  path(id) {
    if (!valid(id)) throw new Error('样音编号无效。')
    return join(this.directory, id + '.bin')
  }
  async ensureDirectory() {
    await mkdir(this.directory, { recursive: true })
    const info = await lstat(this.directory)
    if (info.isSymbolicLink() || !info.isDirectory()) throw new Error('样音目录不可用。')
  }
  async read(profile, voice, headers) {
    const ref = sampleRef(profile, voice)
    if (!ref) throw new Error('请先在「独立制样」为此音色绑定样音。')
    try {
      await this.ensureDirectory()
      const path = this.path(ref.id)
      if (!(await lstat(path)).isFile()) throw new Error()
      const h = await open(path, 'r')
      let bytes
      try {
        if ((await h.stat()).size > 5 * 1024 * 1024) throw new Error()
        bytes = await h.readFile()
      } finally {
        await h.close()
      }
      const sample = JSON.parse(this.storage.decryptString(bytes))
      if (sample.signature !== signature(profile, voice) || sample.id !== ref.id) throw new Error()
      if (profile.linked && headers && sample.account !== digest(headers.Authorization))
        throw new Error()
      if (profile.protocol === 'hub' && identifier(sample.vid))
        return { vid: sample.vid, text: sample.text }
      const audio = Buffer.from(sample.audio, 'base64')
      const info = waveInfo(audio)
      if (info.sampleRate !== 24000 || info.frames < 48000 || info.frames > 480000)
        throw new Error()
      return { audio: sample.audio, text: sample.text }
    } catch {
      throw new Error('样音缺失、无法解锁或目标已变化，请重新绑定。')
    }
  }
  discard(token) {
    if (token === this.draft?.id) {
      clearTimeout(this.timer)
      this.draft = null
    }
  }
  candidate(revision, bytes, text, scope, vid, sampleSource) {
    const id = randomUUID()
    clearTimeout(this.timer)
    this.draft = { id, text, bytes: vid ? null : bytes, revision, scope, vid, sampleSource }
    this.timer = setTimeout(() => this.discard(id), 600000)
    this.timer.unref()
    return { ticket: id, bytes, text }
  }
  async persist(profile, voice, draft, account) {
    const id = randomUUID()
    try {
      const bytes = this.storage.encryptString(
        JSON.stringify({
          id,
          signature: signature(profile, voice),
          account,
          audio: draft.bytes?.toString('base64'),
          vid: draft.vid,
          text: draft.text,
        }),
      )
      await this.ensureDirectory()
      await writeFile(this.path(id), bytes, { flag: 'wx', mode: 0o600 })
      return id
    } catch {
      throw new Error('无法在本机加密保存样音。')
    }
  }

  // Price-free only. The quote fixes one source and destination for every
  // target. A saved preference alone never issues an approved call.
  async batchPlan(service, p, data) {
    const scope = usageScope(p)
    const choice = activeSources(data)
    if (
      !choice?.batch ||
      !scope.book ||
      !scope.batchId ||
      !service.canProtect() ||
      !Array.isArray(p.rows) ||
      p.rows.length < 2 ||
      p.rows.length > 8
    )
      throw new Error('请为本批 2 至 8 位角色核对免费制样来源。')
    const preview = structuredClone(data)
    const rows = []
    for (const item of p.rows) {
      const params = {
        ...scope,
        pin: true,
        targetId: '',
        targetVoice: item?.targetVoice,
        narrator: item?.narrator === true,
        language: item?.language,
        roleKey:
          typeof item?.roleKey === 'string' && item.roleKey.length <= 512
            ? item.roleKey
            : undefined,
        voiceAge: Number.isInteger(item?.voiceAge) ? item.voiceAge : -1,
        voiceGender: [1, 2].includes(item?.voiceGender) ? item.voiceGender : 0,
      }
      const { primary, fallback } = await suggest(service, preview, params)
      const plan = primary || fallback
      const source = sampleRoute(preview, plan.profileId)
      if (!batchSource(source) || plan.cost !== 0) throw new Error('仅支持零单价制样。')
      const voice = params.targetVoice.slice(online.length)
      preview.speech.references ??= []
      preview.speech.references.push({ voice, sampleSource: planIdentity(source, plan) })
      rows.push({
        ...params,
        profileId: plan.profileId,
        voice: plan.voice,
        routeScope: plan.routeScope,
        ...(primary ? {} : { fallbackOf: choice.primary, fallbackConfirmed: true }),
        model: plan.model,
        ...(plan.attributes ? { attributes: plan.attributes } : {}),
        host: plan.host,
        plain: plan.plain,
        language: plan.language,
      })
    }
    const ticket = randomUUID()
    this.batch = {
      ticket,
      ...scope,
      revision: data.revision,
      expires: Date.now() + 300000,
      rows,
      accounts: new Map(),
    }
    return {
      ticket,
      rows: rows.map(
        ({ voice, model, host, plain, language, targetVoice, fallbackOf, attributes }) => ({
          voice,
          model,
          host,
          plain,
          language,
          targetVoice,
          ...(attributes ? { attributes } : {}),
          backup: !!fallbackOf,
        }),
      ),
    }
  }
  async batchMake(service, p, data) {
    const pass = this.batch
    if (
      p.confirmed !== true ||
      p.authorized !== true ||
      !pass ||
      p.ticket !== pass.ticket ||
      pass.expires < Date.now() ||
      pass.revision !== data.revision ||
      pass.batchId !== p.batchId ||
      pass.book !== p.book ||
      p.targetVoice !== pass.rows[0]?.targetVoice
    )
      throw new Error('逐批授权已失效，请重新核对本组角色和来源。')
    this.batch = null
    const [row, ...rest] = pass.rows
    const checkAccount = async (profile, key) => {
      if (!profile.linked) return
      const account = digest((await service.headers(profile)).Authorization)
      if (pass.accounts.has(key) && pass.accounts.get(key) !== account)
        throw new Error('关联账号已更改，请重新核对本组制样授权。')
      pass.accounts.set(key, account)
      return account
    }
    const account = await checkAccount(data.speech, 'target')
    await checkAccount(sampleRoute(data, row.profileId), row.profileId)
    // Do not retry, switch sources or advance on a failed/uncertain request.
    const result = await this.run(
      service,
      { ...row, op: 'sampleMake', confirmed: true, revision: data.revision },
      data,
    )
    this.draft.batchTarget = row.targetVoice
    this.draft.batchAccount = account
    if (rest.length) this.draft.nextBatch = { ...pass, rows: rest, revision: data.revision + 1 }
    return result
  }
  async run(service, p, data) {
    const revision = data.revision
    if (revision !== p.revision) throw new Error('制样配置已更改，请重新确认。')
    if (p.op === 'sampleReaderCheck' && p.list === true) {
      const targets = routes(data)
      const original =
        p.previous?.profileId === '' &&
        data.providers?.find(
          ({ kind, value }) => kind === 'speech' && routeScope(value) === p.previous.routeScope,
        )?.value
      return {
        public: publicRoutes(data, targets, true),
        preferred: readerPreferences(data, targets),
        ...(original
          ? {
              recover: {
                protocol: original.protocol,
                model: original.model,
                host: new URL(original.url).host,
              },
            }
          : {}),
      }
    }
    if (p.op === 'sampleReaderVoice') {
      if (
        p.confirmed !== true ||
        !p.reader ||
        p.reader.voice ||
        p.reader.primary ||
        !textValue(p.voice, 128)
      )
        throw new Error('请核对角色描述与朗读模型。')
      const next = await service.transaction((d) => {
        if (d.revision !== revision) throw new Error('朗读配置已变化，请重新确认。')
        const profile = readers.targetProfile(d, p.reader)
        if (!acceptsDirection(profile)) throw new Error('所选模型不支持按描述设计声音。')
        if (profile.voices.includes(p.voice)) return
        profile.voices = validateVoices({ ...profile, voices: [...profile.voices, p.voice] })
        d.revision++
      })
      return { revision: next.revision }
    }
    if (p.op === 'sampleReaderCheck' || p.op === 'sampleReaderSlot') {
      const reader = roleReader(data, p.reader)
      const profile = readers.targetProfile(data, reader)
      await checkInstalled(service, reader.primary)
      await checkInstalled(service, reader.fallback)
      if (p.op === 'sampleReaderSlot') {
        if (!service.canProtect()) throw new Error('请先启用系统密钥保护。')
        return this.readerTickets.issue(service, data, p, reader, sampleRoute)
      }
      const result = { reader, spare: readers.spareSlot(profile) }
      if (!reader.voice && !reader.primary) {
        if (profile.hubDirectory) result.hubDirectory = true
        if (acceptsDirection(profile)) {
          result.direction = true
          result.pin = !!profile.hubPin
        }
        if (profile.protocol === 'fish' && profile.autoDesign) {
          const { designRank, designPrice, registerPrice, designLimit } = profile
          result.fish = { designRank, designPrice, registerPrice, designLimit }
        }
      }
      if (profile.protocol === 'moss' && !reader.voice && !reader.primary) {
        const { Authorization } = await service.headers(profile)
        if (reader.nativeDesign) result.designPrice = profile.designPrice
        else result.public = service.moss.castingVoices(data, Authorization)
      }
      return result
    }
    if (p.reader && !['sampleSuggest', 'sampleMake', 'sampleAttach'].includes(p.op))
      throw new Error('请重新核对独立朗读模型。')
    if (p.op.startsWith('sampleShelf')) return shelf(this, service, p, data, normalized)
    if (p.op === 'sampleLocal') return localRoute(service)
    if (p.op === 'sampleBatchPlan') return this.batchPlan(service, p, data)
    if (p.op === 'sampleBatchMake') return this.batchMake(service, p, data)
    if (p.op === 'sampleBatchDrop') {
      if (this.batch?.ticket === p.ticket) this.batch = null
      return null
    }
    if (p.op === 'sampleSuggest') return suggest(service, data, p)
    if (p.op === 'sampleStudio') {
      const { speech } = data
      if (
        !speech?.secret ||
        !['moss', 'fish'].includes(speech.protocol) ||
        speech.fishInline ||
        speech.protocol !== p.protocol
      )
        throw new Error('请先保存 MOSS 或 Fish 编号模式的朗读服务。')
      const draft = this.draft
      if (
        !draft?.sampleSource ||
        draft.id !== p.ticket ||
        draft.revision !== revision ||
        draft.scope ||
        !draft.bytes
      )
        throw new Error('请先在独立制样中生成新的候选样音。')
      // Just open the local preview. The studio separately checks usage rights,
      // the provider, the current account and the cost before any upload.
      return Buffer.from(draft.bytes)
    }
    if (p.op === 'sampleSources') {
      if (p.clear !== true) {
        await checkInstalled(service, p.primary)
        await checkInstalled(service, p.fallback)
      }
      const next = await service.transaction((d) => {
        if (d.revision !== revision) throw new Error('制样配置已更改，请重新确认。')
        const key = sourceKey(d)
        d.sampleTargets ??= {}
        delete d.sampleSources
        if (p.clear === true) delete d.sampleTargets[key]
        else {
          if (!d.sampleTargets[key] && Object.keys(d.sampleTargets).length >= 64)
            throw new Error('已记住 64 个朗读服务的制样来源，请先清理不再使用的偏好。')
          d.sampleTargets[key] = selection(d, p)
        }
        d.revision++
      })
      return service.state(next)
    }
    if (p.op === 'samplePlan') {
      await checkInstalled(service, p)
      return prepare(data, p)
    }
    if (p.op === 'sampleMake') {
      if (p.fallbackOf && p.fallbackConfirmed !== true)
        throw new Error('请单独确认备用制样服务及其费用。')
      if (p.confirmed !== true) throw new Error('请先确认制样接口和费用。')
      if (p.reader && (!p.targetVoice || !p.pin)) throw new Error('请核对制样目标。')
      let scope, plan
      if (p.pin && p.targetVoice) {
        const allowed = await suggest(service, data, p)
        plan = p.fallbackOf ? allowed.fallback : allowed.primary
        if (
          !plan ||
          plan.voice !== p.voice ||
          plan.routeScope !== p.routeScope ||
          plan.profileId !== p.profileId
        )
          throw new Error('制样来源已变化，请重新核对。')
        const destination = target(data, p)
        scope = signature(destination.profile, destination.voice)
      } else plan = prepare(data, p)
      if (p.reader) await verifyReader(service, data, p, true)
      const sample = await generate(service, data, p, plan)
      const destination = p.reader ? target(data, p).profile : data.speech
      if (p.pin && destination?.references?.some((r) => r.fingerprint === sample.fingerprint))
        throw new Error('制样服务返回了已用的录音，请更换声音。')
      const result = this.candidate(
        revision,
        sample.bytes,
        plan.text,
        scope,
        undefined,
        sample.sampleSource,
      )
      if (p.reader) this.draft.readerTicket = p.readerTicket
      return result
    }
    const { profile, voice } = target(data, p)
    if (p.op === 'sampleNarrator') {
      const ref = sampleRef(profile, voice)
      if (
        !ref ||
        p.emotion ||
        typeof p.targetId !== 'string' ||
        p.confirmed !== true ||
        typeof p.clear !== 'boolean' ||
        p.routeScope !== routeScope(profile, p.targetId) ||
        (p.clear && profile.narratorRef !== ref.id)
      )
        throw new Error('请核对已绑定的旁白样音与目标服务。')
      // Read only the local protected record. A Hub directory item must never
      // cause a catalogue lookup or an audio download during this operation.
      if (!p.clear) await this.read(profile, voice)
      const next = await service.transaction((d) => {
        if (d.revision !== revision) throw new Error('服务设置已改变，请重新核对旁白。')
        const current = target(d, p).profile
        if (sampleRef(current, voice)?.id !== ref.id) throw new Error('旁白样音已变更。')
        if (p.clear) delete current.narratorRef
        else current.narratorRef = ref.id
        d.revision++
      })
      return service.state(next)
    }
    const hub = profile.protocol === 'hub' ? new HubSession(profile.url, service.hub.send) : null
    const listen = async (vid) =>
      checkedWave(
        (await hub.send(hub.root + 'voices/' + vid + '/audio', undefined, 32 * 1024 * 1024)).bytes,
      )
    if (['sampleImport', 'sampleVoices', 'sampleVoice'].includes(p.op)) {
      if (!hub && (p.op !== 'sampleImport' || !['mimo', 'fish'].includes(profile.protocol)))
        throw new Error('请先选择支持此参考音的目标服务。')
      if (p.op === 'sampleVoices')
        return Array.from((await hub.voices()).values(), ({ id, name, text }) => ({
          id,
          name,
          text,
        }))
      const model = hub
        ? models.find((m) => m.id === profile.model)
        : { acceptsText: profile.protocol === 'fish', needsText: profile.protocol === 'fish' }
      const text = model.acceptsText && typeof p.text === 'string' ? p.text.trim() : ''
      if ((text && !textValue(text, 400)) || (model.needsText && !text))
        throw new Error('请填写参考音的准确逐字原文，最多 400 字。')
      const scope = signature(profile, voice)
      if (p.op === 'sampleImport') {
        if (p.confirmed !== true) throw new Error('请确认有权使用这份参考音。')
        return this.candidate(revision, normalized(checkedWave(p.bytes)), text, scope)
      }
      if (!identifier(p.vid) || !(await hub.voices()).has(p.vid))
        throw new Error('未找到此 Hub 音色，请刷新。')
      return this.candidate(revision, await listen(p.vid), text, scope, p.vid)
    }
    if (p.op === 'sampleRead') {
      const ref = await this.read(profile, voice)
      return {
        bytes: ref.vid ? await listen(ref.vid) : Buffer.from(ref.audio, 'base64'),
        text: ref.text,
      }
    }
    if (p.confirmed !== true || !['sampleAttach', 'sampleDetach'].includes(p.op))
      throw new Error('请先确认样音的目标服务。')
    const prior = sampleRef(profile, voice)
    let id, sampleSource, fingerprint
    if (p.op === 'sampleAttach') {
      const draft = this.draft
      if (!service.canProtect()) throw new Error('系统密钥保护不可用，无法保存样音。')
      if (!draft || draft.id !== p.ticket || revision !== draft.revision)
        throw new Error('样音预览已失效，请重新生成。')
      if (draft.readerTicket || p.reader) {
        if (!p.reader || !draft.readerTicket || p.readerTicket !== draft.readerTicket)
          throw new Error('请核对角色与样音去向。')
        await verifyReader(service, data, p)
      }
      if (
        draft.batchTarget &&
        (p.targetId !== '' || p.targetVoice !== draft.batchTarget || p.emotion)
      )
        throw new Error('请核对逐批授权的目标角色。')
      if (draft.scope && draft.scope !== signature(profile, voice))
        throw new Error('目标服务或音色已变化，请重新选择参考音。')
      const needsText =
        profile.protocol === 'fish' ||
        (profile.protocol === 'hub' && models.find((m) => m.id === profile.model)?.needsText) ||
        (profile.protocol === 'custom' && profile.template.includes('{{reference_text}}'))
      if (voice !== emotionSlot && needsText && !draft.text)
        throw new Error('此模型需要准确的样音原文，请选择有逐字稿的样音。')
      const account = profile.linked
        ? digest((await service.headers(profile)).Authorization)
        : undefined
      if (draft.batchAccount && account !== draft.batchAccount)
        throw new Error('关联账号已更改，请重新核对目标。')
      id = await this.persist(profile, voice, draft, account)
      sampleSource = draft.sampleSource
      if (draft.bytes) fingerprint = digest(draft.bytes)
    } else if (!prior) throw new Error('该音色没有绑定样音。')
    let next
    try {
      next = await service.transaction(async (d) => {
        if (d.revision !== revision) throw new Error('制样配置已更改，请重新确认。')
        const current = target(d, p).profile
        if (p.reader) {
          await verifyReader(service, d, p)
          if (!current.voices.includes(voice)) current.voices.push(voice)
        }
        if (voice === emotionSlot) {
          if (id) current.emotionId = id
          else delete current.emotionId
        } else {
          if (prior && current.narratorRef === prior.id) delete current.narratorRef
          current.references = (current.references || []).filter((ref) => ref.voice !== voice)
          if (id)
            current.references.push({
              voice,
              id,
              ...(sampleSource ? { sampleSource } : {}),
              ...(fingerprint ? { fingerprint } : {}),
            })
        }
        d.revision++
      })
    } catch (e) {
      if (id) await unlink(this.path(id)).catch(() => {})
      throw e
    }
    if (id) {
      if (p.reader) this.readerTickets.rows.delete(p.readerTicket)
      if (this.draft?.id === p.ticket && this.draft.nextBatch && !this.batch)
        this.batch = this.draft.nextBatch
      this.discard(p.ticket)
    }
    if (
      prior &&
      ![next.speech, ...next.profiles.map((p) => p.value)].some(
        (r) => r?.emotionId === prior.id || r?.references?.some((v) => v.id === prior.id),
      )
    ) {
      await this.ensureDirectory()
      await unlink(this.path(prior.id)).catch(() => {})
    }
    return service.state(next)
  }
}
module.exports = {
  Samples,
  roleReader,
  verifyReader,
  normalized,
  emotionSlot,
  activeSources,
  proposals,
  generate,
  designRoutes,
  batchSource,
}
