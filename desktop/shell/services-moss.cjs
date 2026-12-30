'use strict'

const { randomUUID, createHash } = require('node:crypto')
const { isIP } = require('node:net')
const { recordings } = require('./services-reference.cjs')
const { usageScope } = require('./services-usage.cjs')
const { validMossCursor } = require('./services-voices.cjs')
const { route, routeScope } = require('./services-profiles.cjs')
const { LocalPreviews, localSample } = require('./services-moss-local.cjs')
const sources = require('./services-moss-sources.cjs')
const { online, speechRequest, decodeSpeech, validateVoices } = require('./services-audio.cjs')

const root = 'https://api.moss.cn/v1/audio'
const checkLine = '你好，今天的故事从这里开始。'
const unresolved = '上次创建结果待确认。请先刷新私有音色，核对后再继续。'
const changed = '服务或账号已更改，请重新打开声音工作室。'
const digest = (value) => createHash('sha256').update(value).digest('hex')
const identity = (header) => digest('moss\n' + header)
const catalogueLimit = 18000
const validHeader = (value) =>
  typeof value === 'string' && /^Bearer [\x21-\x7e]{1,4096}$/.test(value)
const denied = [400, 401, 402, 403, 404, 413, 422, 429]
const details = ['ACTIVE', 'PENDING', 'PROCESSING', 'FAILED', 'UNKNOWN', 'UNAVAILABLE']

