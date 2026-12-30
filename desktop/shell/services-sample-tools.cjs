'use strict'
const archive = require('./services-profiles.cjs')
const { online } = require('./services-audio.cjs')
const { HubSession, models } = require('./services-hub.cjs')
const { voiceDirectory } = require('./services-voices.cjs')
const { design } = require('./services-reading.cjs')
const { randomUUID, createHash } = require('node:crypto')

const helpers = [
  'qwen3_tts_voicedesign',
  'breeze-tts',
  'omnivoice',
  'qwen3_tts_customvoice',
  'irodori_tts',
  'supertonic',
]
const alternatives = [
  '温和自然的人声，吐字清晰，语速适中。',
  '女声，柔和圆润，语速舒缓，吐字清楚。',
  '男声，清朗温和，语调自然，语速适中。',
  '女声，明快清亮，语气自然，节奏轻快。',
  '男声，低沉浑厚，语速舒缓，沉稳从容。',
]
const japanese = ['明るく自然な声。', '落ち着いた温かい女性の声。', '低く穏やかな男性の声。']
const locale = {
  Chinese: 'zh',
  English: 'en',
  Japanese: 'ja',
  Korean: 'ko',
  French: 'fr',
  German: 'de',
  Spanish: 'es',
  Russian: 'ru',
}
function helperVoices(model) {
  const entry = helpers.includes(model) && models.find((m) => m.id === model)
  if (!entry) throw new Error('请选择支持独立制样的 Hub 模型。')
  return entry.type === 'preset' ? entry.voices : model === 'irodori_tts' ? japanese : alternatives
}

// A Fish account is enough to search. No invented reference ID, stored
// helper profile, or inherited private voice is needed for this source.
function lookup(data, id) {
  if (typeof id !== 'string' || !id.startsWith('fish-public:')) return archive.route(data, id)
  const [, model, profileId, ...extra] = id.split(':')
  const base = archive.route(data, profileId)
  if (
    extra.length ||
    profileId === undefined ||
    !['s3-pro-free', 's2.1-pro-free'].includes(model) ||
    base?.protocol !== 'fish' ||
    !base.secret
  )
    throw new Error('请重新选择 Fish 公共制样来源。')
  const { protocol, url, auth, secret, linked } = base
  return { protocol, url, auth, secret, linked, model, price: 0, publicOnly: true, voices: [] }
}
function publicRoutes(data, routes, independent = false) {
  const active = data.speech
  if (
    !independent &&
    !(active?.autoCast && active.requiresReference && !active.hubDirectory) &&
    !(active?.protocol === 'moss' && data.voicePolicy?.mode === 'design')
  )
    return []
  return routes
    .filter((r) => r.protocol === 'fish')
    .flatMap((r) =>
      ['s3-pro-free', 's2.1-pro-free'].map((model) => {
        const id = 'fish-public:' + model + ':' + r.id
        const profile = lookup(data, id)
        return {
          id,
          model,
          protocol: 'fish',
          host: r.host,
          price: 0,
          label: r.label + ' · 按角色查询',
          scope: archive.routeScope(profile, id),
          voices: [online + '制作时从公共库匹配'],
          references: [],
          publicOnly: true,
        }
      }),
    )
}

