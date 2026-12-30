'use strict'

const { randomUUID } = require('node:crypto')
const { readFile, writeFile, rename, unlink } = require('node:fs/promises')
const { join } = require('node:path')
const {
  online,
  validateVoices,
  speechRequest,
  decodeReply,
  renderMiMo,
  decodeMiMo,
  mossStream,
} = require('./services-audio.cjs')
const { segments, completion, unpack, proposals } = require('./services-chat.cjs')
const { SoundRequests } = require('./services-sound.cjs')
const { customProfile, mossBody } = require('./services-template.cjs')
const { voiceDirectory } = require('./services-voices.cjs')
const { FishStudio } = require('./services-fish.cjs')
const { FishActors } = require('./services-fish-auto.cjs')
const { MossStudio, portableLabels, mossIdentity } = require('./services-moss.cjs')
const { policy, briefRequest, briefs } = require('./services-casting.cjs')
const billing = require('./services-usage.cjs')
const { billingBand, deepSeekPreset } = require('../ui/services-rates.mjs')
const { speechMeter, parameterVoice } = require('../ui/services-custom.mjs')
const archive = require('./services-profiles.cjs')
const providers = require('./services-providers.cjs')
const {
  Samples,
  emotionSlot,
  activeSources,
  designRoutes,
  batchSource,
} = require('./services-samples.cjs')
const { shelfItems } = require('./services-shelf.cjs')
const sampleTools = require('./services-sample-tools.cjs')
const { readLinkedKey } = require('./services-key.cjs')
const { models, tools, validateHub, hubEndpoint } = require('./services-hub.cjs')
const { HubQueue } = require('./services-hub-queue.cjs')
const { HubMatching } = require('./services-hub-matching.cjs')
const { HubTools } = require('./services-hub-tools.cjs')
const { readingOptions } = require('./services-reading.cjs')
const { withPauses, splitGroup } = require('./services-pauses.cjs')
const { groupRequest } = require('./services-group.cjs')
const { MossGate, retryAfter, canRetry } = require('./services-moss-gate.cjs')
const { mimoKeys } = require('./services-mimo.cjs')
const { transfer } = require('./services-transfer.cjs')
const { mobileHints, mobileDrafts } = require('./services-mobile.cjs')

const fixed = {
  moss: 'https://api.moss.cn/v1/audio/speech',
  mimo: 'https://api.xiaomimimo.com/v1/chat/completions',
  fish: 'https://api.fish.audio/v1/tts',
  deepseek: 'https://api.deepseek.com/chat/completions',
  'mimo-chat': 'https://api.xiaomimimo.com/v1/chat/completions',
}
const protocols = {
  speech: ['openai', 'custom', 'moss', 'mimo', 'fish', 'hub'],
  chat: ['openai', 'modern', 'anthropic', 'deepseek', 'mimo-chat'],
}
const day = () => new Date().toLocaleDateString('sv-SE')
const million = 1000000
const emptyUsage = () => ({ date: day(), spend: 0, calls: 0, characters: 0, input: 0, output: 0 })
function mobileServiceDefaults(labels = [], hints) {
  const drafts = mobileHints(hints)
  return {
    version: 1,
    revision: 0,
    speech: null,
    chat: null,
    limit: 10,
    usage: emptyUsage(),
    ledger: [],
    profiles: [],
    importedMossLabels: portableLabels(labels),
    ...(Object.keys(drafts).length ? { mobileServiceHints: drafts } : {}),
  }
}

// Node's fetch in Electron does not inherit Chromium's proxy routing. Use the HTTPS proxy
// already configured for this process. Never proxy local speech engines or persist proxy URLs.
function serviceTransport(env = process.env, install = require('node:http').setGlobalProxyFromEnv) {
  const proxy = env.https_proxy || env.HTTPS_PROXY
  if (!proxy) return globalThis.fetch
  const exclude = [env.no_proxy || env.NO_PROXY, 'localhost', '127.0.0.1', '[::1]', '::1']
  try {
    if (!['https:', 'http:'].includes(new URL(proxy).protocol)) throw new Error()
    install({ https_proxy: proxy, no_proxy: exclude.filter(Boolean).join(',') })
    return globalThis.fetch
  } catch {
    // An invalid proxy string can contain credentials. Never return its parser diagnostics.
    return (url, options) => {
      if (['localhost', '127.0.0.1', '[::1]'].includes(new URL(url).hostname))
        return fetch(url, options)
      throw new Error('请检查当前进程的 HTTPS 代理配置。')
    }
  }
}