function clean(value, max, key, optional = false) {
  if (
    typeof value !== 'string' ||
    value.length > max ||
    !value.isWellFormed() ||
    (!optional && !value.trim()) ||
    /[\p{Cc}]|:\/\//u.test(value) ||
    (key.length >= 6 && value.includes(key))
  )
    throw new Error('请检查音色信息，勿填写密钥、网址或控制字符。')
  return value.trim()
}
function validID(id, key) {
  return (
    typeof id === 'string' &&
    id.length > 0 &&
    id.length <= 128 &&
    id !== 'null' &&
    !/[\p{Cc}\s,，]|sk-|:\/\/|[a-z]:[\\/]|\\\\/iu.test(id) &&
    id.isWellFormed() &&
    id !== key &&
    !(key.length >= 6 && id.includes(key))
  )
}
function displayName(id, raw, key) {
  try {
    const name = clean(raw, 160, key)
    if (
      name !== id &&
      !/^(null|\d+|Generated Voice [a-f\d-]{32,36})$/i.test(name) &&
      !/sk-|bearer\s|[a-z]:[\\/]|\\\\/i.test(name)
    )
      return name.slice(0, 80).toWellFormed()
  } catch {}
  return '私有音色 · ' + id.slice(-6)
}
function publicVoice(item) {
  return { id: item.id, name: item.label || item.name, status: item.status, hidden: !!item.hidden }
}
// A portable label is untrusted metadata. An imported ID never grants access
// and is only reconciled against a successful private catalogue refresh.
function portableLabels(items) {
  if (!Array.isArray(items) || items.length > 10000) throw new Error('音色标签列表无效。')
  const labels = new Map()
  for (const item of items) {
    const id = item?.id
    if (!validID(id, '') || !/^[\p{L}\p{N}_.-]+$/u.test(id)) continue
    const raw = item.label ?? ''
    const label =
      typeof raw === 'string' &&
      raw.length <= 50 &&
      raw.isWellFormed() &&
      !/[\p{Cc}/\\:@]|sk-|bearer\s|[A-Za-z0-9_-]{28,}/iu.test(raw)
        ? raw.trim()
        : ''
    const hidden = item.hidden === true
    if (!label && !hidden) continue
    const prior = labels.get(id)
    if (prior && (prior.label !== label || prior.hidden !== hidden)) labels.set(id, null)
    else if (prior !== null) labels.set(id, { id, label, hidden })
  }
  return [...labels.values()].filter(Boolean)
}
function listing(account) {
  return {
    voices: account.voices.map(publicVoice),
    pending: account.pending.map(({ id, name, role }) => ({ id, name, forActor: !!role })),
  }
}
// Include only the saved account's active route and copies of that protected
// credential. Never inspect unrelated accounts or expose an account digest.
function searchRoutes(p, ctx) {
  const current = ctx.settings.speech
  if (p.key || p.ticket || current?.protocol !== 'moss' || !current.secret) return []
  const matches = [{ id: '', scope: routeScope(current) }]
  for (const { id, kind, value } of ctx.settings.profiles || []) {
    if (kind !== 'speech' || value.protocol !== 'moss' || value.secret !== current.secret) continue
    matches.push({ id, scope: routeScope(value, id) })
    matches.push({ id: '', scope: routeScope(value) })
  }
  return matches
}
const catalogueStamp = (account) => digest(JSON.stringify(account.voices.map(publicVoice)))
function organize(account, p, key, stamp) {
  if (catalogueStamp(account) !== stamp)
    throw new Error('私有音色已变动，请关闭整理窗口后重新核对。')
  if (
    p.confirmed !== true ||
    !Array.isArray(p.keep) ||
    !p.keep.length ||
    p.keep.length > account.voices.length
  )
    throw new Error('请勾选要保留的音色并确认整理。')
  const ids = new Set(account.voices.map((v) => v.id))
  const keep = new Map()
  for (const row of p.keep) {
    if (!ids.has(row?.id) || keep.has(row.id))
      throw new Error('请核对当前账号的音色 ID，不能重复。')
    const label = row.name === undefined ? '' : clean(row.name, 50, key)
    if (/sk-|bearer\s|[a-z]:[\\/]|\\\\/iu.test(label))
      throw new Error('角色清单请勿包含密钥或文件路径。')
    keep.set(row.id, label)
  }
  for (const voice of account.voices) {
    voice.hidden = !keep.has(voice.id)
    const label = keep.get(voice.id)
    if (label) voice.label = label
  }
  return listing(account)
}
function library(data, owner) {
  return data.mossLibraries?.[owner] ?? { voices: [], pending: [], assigned: {} }
}
function write(data, owner) {
  data.mossLibraries ??= {}
  return (data.mossLibraries[owner] ??= library(data, owner))
}
// Private metadata belongs to the local account, even if an ID is no
// longer returned by the server. Never persist provider preview links.
function mergePrivate(data, account, fetched) {
  const imported = new Map(
    portableLabels(data.importedMossLabels ?? []).map((row) => [row.id, row]),
  )
  const old = new Map(account.voices.map((v) => [v.id, v]))
  const present = []
  for (const { id, name, status } of fetched.values()) {
    present.push({ ...imported.get(id), ...old.get(id), id, name, status })
    imported.delete(id)
    old.delete(id)
  }
  for (const item of old.values()) present.push({ ...item, status: 'UNAVAILABLE' })
  account.voices = present
  if (data.importedMossLabels) data.importedMossLabels = [...imported.values()]
}
function visiblePublic(account, entries) {
  // A private ID remains private if it also appears on the public endpoint.
  const owned = new Set(account.voices.map((v) => v.id))
  return entries.filter((v) => !owned.has(v.id))
}
function cachedPublic(account) {
  const cache = account.catalogue
  if (cache?.version !== 1 || !Array.isArray(cache.voices)) return null
  return visiblePublic(account, cache.voices)
}
function catalogueView(account) {
  const shared = cachedPublic(account)
  if (!shared) return null
  const voices = shared.map(({ id, name }) => ({ id, name, personal: false }))
  for (const v of account.voices)
    if (!v.hidden && v.status === 'ACTIVE')
      voices.push({ id: v.id, name: v.label || v.name, personal: true })
  return {
    publicCount: shared.length,
    privateCount: voices.length - shared.length,
    availableCount: voices.length,
    syncedAt: account.catalogue.syncedAt,
    voices,
  }
}
function find(account, id) {
  const voice = account.voices.find((v) => v.id === id)
  if (!voice) throw new Error('未找到该私有音色，请刷新列表。')
  return voice
}
function active(account, id) {
  const voice = find(account, id)
  if (voice.hidden || voice.status !== 'ACTIVE') throw new Error('该音色暂不可选用。')
  return voice
}
function checkPending(account, role) {
  if (role && account.assigned[role]) throw new Error('此角色已有专属音色，请先核对已有绑定。')
  if (account.pending.some((p) => p.role === role)) throw new Error(unresolved)
}
function parse(bytes) {
  try {
    return JSON.parse(bytes.toString('utf8'))
  } catch {
    throw new Error('MOSS 返回的数据不完整。')
  }
}

// These are links returned by MOSS itself. No renderer-provided URL or host
// can reach the downloader. Cookies, authorization and redirects are disabled.
function sampleURL(raw, key) {
  if (
    typeof raw !== 'string' ||
    raw.length > 8192 ||
    !/^https:\/\//i.test(raw) ||
    /[\s\\]/.test(raw) ||
    (key.length >= 6 && raw.includes(key))
  )
    return null
  try {
    const url = new URL(raw)
    const host = url.hostname.replace(/\.$/, '')
    if (
      url.username ||
      url.password ||
      url.hash ||
      url.port ||
      isIP(host) ||
      !/^[a-z0-9.-]+\.[a-z]{2,}$/i.test(host) ||
      /\.(local|internal|localhost|lan|home|arpa)$/i.test(host)
    )
      return null
    return url.href
  } catch {
    return null
  }
}
function previewLinks(item, key) {
  return [
    ...new Set(
      ['preview_audio_url', 'audio_sample_url']
        .flatMap((tag) => [item[tag], item.display_assets?.[tag]])
        .map((raw) => sampleURL(raw, key))
        .filter(Boolean),
    ),
  ]
}