function provider(data, p) {
  if (p.confirmed !== true || typeof p.profileId !== 'string' || data.revision !== p.revision)
    throw new Error('请重新确认制样来源。')
  const source = lookup(data, p.profileId)
  if (
    !source ||
    !['hub', 'mimo', 'fish'].includes(source.protocol) ||
    source.protocol !== p.protocol ||
    (!source.secret && source.protocol !== 'hub') ||
    archive.routeScope(source, p.profileId) !== p.routeScope
  )
    throw new Error('所选制样服务已改变，请重新核对。')
  return source
}
async function catalogue(service, data, p, fetchPage, authorization) {
  const source = provider(data, p)
  if (source.protocol === 'hub') {
    const ready = await new HubSession(source.url, service.hub.send).instances()
    return helpers.filter((id) => ready.some((r) => r.modelId === id))
  }
  if (
    source.protocol !== 'fish' ||
    !['zh', 'en', 'ja', 'ko', 'fr', 'de', 'es', 'ru'].includes(p.language)
  )
    throw new Error('请选择 Fish 免费制样的音色语言。')
  const directory = voiceDirectory({
    protocol: 'fish',
    automatic: true,
    language: p.language,
    cursor: p.cursor,
  })
  const headers = authorization ?? (await service.headers(source))
  const page = directory.parse(await fetchPage(directory.url, headers))
  const key = headers.Authorization.slice(7)
  return {
    next: page.next,
    voices: page.voices
      .filter((v) => key.length < 6 || !JSON.stringify(v).includes(key))
      .map(({ id, name, gender, age }) => ({ id, name, gender, age })),
  }
}

function searchable(source) {
  return (
    source?.price === 0 &&
    !source.requiresReference &&
    !source.emotionId &&
    ((source.protocol === 'hub' && helpers.includes(source.model)) ||
      (source.protocol === 'fish' && !source.fishInline && source.model.endsWith('-free')))
  )
}
const sampleIdentity = (profile, voice) =>
  createHash('sha256')
    .update(JSON.stringify([archive.routeScope(profile), voice]))
    .digest('hex')
const account = (headers) => createHash('sha256').update(headers.Authorization).digest('hex')
// The role details and occupied voice IDs stay on this machine. Request one
// page at a time, only while the returned IDs cannot fill this role.
async function publicCandidates(service, data, source, p, fetchPage, auth) {
  const search = service.samples.search
  if (
    !search ||
    search.usedOnce ||
    search.readerTicket !== p.readerTicket ||
    p.search !== search.id ||
    search.revision !== data.revision ||
    search.profileId !== p.profileId ||
    search.language !== p.language ||
    search.expires < Date.now()
  )
    throw new Error('请重新确认本次公共音色查询。')
  search.usedOnce = true
  const seen = new Set()
  let cursor = ''
  for (let page = 1; page <= 100; page++) {
    if (page > 1) {
      if (
        service.samples.search !== search ||
        search.expires < Date.now() ||
        (await service.transaction()).revision !== data.revision ||
        (source.linked && account(await service.headers(source)) !== account(auth))
      )
        throw new Error('制样来源或账号已变化，请重新核对。')
    }
    const result = await catalogue(
      service,
      data,
      { ...p, cursor, language: locale[p.language] },
      fetchPage,
      auth,
    )
    const fresh = result.voices.slice(0, 40).filter((v) => !seen.has(v.id))
    const available = fresh.filter((v) => !search.used.has(sampleIdentity(source, online + v.id)))
    if (available.length) return available
    if (!result.next || (!fresh.length && result.voices.length)) break
    for (const v of fresh) seen.add(v.id)
    cursor = result.next
  }
  return []
}
// Only a user-confirmed GET may populate this short-lived candidate list.
// Never persist an external catalogue or inherit audio from another model.
async function discover(service, data, choice, p, fetchPage, validate) {
  const source = provider(data, p)
  if (p.reader) {
    choice = await require('./services-samples.cjs').verifyReader(service, data, p)
    const search = service.samples.search
    if (
      !search ||
      search.readerTicket !== p.readerTicket ||
      search.id !== p.search ||
      search.usedOnce ||
      search.expires < Date.now()
    )
      throw new Error('角色制样查询已失效。')
    if (source.protocol === 'hub') search.usedOnce = true
  } else if (p.readerTicket) throw new Error('请重新确认制样来源。')
  if (
    !choice?.discover ||
    choice.primary.profileId !== p.profileId ||
    choice.primary.routeScope !== p.routeScope ||
    !searchable(source) ||
    !Object.hasOwn(locale, p.language)
  )
    throw new Error('请重新确认自动制样来源和语言。')
  const auth = source.protocol === 'fish' ? await service.headers(source) : null
  const result = auth
    ? await publicCandidates(service, data, source, p, fetchPage, auth)
    : await catalogue(service, data, p, fetchPage)
  const candidates = auth
    ? result
    : result
        .filter((id) => id !== 'irodori_tts' || p.language === 'Japanese')
        .sort((a, b) => Number(b === source.model) - Number(a === source.model))
        .map((model) =>
          model === source.model
            ? { model }
            : validate('speech', {
                protocol: 'hub',
                url: source.url,
                auth: source.auth,
                price: 0,
                model,
                voices: helperVoices(model),
              }),
        )
  const discovery = randomUUID()
  service.samples.discovery = {
    discovery,
    candidates,
    expires: Date.now() + 5 * 60 * 1000,
    revision: data.revision,
    profileId: p.profileId,
    routeScope: p.routeScope,
    language: p.language,
    account: auth && account(auth),
    readerTicket: p.readerTicket,
  }
  return { discovery }
}