function decimal(value) {
  if (!Number.isFinite(value) || value < 0 || value > million)
    throw new Error('请填写有效单价或限额，免费服务填 0。')
  return value
}
function endpoint(raw) {
  let url
  try {
    if (
      typeof raw === 'string' &&
      /^https?:\/\//i.test(raw) &&
      raw.length <= 2048 &&
      !/[\s\\@?#]|sk-/i.test(raw)
    )
      url = new URL(raw)
  } catch {}
  if (
    !url ||
    (url.protocol !== 'https:' && !['127.0.0.1', '[::1]', 'localhost'].includes(url.hostname))
  )
    throw new Error('请填写完整 HTTPS 地址，不含账号、密钥或查询参数。HTTP 仅支持本机回环地址。')
  return url.href
}
function profile(kind, value, { syncPending = false } = {}) {
  const { protocol, model, auth, price } = value
  if (
    !protocols[kind]?.includes(protocol) ||
    !['Bearer', 'x-api-key', 'api-key', 'Authorization'].includes(auth)
  )
    throw new Error('请选择协议和鉴权方式。')
  const url = protocol === 'hub' ? hubEndpoint(value.url) : endpoint(value.url)
  if (fixed[protocol] && url !== fixed[protocol])
    throw new Error('内置服务必须使用对应的接口地址。')
  if (fixed[protocol] && auth !== 'Bearer') throw new Error('内置服务仅支持 Bearer。')
  if (
    typeof model !== 'string' ||
    !model.trim() ||
    model.length > 160 ||
    /[\u0000-\u001f]|:\/\/|^sk-|^bearer\s/i.test(model)
  )
    throw new Error('请填写模型名称。')
  const record = { protocol, model: model.trim(), auth, url, price: decimal(price) }
  if (value.timeoutSeconds !== undefined) {
    if (
      !Number.isInteger(value.timeoutSeconds) ||
      value.timeoutSeconds < 0 ||
      value.timeoutSeconds > 3600
    )
      throw Error('请求超时须为 0 至 3600 秒的整数。')
    if (value.timeoutSeconds) record.timeoutSeconds = value.timeoutSeconds
  }
  if (kind === 'speech') {
    if (
      protocol === 'custom' &&
      (value.voices === undefined || (Array.isArray(value.voices) && !value.voices.length)) &&
      parameterVoice(value.template)
    )
      value = { ...value, voices: ['按角色参数'] }
    record.voices = validateVoices(value, syncPending)
    record.format =
      value.format === 'mp3' && ['openai', 'custom'].includes(protocol)
        ? 'mp3'
        : value.format === 'pcm'
          ? 'pcm'
          : 'wav'
    if (protocol === 'custom') Object.assign(record, customProfile(value))
    if (protocol === 'hub') validateHub(record, value)
    readingOptions(record, value)
    record.merge =
      value.merge === true && ['moss', 'fish', 'hub'].includes(protocol) && !record.fishInline
    record.concurrency = protocol === 'moss' ? (value.concurrency ?? 2) : 1
    if (!Number.isInteger(record.concurrency) || record.concurrency < 1 || record.concurrency > 4)
      throw new Error('MOSS 合成并发上限为 1 至 4 路。')
    if (protocol === 'moss') {
      record.designPrice = decimal(value.designPrice ?? 0.2)
      record.streaming = value.streaming !== false
      if (value.mossTemplate) {
        record.mossTemplate = value.mossTemplate
        mossBody(record, {}, '试听。', record.voices[0] || '示例音色')
      }
    }
  } else {
    record.outputPrice = decimal(value.outputPrice)
    if (value.cachedPrice != null) record.cachedPrice = decimal(value.cachedPrice)
    if (protocol === 'anthropic' && value.writePrice != null)
      record.writePrice = decimal(value.writePrice)
    if (value.offPeak != null) {
      if (protocol !== 'deepseek' || !deepSeekPreset(record.model))
        throw new Error('此模型没有内置分时计价规则，请使用统一费率。')
      const rate = value.offPeak
      record.offPeak = { price: decimal(rate.price), outputPrice: decimal(rate.outputPrice) }
      if (rate.cachedPrice != null) record.offPeak.cachedPrice = decimal(rate.cachedPrice)
    }
  }
  return record
}

function scope({ url, protocol, auth }) {
  return [protocol, url, auth].join('\n')
}
function publicProfile(p) {
  if (!p) return null
  const { secret, references, emotionId, narratorRef, mossOwner, ...settings } = p
  return { ...settings, hasKey: !!secret, disabled: !!fixed[p.protocol] && !secret }
}

// Only a saved, still available voice may outrank the catalogue's default.
function catalogueVoices(view, preferred) {
  const ids = view.voices.map((v) => v.id)
  const i = ids.indexOf(preferred)
  if (i > 0) ids.unshift(...ids.splice(i, 1))
  return ids
}

function updateMossRoutes(data, authorization, catalogue) {
  if (!catalogue?.availableCount) return
  const account = mossIdentity(authorization)
  for (const p of [data.speech, ...data.profiles.map((item) => item.value)]) {
    if (!p || p.mossOwner !== account || !p.secret) continue
    p.voices = validateVoices({ ...p, voices: catalogueVoices(catalogue, p.voices[0]) })
  }
}

const timeoutMs = (profile) => (profile?.timeoutSeconds ? profile.timeoutSeconds * 1000 : undefined)
// A longer AbortSignal alone cannot extend Node fetch's five-minute idle
// limit. Delegate to the process dispatcher to keep proxy and loopback rules.
function longRequest(timeout) {
  if (timeout <= 300000) return undefined
  return {
    dispatch(options, handler) {
      return require('undici')
        .getGlobalDispatcher()
        .dispatch({ ...options, headersTimeout: timeout, bodyTimeout: timeout }, handler)
    },
  }
}
async function fetchResult(fetch, url, headers, body, limit, timeout = 90000, stream) {
  let response
  const multipart = body instanceof FormData
  const binary = Buffer.isBuffer(body)
  const signal = AbortSignal.timeout(timeout)
  try {
    response = await fetch(url, {
      method: body === undefined ? 'GET' : 'POST',
      headers:
        body === undefined || multipart
          ? headers
          : { 'Content-Type': binary ? 'audio/wav' : 'application/json', ...headers },
      body: multipart || binary ? body : JSON.stringify(body),
      signal,
      dispatcher: longRequest(timeout),
      redirect: 'error',
      credentials: 'omit',
      cache: 'no-store',
    })
  } catch (reason) {
    const error = new Error(
      signal.aborted ? '服务响应超时。' : '无法连接服务，请检查接口地址、网络与证书。',
    )
    if (
      !signal.aborted &&
      ['ENOTFOUND', 'EAI_AGAIN', 'ECONNREFUSED', 'ENETUNREACH', 'UND_ERR_CONNECT_TIMEOUT'].includes(
        reason?.cause?.code,
      )
    )
      error.beforeSend = true
    throw error
  }
  if (!response.ok || Number(response.headers.get('content-length')) > limit) {
    await response.body?.cancel().catch(() => {})
    const status = {
      401: '请检查服务密钥。',
      403: '没有访问权限。',
      402: '服务额度不足。',
      429: '服务繁忙或已达到调用上限，请稍后再试。',
    }
    const error = new Error(
      response.ok
        ? '服务返回的内容过大。'
        : status[response.status] || '服务请求失败，HTTP ' + response.status,
    )
    error.httpStatus = response.status
    if (response.status === 429) {
      error.retryAfterMs = retryAfter(response.headers.get('retry-after'))
      error.refusal = require('./services-limit.cjs').refusal(response.headers)
    }
    throw error
  }
  // Bound decoded bytes as well as Content-Length. Never forward an error body
  // or a transport exception containing a request URL or credential.
  let size = 0
  const chunks = []
  try {
    for await (const chunk of response.body) {
      size += chunk.length
      if (size > limit) throw new Error()
      if (stream) {
        if (stream.push(chunk)) break
      } else chunks.push(chunk)
    }
    if (stream) return { wav: stream.finish() }
  } catch {
    if (signal.aborted) throw new Error('服务响应超时。')
    if (stream) throw new Error('流式音频无效、过大或传输中断，请核对后继续。')
    throw new Error('服务返回过大或传输中断，请检查网络。')
  }
  if (!size) throw new Error('服务未返回内容。')
  const mime = (response.headers.get('content-type') || '').split(';')[0].trim().toLowerCase()
  return { bytes: Buffer.concat(chunks, size), mime }
}

class Services {
  constructor(directory, safeStorage, narrator, fetch = globalThis.fetch) {
    this.path = join(directory, 'services.json')
    this.storage = safeStorage
    this.narrator = narrator
    this.fetch = fetch
    this.fish = new FishStudio()
    this.fishActors = new FishActors()
    this.moss = new MossStudio()
    this.mossGate = new MossGate()
    this.sound = new SoundRequests()
    this.samples = new Samples(directory, safeStorage)
    this.hubQueue = new HubQueue()
    this.hubMatching = new HubMatching()
    this.hub = new HubTools((url, body, limit, timeout) =>
      fetchResult(this.fetch, url, {}, body, limit, timeout),
    )
    this.queue = Promise.resolve()
  }

  canProtect() {
    try {
      return (
        !!this.storage?.isEncryptionAvailable() &&
        (process.platform !== 'linux' || this.storage.getSelectedStorageBackend() !== 'basic_text')
      )
    } catch {
      return false
    }
  }

  seal(p, payload) {
    if (this.canProtect()) {
      try {
        return this.storage
          .encryptString(JSON.stringify({ scope: scope(p), ...payload }))
          .toString('base64')
      } catch {}
    }
    throw new Error('系统密钥保护不可用，未保存密钥。')
  }

  // Main-process file picker only. IPC receives an opaque, short-lived handle.
  async link(path, { protocol, revision }) {
    if (typeof protocol !== 'string' || !Object.hasOwn(fixed, protocol))
      throw new Error('仅内置服务可以关联密钥文件。')
    const data = await this.transaction()
    if (data.revision !== revision) throw new Error('服务设置已改变，请重新确认。')
    const profile = { protocol, url: fixed[protocol], auth: 'Bearer' }
    await readLinkedKey(path, protocol)
    const ticket = randomUUID()
    this.pendingLink = {
      ticket,
      revision,
      protocol,
      expires: Date.now() + 900000,
      secret: this.seal(profile, { path }),
    }
    return ticket
  }

  linkSecret(ticket, protocol, revision) {
    const link = this.pendingLink
    if (
      !link ||
      link.ticket !== ticket ||
      link.revision !== revision ||
      link.protocol !== protocol ||
      Date.now() > link.expires
    )
      throw new Error('关联已失效，请重新选择密钥文件。')
    return link.secret
  }

  openCredential(p) {
    let saved
    if (this.canProtect()) {
      try {
        saved = JSON.parse(this.storage.decryptString(Buffer.from(p.secret, 'base64')))
      } catch {}
    }
    if (saved?.scope !== scope(p)) throw new Error('无法解锁此接口的密钥，请重新填写。')
    return saved
  }

  async headers(p, { syncing = false } = {}) {
    if (!p.secret) {
      if (fixed[p.protocol]) throw new Error('请先填写密钥或关联密钥文件。')
      return {}
    }
    const saved = this.openCredential(p)
    if (saved.path) {
      if (!Object.hasOwn(fixed, p.protocol) || fixed[p.protocol] !== p.url || p.auth !== 'Bearer')
        throw new Error('关联的密钥只能用于对应内置服务。')
    }
    if (p.auth !== 'Bearer') return { [p.auth]: saved.key }
    const Authorization =
      'Bearer ' + (saved.path ? await readLinkedKey(saved.path, p.protocol) : saved.key)
    if (!syncing && p.mossOwner && p.mossOwner !== mossIdentity(Authorization))
      throw new Error('MOSS 账号已变更，请在设置中重新同步音色。')
    return { Authorization }
  }

  async read() {
    let data
    try {
      data = JSON.parse(await readFile(this.path, 'utf8'))
      if (data.version !== 1 || !Number.isSafeInteger(data.revision)) throw new Error()
      const usage = data.usage
      for (const k of ['spend', 'calls', 'characters', 'input', 'output']) {
        if (!Number.isSafeInteger(usage[k]) || usage[k] < 0) throw new Error()
      }
      for (const kind of ['speech', 'chat']) {
        const p = data[kind]
        if (p)
          data[kind] = archive.restore(
            { ...profile(kind, p), secret: p.secret, linked: p.linked === true },
            p,
          )
      }
      billing.initLedger(data)
      if (data.history) data.history = billing.portable(data.history)
      archive.readProfiles(data, profile)
      providers.read(data, profile)
      if (data.mobileServiceHints) data.mobileServiceHints = mobileHints(data.mobileServiceHints)
      decimal(data.limit)
      return data
    } catch (e) {
      if (e.code !== 'ENOENT') throw new Error('服务配置无法读取，请检查服务设置文件。')
      return mobileServiceDefaults()
    }
  }

  // Serialize reservations and settings changes, never the network requests.
  // A failed write leaves the prior in-memory configuration and budget intact.
  transaction(fn) {
    const op = this.queue.then(async () => {
      const data = structuredClone((this.data ??= await this.read()))
      if (data.usage.date !== day()) data.usage = emptyUsage()
      if (fn) {
        await fn(data)
        const temp = this.path + '.' + randomUUID() + '.tmp'
        try {
          await writeFile(temp, JSON.stringify(data), { flag: 'wx', mode: 0o600 })
          await rename(temp, this.path)
        } finally {
          await unlink(temp).catch(() => {})
        }
      }
      this.data = data
      return data
    })
    this.queue = op.catch(() => {})
    return op
  }

  async portableCharges() {
    const data = await this.transaction()
    return billing.portable([...(data.history || []), ...data.ledger])
  }

  async portableLabels() {
    const data = await this.transaction()
    return portableLabels([
      ...(data.importedMossLabels ?? []),
      ...Object.values(data.mossLibraries ?? {}).flatMap((library) => library.voices),
    ])
  }
  async state(data) {
    const { revision, limit, usage } = data
    // Recheck linked credentials before returning any account's private IDs.
    // Never return the local account identifier, link path or preview URLs.
    let mossCatalogue = null
    const credentials = new Map()
    const safeRoute = async (p, active) => {
      if (p?.protocol !== 'moss') return p
      if (!p.secret) return { ...p, voices: [] }
      if (!p.mossOwner) return p
      if (!credentials.has(p.secret))
        credentials.set(
          p.secret,
          this.headers(p)
            .then((h) => h.Authorization)
            .catch(() => null),
        )
      const authorization = await credentials.get(p.secret)
      if (
        !authorization ||
        mossIdentity(authorization) !== p.mossOwner ||
        !this.moss.hasCatalogue(data, authorization)
      )
        return { ...p, voices: [], secret: undefined }
      if (active) mossCatalogue = this.moss.cachedCatalogue(data, authorization)
      return p
    }
    const speech = await safeRoute(data.speech, true)
    const profiles = []
    for (const row of data.profiles)
      profiles.push({ ...row, value: await safeRoute(row.value, false) })
    const expired = data.speech?.secret && !speech?.secret
    data = { ...data, speech, profiles }
    const routes = archive.routes(data)
    return {
      revision,
      limit,
      usage: { ...usage, spend: usage.spend / million },
      speech: expired
        ? { ...publicProfile(data.speech), hasKey: true, needsSync: true }
        : publicProfile(data.speech),
      mossCatalogue,
      chat: publicProfile(data.chat),
      secure: this.canProtect(),
      profiles: archive.profiles(data),
      providers: (data.providers || []).map(({ kind, value }) => ({
        kind,
        value: publicProfile(value),
      })),
      mp3Available: await (this.mp3Available ??= require('./export-codecs.cjs')
        .findEncoder()
        .then(
          () => true,
          () => false,
        )),
      mobileDrafts: mobileDrafts(data.mobileServiceHints),
      routes,
      sampleDesigns: designRoutes(data, routes),
      samplePublic: sampleTools.publicRoutes(data, routes),
      sampleBatchRoutes: routes
        .filter((r) => batchSource(archive.route(data, r.id)))
        .map((r) => r.id),
      sampleSearchRoutes: routes
        .filter((r) => sampleTools.searchable(archive.route(data, r.id)))
        .map((r) => r.id),
      hubModels: models,
      sampleSources: activeSources(data),
      sampleShelf: shelfItems(data),
      // Android's VoicePolicy defaults to public matching when dedicated
      // voice design is disabled. Honour an explicit desktop policy, including off.
      voicePolicy:
        mossCatalogue && !data.voicePolicy
          ? { ...policy(), mode: 'public', support: 'design', guest: 'design', overflow: 'public' }
          : policy(data.voicePolicy),
      hubTools: tools,
    }
  }

  async save({
    kind,
    config,
    key,
    clear,
    revision,
    ticket,
    profileName,
    readerProfile,
    restoreReader,
    confirmed,
    imported,
    mobileDraft,
    mimoShare,
    syncMoss,
    syncFish,
    refreshing = false,
    remember,
  }) {
    const onlyProfile = profileName !== undefined
    const mobile = mobileDraft !== undefined
    if (
      readerProfile !== undefined &&
      (readerProfile !== true ||
        !onlyProfile ||
        mobile ||
        imported ||
        remember ||
        clear ||
        kind !== 'speech' ||
        !config ||
        confirmed !== true ||
        (config.protocol === 'moss' && syncMoss !== true))
    )
      throw new Error('请核对独立朗读配置并确认仅保存为常用配置。')
    if (
      restoreReader !== undefined &&
      (!/^[a-f0-9]{64}$/.test(restoreReader) ||
        kind !== 'speech' ||
        !config ||
        mobile ||
        imported ||
        onlyProfile ||
        remember !== true ||
        clear ||
        mimoShare)
    )
      throw new Error('请核对原朗读服务。')
    if (
      mimoShare &&
      (mobile ||
        imported ||
        onlyProfile ||
        clear ||
        !config ||
        !['speech', 'chat'].includes(kind) ||
        (mimoShare.source && (key || ticket)))
    )
      throw new Error('请只选择一种 MiMo 密钥来源，导入草稿不可共用。')
    if (
      mobile &&
      (!onlyProfile ||
        !config ||
        clear ||
        confirmed !== true ||
        imported !== true ||
        typeof profileName !== 'string' ||
        (typeof key === 'string' && key.length >= 6 && profileName.includes(key)))
    )
      throw new Error('手机服务草稿仅可另存为常用配置，请先确认。')
    if (
      onlyProfile &&
      !mobile &&
      (kind !== 'speech' ||
        (!readerProfile && (config?.protocol !== 'custom' || ticket)) ||
        typeof profileName !== 'string' ||
        confirmed !== true ||
        (typeof key === 'string' && key.length >= 6 && profileName.includes(key)))
    )
      throw new Error('请核对自定义语音档案，并确认仅保存为常用配置。')
    const synchronize =
      kind === 'speech' &&
      config?.protocol === 'moss' &&
      !clear &&
      (syncMoss === true || (!config.voices?.length && syncMoss !== false && !onlyProfile))
    const connectFish =
      kind === 'speech' && config?.protocol === 'fish' && !clear && syncFish === true
    const apply = (d) => {
      if (revision !== d.revision) throw new Error('服务设置已更改，请重新打开。')
      if (mobile) {
        const draft = mobileDrafts(d.mobileServiceHints).find((v) => v.mobileDraft === mobileDraft)
        if (!draft || draft.kind !== kind || draft.protocol !== config.protocol)
          throw new Error('手机服务草稿无效或已变更。')
        delete d.mobileServiceHints[mobileDraft]
      }
      if (kind === 'budget') {
        d.limit = decimal(config.limit)
      } else {
        if (kind !== 'speech' && kind !== 'chat') throw new Error('未知服务类型。')
        if (config === null) d[kind] = null
        else {
          const prior =
            remember === true && !onlyProfile && !imported
              ? providers.previous(d, kind, config.protocol)
              : d[kind]
          if (remember === true && (onlyProfile || imported))
            throw new Error('导入或另存配置时不能继承其他凭据。')
          if (
            remember === true &&
            config.protocol === 'moss' &&
            prior &&
            prior !== d[kind] &&
            !synchronize &&
            !clear
          )
            throw new Error('切回 MOSS 时请重新同步音色。')
          if (
            config.protocol === 'moss' &&
            d.speech?.mossOwner &&
            !synchronize &&
            !clear &&
            (ticket || key)
          )
            throw new Error('更换 MOSS 账号时请保存并同步音色。')
          const draft = synchronize
            ? { ...config, voices: [] }
            : clear && config.protocol === 'moss' && d.speech?.protocol === 'moss'
              ? { ...config, voices: d.speech.voices.slice(0, 1) }
              : config
          const p = profile(kind, draft, { syncPending: synchronize || connectFish })
          if (
            restoreReader &&
            (!prior ||
              prior === d[kind] ||
              archive.routeScope(prior) !== restoreReader ||
              archive.routeScope(p) !== restoreReader)
          )
            throw new Error('原朗读服务已改变。请核对原地址与模型，或另存一份新配置。')
          if (p.protocol === 'hub' && (ticket || key)) throw new Error('Hub 接口不接收密钥。')
          if (key && key.length >= 6 && JSON.stringify(p).includes(key))
            throw new Error('请只在专用密钥栏填写凭据。')
          if (ticket) {
            if (key || clear || !fixed[p.protocol]) throw new Error('请选择一种密钥来源。')
            p.secret = this.linkSecret(ticket, p.protocol, revision)
            p.linked = true
          } else if (key) {
            if (
              typeof key !== 'string' ||
              key.length > 4096 ||
              !/^[\x20-\x7e]+$/.test(key) ||
              (p.auth === 'Bearer' && key.includes(' '))
            )
              throw new Error('密钥格式不正确，请只填写密钥本身。')
            p.secret = this.seal(p, { key })
          } else if (!mimoShare?.source && !onlyProfile && !imported && !clear && prior?.secret) {
            if (scope(prior) !== scope(p))
              throw new Error('接口或鉴权已更改，请重新填写密钥，或勾选移除旧密钥。')
            p.secret = prior.secret
            p.linked = prior.linked === true
          }
          if (mimoShare)
            mimoKeys({
              data: d,
              kind,
              draft: p,
              choice: mimoShare,
              endpoint: fixed.mimo,
              open: (v) => this.openCredential(v),
              seal: (v, payload) => this.seal(v, payload),
              validate: profile,
            })
          if (
            fixed[p.protocol] &&
            !p.secret &&
            !(clear && !imported && prior?.secret && scope(p) === scope(prior))
          )
            throw new Error('请先填写密钥或关联密钥文件。')
          if (onlyProfile) archive.addProfile(d, { kind, name: profileName, confirmed }, p)
          else providers.activate(d, kind, archive.restore(p, imported ? null : prior), remember)
        }
      }
    }
    const target = (d) => (onlyProfile ? d.profiles.at(-1).value : d.speech)
    let snapshot, connection, checkedAuthorization
    if (synchronize || connectFish) {
      // Validate endpoint, credentials and profile before any requests. Network
      // pagination runs outside the settings/usage transaction queue.
      const trial = structuredClone(await this.transaction())
      apply(trial)
      const headers = await this.headers(target(trial), { syncing: true })
      if (connectFish) {
        checkedAuthorization = headers.Authorization
        connection = await this.fish.connect({
          confirmed: true,
          profile: target(trial),
          authorization: checkedAuthorization,
          request: async (url) =>
            (await fetchResult(this.fetch, url, headers, undefined, 2 * 1024 * 1024)).bytes,
        })
      } else {
        const received = { public: 0, private: 0 }
        snapshot = await this.moss.prepareCatalogue({
          pageLoaded: (personal, count) => {
            received[personal ? 'private' : 'public'] += count
            this.onCatalogue?.({ revision, ...received })
          },
          revision,
          confirmed: true,
          authorization: headers.Authorization,
          request: async (url) =>
            (await fetchResult(this.fetch, url, headers, undefined, 4 * 1024 * 1024, 20000)).bytes,
        })
      }
    }
    const data = await this.transaction(async (d) => {
      apply(d)
      if (snapshot) {
        const p = target(d)
        const { Authorization } = await this.headers(p, { syncing: true })
        const view = this.moss.commitCatalogue(d, snapshot, Authorization)
        if (!view.availableCount) throw new Error('没有可用的 MOSS 音色，请检查账号授权。')
        const preferred = Array.isArray(config.voices) ? config.voices[0] : undefined
        p.voices = preferred ? [preferred] : []
        p.mossOwner = mossIdentity(Authorization)
        updateMossRoutes(d, Authorization, view)
      }
      if (connection) {
        const p = target(d)
        if ((await this.headers(p)).Authorization !== checkedAuthorization)
          throw new Error('Fish 密钥已变更，请重新连接。')
        p.voices = validateVoices({ ...p, voices: connection.voices })
      }
      d.revision++
    })
    if (!refreshing) this.pendingLink = null
    const result = await this.state(data)
    if (connection)
      result.fishConnection = { verified: connection.verified, narrator: connection.narrator }
    return result
  }

  async reserve(kind, revision, cost, meter, provided, prepare) {
    const current = await this.transaction()
    if (current.revision !== revision) throw new Error('服务设置已改变，请重新确认。')
    const headers = provided ?? (await this.headers(current[kind]))
    let receipt
    await this.transaction((d) => {
      if (d.revision !== revision) throw new Error('服务设置已改变，请重新确认。')
      const usage = d.usage
      if (d.limit > 0 && usage.spend + cost > Math.round(d.limit * million))
        throw new Error('本次请求会超过今日预估费用上限，已暂停。请在服务设置中查看。')
      prepare?.(d)
      receipt = billing.hold(d, meter, cost)
    })
    require('./request-cost.cjs').held(receipt)
    return { headers, receipt }
  }

  async settle(charge, actual) {
    if (charge) {
      await this.transaction((d) => billing.settle(d, charge.receipt, actual))
      require('./request-cost.cjs').settled(charge.receipt, actual)
    }
  }

  async renderGroup(speeches) {
    if (!Array.isArray(speeches) || speeches.length < 2 || speeches.length > 3) return null
    const first = speeches[0]
    if (typeof first?.voice !== 'string' || !first.voice.startsWith(online)) return null
    const data = await this.transaction()
    let profile, group
    try {
      profile = archive.route(data, first.profileId)
      group = groupRequest(profile, speeches, data.revision)
    } catch {
      return null
    }
    if (!group) return null
    const audio = await this.performRender(profile, first, false, group.request)
    const result = splitGroup(audio, group.weights, group.continuous)
    if (profile.protocol === 'moss' && !result.warning)
      this.moss?.split?.(audio, result.waves, speeches)
    return result
  }

  async designSample(profile, { text, voice, revision, book, batchId }) {
    if (profile.protocol !== 'moss' || profile.url !== fixed.moss || !profile.sampleDesign)
      throw new Error('请重新确认 MOSS 制样来源。')
    if (!this.mp3Decoder)
      await require('./export-codecs.cjs')
        .findEncoder()
        .catch(() => {
          throw new Error('MOSS 声音设计制样需要本机 FFmpeg。')
        })
    const headers = await this.headers(profile)
    let charged
    const sample = await this.moss.previewSample(
      {
        authorization: headers.Authorization,
        revision,
        reserve: async (plan) => {
          charged = await this.reserve(
            'speech',
            revision,
            plan.cost,
            {
              ...billing.usageScope({ book, batchId }),
              kind: 'sample',
              protocol: 'moss',
              model: plan.body.model,
              unit: 'characters',
              characters: plan.characters,
              units: plan.characters,
            },
            headers,
          )
        },
        request: async (url, body) =>
          (await fetchResult(this.fetch, url, headers, body, 4 * 1024 * 1024, timeoutMs(profile)))
            .bytes,
        sample: async (url) =>
          (await fetchResult(this.fetch, url, {}, undefined, 12 * 1024 * 1024, 12000)).bytes,
      },
      { text, voice, price: profile.price },
    )
    await this.settle(charged)
    if (sample.mime === 'audio/wav') return sample.bytes
    return decodeReply(
      { protocol: 'moss', streaming: false },
      { bytes: sample.bytes },
      undefined,
      this.mp3Decoder,
    )
  }

  async render(speech, force = false, sampling = false, take) {
    if (!speech?.voice?.startsWith(online)) {
      if (speech?.profileId) throw new Error('请为该语音配置选择对应的在线音色。')
      // Local narration must also work if online settings cannot be read.
      const config = this.data ?? (await this.transaction().catch(() => null))
      return this.narrator.render(speech, force, timeoutMs(config?.speech))
    }
    const data = await this.transaction()
    const { revision } = data
    const p = archive.route(data, speech.profileId)
    if (!p) throw new Error('请先在设置中配置在线语音。')
    if (speech.serviceRevision !== revision) throw new Error('服务设置已改变，请重新确认。')
    if (speech.routeScope && speech.routeScope !== archive.routeScope(p, speech.profileId))
      throw new Error('语音服务与绑定的档案不匹配，请重新确认。')
    return this.performRender(p, speech, sampling, undefined, take)
  }
  async performRender(p, speech, sampling, prepared, take) {
    const revision = speech.serviceRevision
    const { fishSilent, fishPause } = require('../ui/services-prosody.mjs')
    if (p.protocol === 'fish' && !prepared && fishSilent(speech.text)) {
      if (take) take.silent = true
      return require('./recordings.cjs').silentCue(true)
    }
    const headers = await this.headers(p)
    const reference =
      p.requiresReference ||
      p.references?.some((ref) => ref.voice === speech.voice.slice(online.length))
        ? await this.samples.read(p, speech.voice.slice(online.length), headers)
        : null
    if (p.emotionId) {
      archive.checkEmotion(p)
      if (!reference) throw new Error('请先为 Index TTS 绑定声音参考音。')
      reference.emotion = await this.samples.read(p, emotionSlot, headers)
    }
    // Choose a decodable format before charging. Do not send a second request
    // after a paid MP3 reply, even when decoding or saving it fails.
    const canDecode = () =>
      this.mp3Decoder ||
      require('./export-codecs.cjs')
        .findEncoder()
        .catch(() => null)
    if (p.protocol === 'fish') {
      const native = take && !sampling && !prepared && (await canDecode())
      p = { ...p, format: native ? 'mp3' : 'pcm' }
      if (take && !prepared) take.renderedPauseMs = fishPause(speech.pauseMs)
    } else if (
      p.protocol === 'moss' &&
      !prepared &&
      p.streaming === false &&
      !speech.streaming &&
      !(await canDecode())
    ) {
      p = { ...p, streaming: true }
    }
    const request = prepared ?? speechRequest(p, speech, reference)
    const { cost, unit, units } = speechMeter(p, request.units)
    const meter = {
      ...billing.usageScope(speech),
      kind: sampling ? 'sample' : 'speech',
      model: p.model,
      protocol: p.protocol,
      unit,
      units,
      characters: request.characters,
    }
    if (p.protocol === 'hub') {
      const audio = await this.hubQueue.render(
        this,
        p,
        speech,
        request.body,
        reference,
        meter,
        cost,
      )
      return withPauses(audio, request.length, request.pauses)
    }
    if (p.protocol === 'mimo') {
      return renderMiMo(request.body, async (body, characters) => {
        if (
          body !== request.body &&
          p.linked &&
          (await this.headers(p)).Authorization !== headers.Authorization
        )
          throw Error('MiMo 账号已变化，请重新核对。')
        // Each submitted part participates in the revision check, local cap and usage ledger.
        const amount = speechMeter(p, characters)
        const charge = await this.reserve(
          'speech',
          revision,
          amount.cost,
          { ...meter, characters, units: amount.units },
          headers,
        )
        const reply = await fetchResult(
          this.fetch,
          p.url,
          charge.headers,
          body,
          24 * 1024 * 1024,
          timeoutMs(p),
        )
        const audio = decodeMiMo(reply.bytes)
        await this.settle(charge, {})
        return audio
      })
    }
    const gated = p.protocol === 'moss' && !!meter.batchId && !sampling
    const measured = {}
    const progress =
      gated && Number.isSafeInteger(speech.cueId) && speech.cueId > 0 && meter.book > 0
        ? (frames, rate) =>
            this.onProgress?.({
              batchId: meter.batchId,
              book: meter.book,
              cueId: speech.cueId,
              frames,
              rate,
            })
        : null
    let charged,
      submitted = false
    const prepare = async () => {
      if (gated) {
        const current = await this.transaction()
        if (
          current.revision !== revision ||
          (p.linked && (await this.headers(p)).Authorization !== headers.Authorization)
        )
          throw new Error('MOSS 设置或账号已变化，请重新核对。')
      }
      charged ??= await this.reserve('speech', revision, cost, meter, headers)
    }
    const send = () => {
      submitted = true
      return fetchResult(
        this.fetch,
        p.url,
        { ...charged.headers, ...request.headers },
        request.body,
        24 * 1024 * 1024,
        timeoutMs(p),
        p.protocol === 'moss' && request.body.stream ? mossStream(measured, progress) : null,
      ).catch((e) => {
        if (canRetry(e)) submitted = false
        throw e
      })
    }
    let reply
    try {
      if (gated) reply = await this.mossGate.run(meter.batchId, p.concurrency, send, prepare)
      else if (p.protocol === 'fish' || p.protocol === 'custom') {
        reply = await require('./services-limit.cjs').limitedSpeech(
          p.protocol,
          async (retries) => {
            if (retries && p.linked) {
              if ((await this.transaction()).revision !== revision)
                throw Error('服务设置已改变，请重新确认。')
              if ((await this.headers(p)).Authorization !== headers.Authorization)
                throw Error('语音服务账号已改变，请重新确认。')
            }
            await prepare()
            return send()
          },
          async () => {
            const { receipt } = charged
            await this.transaction((d) => billing.release(d, receipt))
            require('./request-cost.cjs').settled(receipt, { cost: 0 })
            charged = null
          },
          this.waitForLimit,
        )
      } else {
        await prepare()
        reply = await send()
      }
    } catch (e) {
      if (gated && charged && !submitted)
        await this.settle(charged, { cost: 0, units: 0, characters: 0 })
      throw e
    }
    const wav = reply.wav ?? (await decodeReply(p, reply, measured, this.mp3Decoder, take))
    if (unit === 'milliseconds') {
      const { frames, sampleRate } = require('./recordings.cjs').waveInfo(wav)
      const actual = Math.max(1, Math.round((frames * 1000) / sampleRate))
      await this.settle(charged, speechMeter(p, request.units, actual))
      return wav
    }
    const chars = measured.characters
    await this.settle(
      charged,
      chars == null
        ? {}
        : {
            characters: chars,
            units: chars,
            cost: Math.ceil(chars * p.price * 100),
            reported: true,
          },
    )
    if (p.protocol === 'moss' && !sampling)
      this.moss?.produced?.(headers.Authorization, p, speech, wav)
    return wav
  }

  async call(params) {
    if (params.op === 'sampleDiscard') {
      this.samples.discard(params.ticket)
      return null
    }
    if (params.op === 'mossDiscard') {
      this.moss.discard(params.planId)
      return null
    }
    if (params.op === 'fishDiscard') {
      this.fish.discard(params.design)
      return null
    }
    if (params.op === 'dropLink') {
      if (this.pendingLink?.ticket === params.ticket) this.pendingLink = null
      return null
    }
    if (params.op === 'vaultExport' || params.op === 'vaultImport') {
      return require('./services-vault.cjs').transfer(this, params, { profile, scope })
    }
    if (params.op === 'save') return this.save(params)
    if (params.op === 'forgetProvider') {
      const next = await this.transaction((d) => {
        if (
          d.revision !== params.revision ||
          params.confirmed !== true ||
          !providers.remove(d, params.kind, params.protocol)
        )
          throw new Error('请重新确认要移除的服务。')
        d.revision++
      })
      return this.state(next)
    }
    if (params.op === 'mobileDraftDrop') {
      const next = await this.transaction((d) => {
        const { mobileDraft, confirmed, revision } = params
        if (
          d.revision !== revision ||
          confirmed !== true ||
          !mobileDrafts(d.mobileServiceHints).some((v) => v.mobileDraft === mobileDraft)
        )
          throw new Error('请重新确认要移除的手机服务草稿。')
        delete d.mobileServiceHints[mobileDraft]
        d.revision++
      })
      return this.state(next)
    }
    if (params.op === 'voicePolicy') {
      const next = await this.transaction((d) => {
        if (params.revision !== d.revision) throw new Error('服务设置已改变，请重新打开。')
        d.voicePolicy = policy(params.config)
        d.revision++
      })
      return this.state(next)
    }
    if (['profileSave', 'profileApply', 'profileDelete', 'rates'].includes(params.op)) {
      const next = await this.transaction((d) => archive.manage(d, params, profile))
      this.pendingLink = null
      return this.state(next)
    }
    if (params.op === 'preview') {
      const p = profile('speech', params.config)
      return speechRequest(p, {
        voice: online + p.voices[0],
        text: '风停了，湖面渐渐平静。',
        rate: 0,
      }).body
    }
    const data = await this.transaction()
    if (params.op === 'state') return this.state(data)
    if (params.op === 'mossRefresh') {
      if (
        data.revision !== params.revision ||
        data.speech?.protocol !== 'moss' ||
        !data.speech.secret
      )
        throw new Error('请先保存 MOSS 语音服务。')
      return this.save({
        kind: 'speech',
        config: data.speech,
        revision: data.revision,
        syncMoss: true,
        refreshing: true,
      })
    }
    if (params.op === 'sampleHelperSave') return sampleTools.addHelper(this, params, profile)
    if (params.op === 'sampleDiscover')
      return sampleTools.discover(
        this,
        data,
        activeSources(data),
        params,
        async (url, headers) =>
          (await fetchResult(this.fetch, url, headers, undefined, 2 * 1024 * 1024)).bytes,
        profile,
      )
    if (params.op === 'sampleCatalogue')
      return sampleTools.catalogue(
        this,
        data,
        params,
        async (url, headers) =>
          (await fetchResult(this.fetch, url, headers, undefined, 2 * 1024 * 1024)).bytes,
      )
    if (['transferRead', 'transferExport'].includes(params.op))
      return transfer(this.files, params, data)
    if (['hubMatchPlan', 'hubMatchApply'].includes(params.op))
      return this.hubMatching.run(this, params, data)
    if (
      [
        'fishActorState',
        'fishActorPublic',
        'fishActorAdmit',
        'fishActorLoad',
        'fishActorDesign',
        'fishActorCreate',
        'fishActorCheck',
      ].includes(params.op)
    ) {
      return this.fishActors.run(
        this,
        params,
        data,
        async (url, headers, body, limit) =>
          (await fetchResult(this.fetch, url, headers, body, limit, timeoutMs(data.speech))).bytes,
      )
    }
    if (
      [
        'hubCatalog',
        'hubInstances',
        'hubEndpoint',
        'hubSubmit',
        'hubPoll',
        'hubDrop',
        'hubTrack',
      ].includes(params.op)
    )
      return this.hub.run(params, data.revision)
    if (
      [
        'samplePlan',
        'sampleBatchPlan',
        'sampleBatchMake',
        'sampleBatchDrop',
        'sampleShelfImport',
        'sampleShelfSave',
        'sampleShelfRead',
        'sampleShelfPick',
        'sampleShelfRename',
        'sampleShelfDelete',
        'sampleStudio',
        'sampleLocal',
        'sampleSuggest',
        'sampleReaderCheck',
        'sampleReaderSlot',
        'sampleReaderVoice',
        'sampleSources',
        'sampleMake',
        'sampleAttach',
        'sampleNarrator',
        'sampleRead',
        'sampleDetach',
        'sampleImport',
        'sampleVoices',
        'sampleVoice',
      ].includes(params.op)
    )
      return this.samples.run(this, params, data)
    if (params.op === 'usage') return billing.report(data, params)
    if (params.op === 'balance') {
      if (params.revision !== data.revision || data.chat?.protocol !== 'deepseek')
        throw new Error('请先保存 DeepSeek 文字模型。')
      const headers = await this.headers(data.chat)
      const response = await fetchResult(
        this.fetch,
        'https://api.deepseek.com/user/balance',
        headers,
        undefined,
        64 * 1024,
      )
      return billing.balance(response.bytes)
    }
    const studio = ['fishDesign', 'fishCreate', 'fishCheck'].includes(params.op)
    const moss = typeof params.op === 'string' && params.op.startsWith('moss')
    if (params.op === 'voices' || studio || moss) {
      if (params.revision !== data.revision) throw new Error('服务设置已改变，请重新确认。')
      const { protocol, key } = params
      if (studio && protocol !== 'fish') throw new Error('请先选择 Fish Audio。')
      if (studio && params.clear) throw new Error('请先配置 Fish Audio 密钥。')
      if (moss && (protocol !== 'moss' || params.clear)) throw new Error('请先配置 MOSS 密钥。')
      const directory = studio || moss ? null : voiceDirectory(params)
      if (
        params.reader &&
        (params.ticket ||
          key ||
          ![
            'mossRoles',
            'mossSource',
            'mossSourceMake',
            'mossSourceDrop',
            'mossPlan',
            'mossSubmit',
            'mossAdmit',
          ].includes(params.op))
      )
        throw new Error('请通过角色的朗读配置操作音色。')
      let headers
      if (params.ticket) {
        if (key || params.clear) throw new Error('请选择一种密钥来源。')
        const secret = this.linkSecret(params.ticket, protocol, data.revision)
        headers = await this.headers({ protocol, url: fixed[protocol], auth: 'Bearer', secret })
      } else if (key) {
        if (typeof key !== 'string' || !/^[\x21-\x7e]{1,4096}$/.test(key))
          throw new Error('密钥格式有误。')
        headers = { Authorization: 'Bearer ' + key }
      } else {
        const selected =
          moss && params.reader
            ? archive.route(data, params.reader.profileId)
            : !moss && protocol === 'fish' && (studio || params.op === 'voices')
              ? providers.previous(data, 'speech', protocol)
              : data.speech
        if (params.clear || !selected?.secret || selected.protocol !== protocol)
          throw new Error('请先填写此服务的密钥或关联密钥文件。')
        headers = await this.headers(selected)
      }
      if (moss) {
        let charged
        const updateLibrary = (fn) => (d) => {
          fn(d)
          // A private voice may have been created, hidden or restored while the
          // studio is open. Keep the current route in sync without invalidating
          // its in-flight casting session or overwriting another account.
          updateMossRoutes(
            d,
            headers.Authorization,
            this.moss.cachedCatalogue(d, headers.Authorization),
          )
        }
        const result = await this.moss.run(params, {
          data,
          service: this,
          revision: data.revision,
          authorization: headers.Authorization,
          reserve: async (plan, prepare) => {
            const register = plan.mode === 'register'
            charged = await this.reserve(
              'speech',
              data.revision,
              plan.cost,
              {
                ...plan.scope,
                kind: register ? 'register' : plan.mode === 'speak' ? 'speech' : 'design',
                protocol,
                model: register ? 'MOSS 注册' : plan.body.model,
                unit: register ? 'requests' : 'characters',
                characters: plan.characters,
                units: register ? 1 : plan.characters,
              },
              headers,
              prepare,
            )
          },
          change: (fn) =>
            this.transaction((d) => {
              if (d.revision !== data.revision) throw new Error('服务设置已改变，请重新确认。')
              updateLibrary(fn)(d)
            }),
          settle: (fn) => this.transaction(updateLibrary(fn)),
          request: async (url, body, limit = 4 * 1024 * 1024) =>
            (await fetchResult(this.fetch, url, headers, body, limit, timeoutMs(data.speech)))
              .bytes,
          sample: async (url) =>
            (await fetchResult(this.fetch, url, {}, undefined, 12 * 1024 * 1024, 12000)).bytes,
        })
        await this.settle(charged)
        return result
      }
      if (studio) {
        let charged
        const design = params.op === 'fishDesign'
        const result = await this.fish.run(
          params,
          headers.Authorization,
          async () => {
            charged = await this.reserve(
              'speech',
              data.revision,
              Math.ceil(decimal(params.amount) * million),
              {
                kind: design ? 'design' : 'register',
                protocol,
                model: design ? 'voice-design-1' : 'Fish 私有音色',
                unit: 'requests',
                units: 1,
                ...billing.usageScope(params),
              },
              headers,
            )
          },
          async (url, body, extra = {}, limit = 4 * 1024 * 1024) =>
            (
              await fetchResult(
                this.fetch,
                url,
                { ...headers, ...extra },
                body,
                limit,
                timeoutMs(data.speech),
              )
            ).bytes,
        )
        if (!result.failed && !result.uncertain) await this.settle(charged)
        return result
      }
      const result = await fetchResult(
        this.fetch,
        directory.url,
        headers,
        undefined,
        2 * 1024 * 1024,
      )
      const page = directory.parse(result.bytes)
      if (protocol === 'moss' && params.personal)
        page.voices = this.moss.catalogue(data, headers.Authorization, page.voices)
      return page
    }
    const writing = params.op === 'planBrief' || params.op === 'brief'
    const directing = params.op === 'planDirection' || params.op === 'directSound'
    const translating = params.op === 'planTranslation' || params.op === 'translate'
    const outline = params.op === 'planOutline' || params.op === 'outline'
    if (
      !writing &&
      !directing &&
      !translating &&
      !outline &&
      params.op !== 'plan' &&
      params.op !== 'analyze'
    )
      throw new Error('未知服务操作。')
    const p = data.chat
    if (!p) throw new Error('请先在设置中配置角色识别模型。')
    if (params.revision !== data.revision) throw new Error('服务设置已改变，请重新确认。')
    const batches =
      writing || directing
        ? [[]]
        : segments(params.cues, translating ? params.targets || {} : null, outline)
    const context = params.soundHints
      ? { ...params.context, soundHints: params.soundHints }
      : params.context
    const options = { context, outline }
    if (params.op === 'plan' || params.op === 'planTranslation' || params.op === 'planOutline') {
      const cost = batches.reduce((sum, batch) => sum + completion(p, batch, options).cost, 0)
      return {
        sizes: batches.map((b) => b.length),
        cost: cost / million,
        ...(translating ? { ids: batches.flatMap((batch) => batch.map((c) => c.id)) } : {}),
      }
    }
    if (translating && !batches.length) return []
    if (batches.length !== 1) throw new Error('请将台词分批处理。')
    const request = directing
      ? await this.sound.prepare(p, params, await this.soundAssets?.())
      : writing
        ? briefRequest(p, params, data.voicePolicy)
        : completion(p, batches[0], options)
    if (params.op === 'planDirection') return request
    if (params.op === 'planBrief') return { cost: request.cost / million }
    if (writing && params.confirmed !== true)
      throw new Error('请先确认拟写声音描述的用量和发送范围。')
    const band = billingBand(p)
    const charged = await this.reserve('chat', data.revision, request.cost, {
      band,
      kind: directing ? 'direction' : writing ? 'brief' : translating ? 'translate' : 'chat',
      unit: 'tokens',
      model: p.model,
      protocol: p.protocol,
      ...billing.usageScope(params),
    })
    const reply = await fetchResult(
      this.fetch,
      p.url,
      { ...charged.headers, ...request.headers },
      request.body,
      1024 * 1024,
      timeoutMs(p),
    )
    const { text, usage, empty, truncated } = unpack(reply.bytes, p, band)
    if (usage)
      await this.settle(charged, { ...usage, units: usage.input + usage.output, reported: true })
    if (directing) return request.parse(text)
    if (writing) return briefs(text, request.roles)
    if (outline) return require('./scene-context.cjs').outlineResult(text)
    if (truncated && !translating && !params.context?.recheck)
      throw Error('台本无法解析，标注在中途截断。')
    if (empty && !translating && !params.context?.recheck) throw Error('语言模型返回空标注。')
    const results = proposals(text, batches[0], context)
    if (!translating && params.context?.captureEvent === true && !params.context?.recheck) {
      try {
        const event = JSON.parse(
          text
            .trim()
            .replace(/^\x60{3}(?:json)?\s*/i, '')
            .replace(/\s*\x60{3}$/, ''),
        ).event
        if (
          typeof event === 'string' &&
          event.trim() &&
          !/[\p{Cc}]|:\/\/|\b(?:sk-|bearer\s)/iu.test(event)
        )
          results[0].event = event.trim().slice(0, 120).toWellFormed()
      } catch {}
    }
    if (!translating && params.context?.protect === true) {
      for (const [i, row] of batches[0].entries()) if (row.role === '旁白') results[i].role = '旁白'
    }
    return results
  }
}

module.exports = { Services, serviceTransport, mobileServiceDefaults }