// Match Cloud.voices: both directories share the same cursor contract.
// Refuse a truncated directory rather than turning its missing IDs into
// unavailable voices in the next local transaction.
async function* pages(ctx, personal, exact = '', allLanguages = false) {
  const seen = new Set()
  const kind = personal ? '私有' : '公用'
  // Unfiltered public pages are larger than the language-specific ones.
  const size = !personal && allLanguages ? 100 : 150
  const maxCursors = Math.ceil((60 * 150) / size)
  let cursor = ''
  do {
    const url = new URL(root + '/voices/' + (personal ? 'private' : 'public'))
    url.searchParams.set('limit', String(size))
    if (!personal && !allLanguages) url.searchParams.set('language', 'zh-CN')
    if (cursor) url.searchParams.set('after', cursor)
    if (exact) url.searchParams.set('keyword', exact)
    const page = parse(await ctx.request(url.href))
    if (
      !Array.isArray(page?.data) ||
      page.data.length > size ||
      page.data.some((item) => !item || typeof item !== 'object' || Array.isArray(item))
    )
      throw new Error('MOSS ' + kind + '音色列表格式有误。')
    if (
      (page.has_more !== undefined && typeof page.has_more !== 'boolean') ||
      (page.has_more === undefined && page.next_cursor)
    )
      throw new Error('MOSS ' + kind + '音色分页异常。')
    ctx.pageLoaded?.(personal, page.data.length)
    yield page.data
    if (!page.has_more) break
    cursor = page.next_cursor
    if (
      !validMossCursor(cursor) ||
      !cursor.isWellFormed() ||
      seen.has(cursor) ||
      seen.size >= maxCursors
    )
      throw new Error('MOSS ' + kind + '音色分页异常。')
    seen.add(cursor)
  } while (cursor)
}

async function fetchVoices(ctx, exact = '') {
  const voices = new Map()
  for await (const items of pages(ctx, true, exact)) {
    for (const item of items) {
      const id = validID(item?.id, ctx.key) ? item.id : item?.voice_id
      if (!validID(id, ctx.key) || (exact && id !== exact)) continue
      const attrs = item.characteristics
      const raw = item.name || item.voice_name || attrs?.name || attrs?.voice_name
      const status = String(item.status || attrs?.status || 'UNKNOWN').toUpperCase()
      voices.set(id, {
        id,
        name: displayName(id, raw, ctx.key),
        status: details.includes(status) ? status : 'UNKNOWN',
        links: previewLinks(item, ctx.key),
      })
    }
    if (exact && voices.has(exact)) break
  }
  return voices
}

async function publicRoster(ctx, allLanguages = false) {
  const voices = new Map()
  const label = (value) => {
    if (
      typeof value !== 'string' ||
      value.includes(ctx.key) ||
      /[\p{Cc}]|:\/\/|sk-|bearer\s|[a-z]:[\\/]|\\\\/iu.test(value)
    )
      return ''
    return value.trim().slice(0, 80).toWellFormed()
  }
  for await (const items of pages(ctx, false, '', allLanguages)) {
    for (const item of items) {
      const id = validID(item.id, ctx.key) ? item.id : item.voice_id
      if (!validID(id, ctx.key)) continue
      const status = item.status || item.characteristics?.status || 'ACTIVE'
      if (
        item.personal ||
        item.private ||
        item.hidden ||
        typeof status !== 'string' ||
        status.trim().toUpperCase() !== 'ACTIVE' ||
        (item.visibility && String(item.visibility).toLowerCase() !== 'public')
      ) {
        voices.delete(id)
        continue
      }
      const field = (k) => label(item[k]) || label(item.characteristics?.[k])
      const tags = [field('tone')]
      if (Array.isArray(item.tags)) tags.push(...item.tags.slice(0, 20).map(label))
      if (Array.isArray(item.voice_tags))
        for (const tag of item.voice_tags.slice(0, 20))
          tags.push(label(tag?.tag_key), label(tag?.label_zh))
      const languages = [field('language'), field('language_code'), field('locale')]
      for (const list of [
        item.languages,
        item.characteristics?.languages,
        item.supported_languages,
      ])
        if (Array.isArray(list)) languages.push(...list.slice(0, 32).map(label))
      const zh =
        /mandarin|普通话/i.test(field('accent')) ||
        languages.some((l) => /^(?:zh|cmn)(?:[-_]|$)|chinese|mandarin|中文|普通话/i.test(l))
      voices.set(id, {
        id,
        name: field('name') || field('voice_name') || id,
        gender: field('gender'),
        age: field('age_range'),
        accent: field('accent'),
        tags: [...new Set(tags.filter(Boolean))].join(' ').slice(0, 400).toWellFormed(),
        ...(allLanguages && (zh || languages.some(Boolean)) ? { zh } : {}),
      })
    }
  }
  return [...voices.values()]
}