async function candidates(service, data, primary, p) {
  const found = service.samples.discovery
  const source = lookup(data, primary.profileId)
  if (
    !found ||
    found.discovery !== p.discovery ||
    found.readerTicket !== p.readerTicket ||
    found.expires < Date.now() ||
    found.revision !== data.revision ||
    found.profileId !== primary.profileId ||
    found.routeScope !== primary.routeScope ||
    found.language !== p.language ||
    !searchable(source) ||
    archive.routeScope(source, primary.profileId) !== primary.routeScope
  )
    throw new Error('制样候选已变化，请重新查询。')
  if (source.protocol === 'hub')
    return found.candidates.map((candidate) =>
      candidate.model === source.model ? source : candidate,
    )
  if (found.account !== account(await service.headers(source)))
    throw new Error('关联账号已更改，请重新查询公共音色。')
  const gender = ['neutral', 'male', 'female'][p.voiceGender]
  const age = ['child', 'juvenile', 'adult', 'middle', 'elder'][p.voiceAge]
  const score = (v) =>
    (gender && gender !== 'neutral'
      ? v.gender === gender
        ? 12
        : v.gender === 'neutral'
          ? 5
          : 0
      : 0) +
    (age && age === v.age ? 3 : 0) +
    Number(!!primary.voice?.endsWith(' · ' + v.id))
  const list = [...found.candidates].sort((a, b) => score(b) - score(a))
  return [{ ...source, publicOnly: false, voices: list.map((v) => v.id), publicVoices: list }]
}

// Build an independent preset on exactly the same origin and authentication
// scope. Do not inherit reader prompts, private attachments or uploaded files.
async function addHelper(service, p, validate) {
  const data = await service.transaction((d) => {
    const source = provider(d, p)
    const { protocol, url, auth } = source
    const { model, price, name } = p
    let voices
    if (protocol === 'hub') {
      voices = helperVoices(model)
    } else if (protocol === 'fish') {
      if (price !== 0 || !['s3-pro-free', 's2.1-pro-free'].includes(model))
        throw new Error('请选择 Fish 免费制样模型并确认价格为零。')
      voices = p.voices
    } else {
      if (model !== design) throw new Error('请选择 MiMo 声音设计模型。')
      voices = alternatives
    }
    const config = validate('speech', { protocol, url, auth, model, price, voices })
    if (source.secret)
      Object.assign(config, { secret: source.secret, linked: source.linked === true })
    archive.addProfile(d, { kind: 'speech', name, confirmed: true }, config)
    d.revision++
  })
  return service.state(data)
}
module.exports = {
  catalogue,
  addHelper,
  discover,
  candidates,
  searchable,
  lookup,
  publicRoutes,
  sampleIdentity,
}