async function listen(ctx, links) {
  for (const link of links) {
    if (!link) continue
    try {
      const bytes = await ctx.sample(link)
      if (bytes.length < 100) continue
      const head = bytes.toString('latin1', 0, 4)
      if (head === 'RIFF' && bytes.toString('latin1', 8, 12) === 'WAVE')
        return { mime: 'audio/wav', bytes: decodeSpeech({ protocol: 'hub' }, { bytes }) }
      if (head.startsWith('ID3') || (bytes[0] === 255 && (bytes[1] & 0xe6) === 0xe2))
        return { mime: 'audio/mpeg', bytes }
    } catch {}
  }
  return null
}

function prepare(p, ctx) {
  const { mode, price } = p
  if (
    !['preview', 'create', 'register', 'speak'].includes(mode) ||
    !Number.isFinite(price) ||
    price < 0 ||
    price > 1_000_000
  )
    throw new Error('请核对操作与单价，免费填 0。')
  const role = p.roleKey === undefined ? '' : digest(clean(p.roleKey, 256, ctx.key))
  if (role && (!['create', 'register'].includes(mode) || p.key || p.ticket))
    throw new Error('角色设计需使用已配置的 MOSS 服务。')
  const plan = {
    scope: usageScope(p),
    mode,
    role,
    owner: ctx.owner,
    revision: ctx.revision,
    expires: Date.now() + 300000,
  }
  if (mode === 'register' || mode === 'create') {
    checkPending(ctx.data, role)
    plan.name = clean(p.name ?? '', 50, ctx.key, mode === 'register')
  }
  if (mode === 'register') {
    if (p.authorized !== true) throw new Error('请确认已获授权使用这段录音。')
    plan.clip = recordings([p.clip])[0].bytes
    if (role) plan.sampleId = p.sampleId
  } else if (mode === 'speak') {
    const voice = active(ctx.data, p.voice)
    const profile = {
      protocol: 'moss',
      model: p.model || 'moss-tts-2.0-pro-preview',
      voices: [voice.id],
    }
    validateVoices(profile)
    plan.body = speechRequest(profile, { voice: online + voice.id, text: checkLine }).body
  } else {
    plan.body = {
      model: 'moss-voice-design-2.0',
      input: clean(p.sample, role ? 80 : 300, ctx.key),
      instruction: clean(p.brief, 800, ctx.key),
      response_format: 'mp3',
      delivery_method: 'url',
      create_voice: mode === 'create',
    }
  }
  plan.characters = plan.body ? Array.from(plan.body.input).length : 0
  plan.cost = Math.ceil(price * (mode === 'register' ? 1000000 : plan.characters * 100))
  return plan
}

class MossStudio {
  constructor() {
    this.snapshots = new WeakMap()
    this.plans = new Map()
    this.links = new Map()
    this.active = new Set()
    this.roster = null
    this.sessions = new Map()
    this.organizations = new Map()
    this.previews = new LocalPreviews()
    this.sampling = new Set()
  }

  produced(auth, profile, speech, wav) {
    if (!this.local) return
    try {
      this.previews.produced(identity(auth), auth, profile, speech, wav)
    } catch {}
  }

  split(wav, parts, speeches) {
    try {
      this.previews.split(wav, parts, speeches)
    } catch {}
  }

  catalogue(data, auth, voices) {
    const own = library(data, identity(auth))
    const labels = new Map(own.voices.map((v) => [v.id, v]))
    return voices
      .filter((v) => !labels.get(v.id)?.hidden)
      .map((v) => ({ id: v.id, name: labels.get(v.id)?.label || v.name }))
  }

  // Prepare both lists without holding the settings lock. The opaque handle
  // belongs to this process and carries neither an authorization nor a URL.
  async prepareCatalogue({ authorization, revision, confirmed, request, pageLoaded }) {
    if (confirmed !== true) throw new Error('请先确认同步 MOSS 公用和私有音色。')
    if (!validHeader(authorization) || !Number.isSafeInteger(revision) || revision < 0)
      throw new Error(changed)
    const ctx = { key: authorization.slice(7), request, pageLoaded }
    const shared = await publicRoster(ctx, true)
    if (!shared.length) throw new Error('未取得可用的 MOSS 公用音色，已保留原目录。')
    const rank = (v) => (v.zh === true ? 0 : v.zh === false ? 2 : 1)
    shared.sort((a, b) => rank(a) - rank(b))
    const personal = await fetchVoices(ctx)
    const snapshot = Object.freeze({ publicCount: shared.length, privateCount: personal.size })
    this.snapshots.set(snapshot, {
      revision,
      owner: identity(authorization),
      shared,
      personal,
      syncedAt: Date.now(),
    })
    return snapshot
  }

  // Called synchronously on the settings transaction's draft, after the
  // service has re-opened its credential (a linked key can rotate in place).
  commitCatalogue(data, snapshot, verifiedAuthorization) {
    const result = this.snapshots.get(snapshot)
    if (
      !result ||
      !validHeader(verifiedAuthorization) ||
      result.owner !== identity(verifiedAuthorization) ||
      result.revision !== data.revision ||
      Date.now() - result.syncedAt > 300000
    )
      throw new Error(changed)
    this.snapshots.delete(snapshot)
    const { owner, personal, shared, syncedAt } = result
    const account = { ...library(data, owner) }
    const labels = { importedMossLabels: data.importedMossLabels }
    mergePrivate(labels, account, personal)
    account.catalogue = { version: 1, syncedAt, voices: shared }
    const view = catalogueView(account)
    if (!view.publicCount) throw new Error('未取得可用的 MOSS 公用音色，已保留原目录。')
    if (view.availableCount > catalogueLimit)
      throw new Error('可用音色超过 18000 项，已保留原目录。')
    ;(data.mossLibraries ??= {})[owner] = account
    if (data.importedMossLabels) data.importedMossLabels = labels.importedMossLabels
    return view
  }

  hasCatalogue(data, authorization) {
    if (!validHeader(authorization)) return false
    const cache = library(data, identity(authorization)).catalogue
    return cache?.version === 1 && Array.isArray(cache.voices)
  }

  cachedCatalogue(data, authorization) {
    if (!validHeader(authorization)) return null
    return catalogueView(library(data, identity(authorization)))
  }

  castingVoices(data, authorization) {
    if (!validHeader(authorization)) return []
    return (cachedPublic(library(data, identity(authorization))) || []).map((v) => ({ ...v }))
  }

  discard(planId) {
    const plan = this.plans.get(planId)
    if (!plan) return
    this.plans.delete(planId)
    clearTimeout(plan.timer)
  }

  // The sampler has no private-asset operations, names or arbitrary model
  // fields. It uses the same preview contract as the manual studio.
  async previewSample(ctx, { text, voice, price }) {
    const key = ctx.authorization.slice(7)
    const args = { ...ctx, key }
    const plan = prepare({ mode: 'preview', price, sample: text, brief: voice }, args)
    const { sample } = await this.submit(args, plan)
    return sample
  }

  async run(p, ctx) {
    const owner = identity(ctx.authorization)
    let readerScope = ''
    const nativeDesign = p.reader?.nativeDesign === true
    if (p.reader) {
      const profile = route(ctx.data, p.reader.profileId)
      if (
        p.key ||
        p.ticket ||
        profile?.protocol !== 'moss' ||
        profile.mossOwner !== owner ||
        p.reader.voice ||
        (nativeDesign ? p.reader.primary || p.op.startsWith('mossSource') : !p.reader.primary) ||
        p.reader.routeScope !== routeScope(profile, p.reader.profileId) ||
        ![
          'mossRoles',
          'mossSource',
          'mossSourceMake',
          'mossSourceDrop',
          'mossPlan',
          'mossSubmit',
          'mossAdmit',
        ].includes(p.op)
      )
        throw new Error(changed)
      readerScope = p.reader.routeScope
      if (p.op !== 'mossRoles' && !p.matchSession) throw new Error(changed)
      if (
        p.op === 'mossPlan' &&
        (p.mode !== (nativeDesign ? 'create' : 'register') ||
          !p.roleKey ||
          (nativeDesign && p.price !== profile.designPrice))
      )
        throw new Error(changed)
    }
    ctx = {
      ...ctx,
      owner,
      key: ctx.authorization.slice(7),
      settings: ctx.data,
      data: library(ctx.data, owner),
    }
    const mutate = (fn) => ctx.change((d) => fn(write(d, owner), d))
    const linkKey = (id) => owner + '/' + id
    if (p.matchSession) {
      const session = this.sessions.get(p.matchSession)
      if (
        !session ||
        session.owner !== owner ||
        session.readerScope !== readerScope ||
        session.nativeDesign !== nativeDesign ||
        Date.now() > session.expires
      )
        throw new Error(changed)
    }
    if (['mossPublic', 'mossAdmit', 'mossRoles'].includes(p.op) && (p.key || p.ticket))
      throw new Error('自动选声需使用已配置的 MOSS 账号。')
    const sourceRole = () => {
      const role = digest(clean(p.roleKey, 256, ctx.key))
      if (!this.sessions.get(p.matchSession)?.roles.has(role) || p.key || p.ticket)
        throw new Error(changed)
      checkPending(ctx.data, role)
      return role
    }
    switch (p.op) {
      case 'mossSource':
      case 'mossSourceMake':
      case 'mossSourceDrop': {
        const role = sourceRole()
        const key = owner + '/' + role
        if (this.sampling.has(key)) throw new Error('当前角色样音正在处理。')
        this.sampling.add(key)
        try {
          return await sources.source(ctx, p, role, mutate)
        } finally {
          this.sampling.delete(key)
        }
      }
      case 'mossPublic': {
        let voices = cachedPublic(ctx.data)
        if (voices) {
          voices = voices.map((v) => ({ ...v }))
        } else {
          if (p.cachedOnly === true) throw new Error('音色目录已变化，请重新确认。')
          if (p.confirmed !== true) throw new Error('请先确认匹配 MOSS 公用音色。')
          voices = visiblePublic(ctx.data, await publicRoster(ctx))
        }
        this.roster = {
          owner,
          ids: new Set(voices.map((v) => v.id)),
          expires: Date.now() + 15 * 60000,
        }
        return voices
      }
      case 'mossRoles': {
        if (!Array.isArray(p.roles) || p.roles.length > 150)
          throw new Error('请选择最多 150 位角色。')
        const roles = p.roles.map((name) => {
          const role = digest(clean(name, 256, ctx.key))
          const id = ctx.data.assigned[role]
          return {
            pending: ctx.data.pending.some((v) => v.role === role),
            voice: id ? publicVoice(find(ctx.data, id)) : null,
          }
        })
        const session = randomUUID()
        if (this.sessions.size >= 8) this.sessions.delete(this.sessions.keys().next().value)
        this.sessions.set(session, {
          owner,
          readerScope,
          nativeDesign,
          roles: new Set(p.roles.map((v) => digest(v.trim()))),
          expires: Date.now() + 30 * 60000,
        })
        const created = p.batchId
          ? Object.values(ctx.data.batches ?? {}).filter((id) => id === p.batchId).length
          : 0
        return { roles, session, created, cachedPublic: cachedPublic(ctx.data)?.length ?? null }
      }
      case 'mossAdmit': {
        if (
          p.confirmed !== true ||
          !Array.isArray(p.assignments) ||
          !p.assignments.length ||
          p.assignments.length > 150
        )
          throw new Error('请先确认角色音色。')
        await ctx.change((d) => {
          const account = library(d, owner)
          const shared = cachedPublic(account)
          const candidates = shared && new Set(shared.map((v) => v.id))
          const privateIds = new Set(account.voices.map((v) => v.id))
          const ids = new Set()
          for (const entry of p.assignments) {
            const role = digest(clean(entry.roleKey, 256, ctx.key))
            if (readerScope && !this.sessions.get(p.matchSession)?.roles.has(role))
              throw new Error(changed)
            const id = entry.id
            if (!validID(id, ctx.key) || ids.has(id)) throw new Error('请为角色选择不同的音色。')
            if (account.pending.some((v) => v.role === role)) throw new Error(unresolved)
            if (account.assigned[role]) {
              if (active(account, account.assigned[role]).id !== id)
                throw new Error('此角色已有专属音色，请核对绑定。')
            } else if (
              this.roster?.owner !== owner ||
              this.roster.expires < Date.now() ||
              !this.roster.ids.has(id) ||
              privateIds.has(id) ||
              (candidates && !candidates.has(id))
            )
              throw new Error('公用音色不可用，请重新获取。')
            ids.add(id)
          }
          const profile = route(d, p.reader?.profileId)
          const voices = [...new Set([...profile.voices, ...ids])]
          if (voices.length > catalogueLimit) throw new Error('当前服务的音色列表已满，请先整理。')
          if (voices.length !== profile.voices.length) {
            profile.voices = voices
            d.revision++
          }
        })
        return true
      }
      case 'mossList':
        return p.context === true
          ? { ...listing(ctx.data), searchRoutes: searchRoutes(p, ctx) }
          : listing(ctx.data)
      case 'mossOrganizeStart': {
        const current = listing(ctx.data)
        if (!current.voices.length) throw new Error('请先刷新当前账号的私有音色。')
        const organization = randomUUID()
        if (this.organizations.size >= 8)
          this.organizations.delete(this.organizations.keys().next().value)
        this.organizations.set(organization, {
          owner,
          revision: ctx.revision,
          stamp: catalogueStamp(ctx.data),
          expires: Date.now() + 15 * 60 * 1000,
        })
        return { ...current, organization, searchRoutes: searchRoutes(p, ctx) }
      }
      case 'mossOrganize': {
        const session = this.organizations.get(p.organization)
        if (
          !session ||
          session.owner !== owner ||
          session.revision !== ctx.revision ||
          Date.now() > session.expires
        )
          throw new Error('账号或整理清单已变化，请重新打开批量整理。')
        this.organizations.delete(p.organization)
        let result
        await mutate((account) => {
          result = organize(account, p, ctx.key, session.stamp)
        })
        return result
      }
      case 'mossRole': {
        const role = digest(clean(p.roleKey, 256, ctx.key))
        const id = ctx.data.assigned[role]
        return {
          pending: ctx.data.pending.some((v) => v.role === role),
          voice: id ? publicVoice(find(ctx.data, id)) : null,
        }
      }
      case 'mossSync': {
        const fetched = await fetchVoices(ctx)
        let result
        await mutate((account, d) => {
          mergePrivate(d, account, fetched)
          result = listing(account)
        })
        for (const k of this.links.keys()) if (k.startsWith(owner + '/')) this.links.delete(k)
        for (const { id, links } of fetched.values())
          if (links.length) this.links.set(linkKey(id), links)
        return result
      }
      case 'mossEdit': {
        const ids = p.ids
        if (
          !Array.isArray(ids) ||
          !ids.length ||
          ids.length > 10000 ||
          new Set(ids).size !== ids.length
        )
          throw new Error('请选择要整理的私有音色。')
        const rename = p.name !== undefined
        if (
          rename
            ? ids.length !== 1 || p.hidden !== undefined
            : typeof p.hidden !== 'boolean' || (p.hidden && p.confirmed !== true)
        )
          throw new Error('请确认要移除的音色。')
        const name = rename ? clean(p.name, 50, ctx.key) : ''
        let result
        await mutate((account) => {
          const entries = new Map(account.voices.map((v) => [v.id, v]))
          for (const id of ids) {
            const item = entries.get(id)
            if (!item) throw new Error('私有音色已更改，请刷新。')
            if (rename) item.label = name
            else item.hidden = p.hidden
          }
          result = listing(account)
        })
        return result
      }
      case 'mossResolve': {
        if (p.confirmed !== true || this.active.has(p.id)) throw new Error(unresolved)
        let result, sampleId
        await mutate((account) => {
          const task = account.pending.find((item) => item.id === p.id)
          if (!task) throw new Error('没有对应的待确认记录。')
          if (task.role && p.voice) {
            account.assigned[task.role] = active(account, p.voice).id
            if (account.sourceRoles?.[task.role]?.id) {
              sampleId = account.sourceRoles[task.role].id
              delete account.sourceRoles[task.role].id
            }
            if (task.batchId) (account.batches ??= {})[task.role] = task.batchId
          }
          account.pending = account.pending.filter((item) => item.id !== p.id)
          result = listing(account)
        })
        if (sampleId) await sources.release(ctx, sampleId).catch(() => {})
        return result
      }
      case 'mossLocalSample':
        return localSample(
          this.local,
          ctx,
          find(ctx.data, p.voice),
          searchRoutes(p, ctx),
          p.localRole,
        )
      case 'mossSample': {
        const voice = find(ctx.data, p.voice)
        const key = linkKey(voice.id)
        const sample = await listen(ctx, this.links.get(key) || [])
        if (sample) return sample
        const local = await localSample(this.local, ctx, voice, searchRoutes(p, ctx), p.localRole)
        if (local) return local
        const refreshed = (await fetchVoices(ctx, voice.id)).get(voice.id)
        if (!refreshed) throw new Error('当前账号下未找到此私有音色，请刷新。')
        this.links.set(key, refreshed.links)
        const renewed = await listen(ctx, refreshed.links)
        if (!renewed && refreshed.status !== 'ACTIVE')
          throw new Error('此私有音色当前不可用，请刷新后再试。')
        return renewed
      }
      case 'mossPlan': {
        if (nativeDesign) sourceRole()
        const options =
          p.roleKey !== undefined && p.mode === 'register'
            ? await sources.fromDraft(ctx, p, sourceRole())
            : p
        const plan = prepare(options, ctx)
        if (readerScope) plan.readerScope = readerScope
        const planId = randomUUID()
        if (this.plans.size >= 12) this.discard(this.plans.keys().next().value)
        plan.timer = setTimeout(() => this.discard(planId), 300000)
        plan.timer.unref()
        this.plans.set(planId, plan)
        return { planId, cost: plan.cost / 1e6, characters: plan.characters }
      }
      case 'mossSubmit': {
        const plan = this.plans.get(p.planId)
        if (p.confirmed !== true) throw new Error('请先确认发送内容和费用。')
        if (
          !plan ||
          plan.owner !== owner ||
          (nativeDesign &&
            (plan.mode !== 'create' || !this.sessions.get(p.matchSession)?.roles.has(plan.role))) ||
          (readerScope && !nativeDesign && plan.mode !== 'register') ||
          (plan.readerScope || '') !== readerScope ||
          plan.revision !== ctx.revision ||
          plan.expires < Date.now()
        )
          throw new Error(changed)
        this.discard(p.planId)
        return this.submit(ctx, plan, p.planId)
      }
      default:
        throw new Error('未知声音工作室操作。')
    }
  }

  async submit(ctx, plan, id) {
    const { mode, body, name, role } = plan
    if (mode === 'preview' || mode === 'speak') {
      await ctx.reserve(plan, (d) => {
        if (mode === 'speak') active(library(d, ctx.owner), body.voice_id)
      })
      if (mode === 'speak') {
        const bytes = await ctx.request(root + '/speech', body, 24 * 1024 * 1024)
        return {
          sample: { bytes: decodeSpeech({ protocol: 'moss' }, { bytes }), mime: 'audio/wav' },
        }
      }
      const response = parse(await ctx.request(root + '/voice/generations', body))
      const sample =
        response?.status === 'SUCCESS' && (await listen(ctx, [sampleURL(response.url, ctx.key)]))
      if (!sample) throw new Error('未能取得试听音频。本次生成可能已计费，请先核对用量。')
      return { sample }
    }

    // Record the attempt and its budget hold together before issuing exactly one
    // POST. A restart or lost response must never silently create another voice.
    this.active.add(id)
    try {
      await ctx.reserve(plan, (d) => {
        const account = write(d, ctx.owner)
        checkPending(account, role)
        if (plan.sampleId && account.sourceRoles?.[role]?.id !== plan.sampleId)
          throw new Error(changed)
        const batchId = role && plan.scope.batchId
        if (batchId && (plan.readerScope || d.voicePolicy?.mode === 'design')) {
          const count =
            Object.values(account.batches ?? {}).filter((id) => id === batchId).length +
            account.pending.filter((p) => p.batchId === batchId).length
          if (count >= (d.voicePolicy?.limit ?? 10)) throw new Error('已达到本批自动设计上限。')
        }
        account.pending.push({ id, name: name || '录音注册', role, batchId })
      })
      let item, link
      try {
        if (mode === 'register') {
          const form = new FormData()
          form.append('audio_sample', new Blob([plan.clip], { type: 'audio/wav' }), 'sample.wav')
          if (name) form.append('name', name)
          const result = parse(await ctx.request(root + '/voices', form))
          if (!validID(result?.id, ctx.key)) throw new Error()
          const status = String(result.status || 'ACTIVE').toUpperCase()
          item = {
            id: result.id,
            name: displayName(result.id, result.name, ctx.key),
            status: details.includes(status) ? status : 'UNKNOWN',
          }
        } else {
          const result = parse(await ctx.request(root + '/voice/generations', body))
          if (result?.status !== 'SUCCESS' || !validID(result.voice_id, ctx.key)) throw new Error()
          item = {
            id: result.voice_id,
            name: displayName(result.voice_id, '', ctx.key),
            status: 'ACTIVE',
          }
          link = sampleURL(result.url, ctx.key)
        }
      } catch (e) {
        if (denied.includes(e.httpStatus)) {
          await ctx.settle((d) => {
            const account = write(d, ctx.owner)
            account.pending = account.pending.filter((v) => v.id !== id)
          })
          throw e
        }
        throw new Error(unresolved)
      }
      let voice
      await ctx.settle((d) => {
        const account = write(d, ctx.owner)
        const current = account.voices.find((v) => v.id === item.id)
        if (current) Object.assign(current, item)
        else account.voices.unshift(item)
        const saved = current || item
        if (name) saved.label = name
        if (role) {
          account.assigned[role] = saved.id
          if (plan.sampleId) delete account.sourceRoles[role].id
          if (plan.scope.batchId) (account.batches ??= {})[role] = plan.scope.batchId
        }
        account.pending = account.pending.filter((v) => v.id !== id)
        voice = publicVoice(saved)
      })
      if (plan.sampleId) await sources.release(ctx, plan.sampleId).catch(() => {})
      if (link) this.links.set(ctx.owner + '/' + voice.id, [link])
      return { voice }
    } finally {
      this.active.delete(id)
    }
  }
}
module.exports = { MossStudio, portableLabels, mossIdentity: identity }
