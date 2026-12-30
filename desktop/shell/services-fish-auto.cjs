'use strict'

const { createHash, randomUUID } = require('node:crypto')
const { readFile, writeFile, lstat, unlink } = require('node:fs/promises')
const { candidates, privateVoice, field } = require('./services-fish.cjs')
const { usageScope } = require('./services-usage.cjs')
const { targetProfile } = require('./services-sample-reader.cjs')
const { voiceDirectory } = require('./services-voices.cjs')
const digest = (value) => createHash('sha256').update(value).digest('hex')
const origin = 'https://api.fish.audio'
const pending = '上次 Fish 操作结果待核对。请在「我的音色」选择已有结果，避免重复购买。'
const changed = 'Fish 账号或设置已变化，请重新确认。'
const refused = (e) => [400, 401, 402, 403, 404, 413, 422, 429].includes(e.httpStatus)
const validId = (id) => typeof id === 'string' && /^[0-9a-f]{32}$/i.test(id)

function json(bytes) {
  try {
    return JSON.parse(bytes.toString('utf8'))
  } catch {
    throw new Error('Fish 没有返回有效的 JSON。')
  }
}
async function checkAccess(request) {
  const data = json(await request(origin + '/apikey/self'))
  const scopes = data?.effective_scopes
  if (
    !Array.isArray(scopes) ||
    (!scopes.includes('*') &&
      !['tts:write', 'voice_design:write', 'models:read', 'models:write'].every((v) =>
        scopes.includes(v),
      ))
  )
    throw new Error('请先核对 Fish 密钥的语音合成、音色设计和音色库读写权限。')
}
async function recover(request, task) {
  if (task.modelId) {
    if (!validId(task.modelId)) throw new Error(pending)
    return privateVoice(json(await request(origin + '/model/' + task.modelId)), task.modelId)
  }
  let match
  const seen = new Set()
  for (let page = 1; page <= 1000; page++) {
    const result = json(
      await request(origin + '/model?self=true&page_size=100&page_number=' + page),
    )
    if (!Array.isArray(result?.items) || result.items.length > 100) throw new Error(pending)
    const count = seen.size
    for (const row of result.items) {
      if (!validId(row?._id) || seen.has(row._id)) continue
      seen.add(row._id)
      if (row.description !== task.receipt) continue
      if (match) throw new Error(pending)
      match = privateVoice(row)
    }
    if (!(result.has_more ?? result.items.length === 100)) {
      if (match) return match
      break
    }
    if (count === seen.size) break
  }
  throw new Error(pending)
}

async function saveClip(service, id, role, item) {
  await service.samples.ensureDirectory()
  try {
    const sealed = service.storage.encryptString(
      JSON.stringify({
        role,
        signature: item.signature,
        audio_base64: item.bytes.toString('base64'),
      }),
    )
    await writeFile(service.samples.path(id), sealed, { mode: 0o600, flag: 'wx' })
  } catch {
    throw new Error('无法保存已付费 Fish 样音，请先核对服务账单。')
  }
}
async function loadClip(service, id, role) {
  try {
    await service.samples.ensureDirectory()
    const path = service.samples.path(id)
    const info = await lstat(path)
    if (!info.isFile() || info.size > 48 * 1024 * 1024) throw new Error()
    const data = JSON.parse(service.storage.decryptString(await readFile(path)))
    if (data.role !== role) throw new Error()
    return candidates(Buffer.from(JSON.stringify({ candidates: [data] })))[0]
  } catch {
    throw new Error('无法解锁已有 Fish 样音，请手动核对已购记录。')
  }
}

class FishActors {
  constructor() {
    this.sessions = new Map()
    this.busy = new Set()
  }
  async run(service, p, data, send) {
    const profile = p.reader ? targetProfile(data, p.reader) : data.speech
    const independent = !!p.reader
    if (
      p.revision !== data.revision ||
      profile?.protocol !== 'fish' ||
      profile.fishInline ||
      (!profile.autoDesign &&
        !(independent && ['fishActorState', 'fishActorPublic', 'fishActorAdmit'].includes(p.op))) ||
      (independent && (p.reader.voice || p.reader.primary || p.reader.fallback)) ||
      !profile.secret ||
      p.key ||
      p.ticket
    )
      throw new Error(changed)
    const headers = await service.headers(profile)
    const owner = digest(headers.Authorization)
    const key = headers.Authorization.slice(7)
    const identify = (role) => digest(owner + '\n' + field(role, 256, key))
    const request = (url, body, extra, limit = 4 * 1024 * 1024) =>
      send(url, { ...headers, ...extra }, body, limit)
    const batch = usageScope(p)
    if (!batch.book || !batch.batchId) throw new Error('Fish 自动设计需要当前书籍和制作批次。')
    const count = (d) =>
      Object.values(d.fishActors || {}).filter((item) => item.batch === batch.batchId).length
    if (p.op === 'fishActorState') {
      if (!Array.isArray(p.roles) || !p.roles.length || p.roles.length > 150)
        throw new Error('待选声角色数量无效。')
      const ids = p.roles.map(identify)
      const session = randomUUID()
      if (this.sessions.size >= 8) this.sessions.delete(this.sessions.keys().next().value)
      this.sessions.set(session, {
        owner,
        ids,
        batch: batch.batchId,
        book: batch.book,
        scope: p.reader?.routeScope,
        revision: p.revision,
        ...(independent ? { public: new Set(), next: '' } : {}),
        expires: Date.now() + 30 * 60000,
      })
      return {
        session,
        created: count(data),
        roles: ids.map((id) => {
          const entry = data.fishActors?.[id]
          return {
            stage: entry?.stage || 'new',
            voice: entry?.stage === 'ready' ? entry.modelId : '',
          }
        }),
      }
    }
    const session = this.sessions.get(p.session)
    const role = identify(p.roleKey)
    if (
      !session ||
      session.owner !== owner ||
      session.batch !== batch.batchId ||
      session.book !== batch.book ||
      session.scope !== p.reader?.routeScope ||
      session.revision !== p.revision ||
      session.expires < Date.now() ||
      !session.ids.includes(role)
    )
      throw new Error(changed)
    const task = data.fishActors?.[role]
    if (this.busy.has(role)) throw new Error(pending)
    this.busy.add(role)
    try {
      if (p.op === 'fishActorLoad' && task?.stage === 'draft')
        return { bytes: (await loadClip(service, task.id, role)).preview }
      if (p.confirmed !== true) throw new Error('请确认 Fish 操作、费用和目标账号。')
      if (independent && p.op === 'fishActorPublic') {
        if (
          p.cursor !== session.next ||
          Number(p.cursor || 1) > 100 ||
          (session.language && session.language !== p.language) ||
          !['zh', 'en', 'ja', 'ko', 'fr', 'de', 'es', 'ru'].includes(p.language)
        )
          throw new Error(changed)
        session.next = null
        session.language = p.language
        const directory = voiceDirectory({
          protocol: 'fish',
          personal: false,
          automatic: true,
          language: p.language,
          cursor: p.cursor,
        })
        const page = directory.parse(await request(directory.url, undefined, {}, 2 * 1024 * 1024))
        page.voices = page.voices.filter((v) => !v.name.includes(key)).slice(0, 40)
        for (const row of page.voices) session.public.add(row.id)
        session.next = page.next || null
        return page
      }
      if (independent && p.op === 'fishActorAdmit') {
        if (
          !validId(p.id) ||
          !(session.public.has(p.id) || (task?.stage === 'ready' && task.modelId === p.id))
        )
          throw new Error(changed)
        this.sessions.delete(p.session)
        return service
          .transaction(async (d) => {
            const target = targetProfile(d, p.reader)
            if (
              d.revision !== p.revision ||
              digest((await service.headers(target)).Authorization) !== owner
            )
              throw new Error(changed)
            if (target.voices.includes(p.id)) return
            if (target.voices.length >= 150) throw new Error('Fish 已有 150 个音色，请先整理。')
            target.voices.push(p.id)
            d.revision++
          })
          .then((d) => ({ revision: d.revision }))
      }
      const design = p.op === 'fishActorDesign'
      const reserve = (prepare) => {
        const price = design ? profile.designPrice : profile.registerPrice
        return service.reserve(
          'speech',
          p.revision,
          Math.ceil(price * 1e6),
          {
            ...batch,
            kind: design ? 'design' : 'register',
            protocol: 'fish',
            model: design ? 'voice-design-1' : 'Fish 私有音色',
            unit: 'requests',
            units: 1,
          },
          headers,
          prepare,
        )
      }
      if (design) {
        if (task) throw new Error(pending)
        if (count(data) >= profile.designLimit) throw new Error('已达本批 Fish 自动设计上限。')
        if (!service.canProtect()) throw new Error('系统密钥保护不可用，无法保留付费样音。')
        const language = p.language
        if (!['zh', 'en', 'ja', 'ko', 'fr', 'de', 'es', 'ru'].includes(language))
          throw new Error('请检查 Fish 声音语言。')
        const body = {
          instruction: field(p.brief, 400, key),
          reference_text: field(p.sample, 80, key),
          language,
          n: 1,
        }
        if (!session.verified) {
          await checkAccess(request)
          session.verified = true
        }
        const id = randomUUID()
        const charged = await reserve((d) => {
          if (d.fishActors?.[role] || count(d) >= profile.designLimit) throw new Error(pending)
          d.fishActors ??= {}
          d.fishActors[role] = { id, stage: 'designing', batch: batch.batchId }
        })
        let item
        try {
          const response = await request(
            origin + '/v1/voice-design',
            body,
            { model: 'voice-design-1' },
            16 * 1024 * 1024,
          )
          const items = candidates(response)
          if (items.length !== 1) throw new Error()
          item = items[0]
          await saveClip(service, id, role, item)
        } catch (error) {
          if (refused(error)) {
            await service.transaction((d) => {
              delete d.fishActors[role]
            })
            throw error
          }
          throw new Error(pending)
        }
        await service.transaction((d) => {
          d.fishActors[role].stage = 'draft'
        })
        await service.settle(charged)
        return { bytes: item.preview }
      }
      if (!task) throw new Error(pending)
      let result
      if (p.op === 'fishActorCreate' && task.stage === 'draft') {
        const item = await loadClip(service, task.id, role)
        const receipt = '听墨 · ' + randomUUID()
        const form = new FormData()
        for (const [k, v] of Object.entries({
          type: 'tts',
          title: '听墨音色 ' + task.id.slice(0, 8),
          description: receipt,
          visibility: 'private',
          train_mode: 'fast',
        }))
          form.append(k, v)
        form.append('voices', new Blob([item.bytes], { type: 'audio/wav' }), 'voice-0.wav')
        if (item.signature) form.append('voice_design_signatures', item.signature)
        const charged = await reserve((d) => {
          const entry = d.fishActors[role]
          if (entry.id !== task.id || entry.stage !== 'draft') throw new Error(pending)
          Object.assign(entry, { stage: 'submitted', receipt })
        })
        try {
          result = privateVoice(json(await request(origin + '/model', form)))
        } catch (error) {
          if (refused(error)) {
            await service.transaction((d) => {
              d.fishActors[role].stage = 'draft'
            })
            throw error
          }
          throw new Error(pending)
        }
        await service.settle(charged)
      } else if (p.op === 'fishActorCheck' && task.stage === 'submitted') {
        result = await recover(request, task)
      } else throw new Error(pending)
      await service.transaction((d) => {
        const entry = d.fishActors[role]
        if (result.id) entry.modelId = result.id
        if (result.ready) entry.stage = 'ready'
        if (result.failed) entry.stage = 'failed'
      })
      if (result.ready) {
        await service.samples.ensureDirectory()
        await unlink(service.samples.path(task.id)).catch(() => {})
      }
      return result
    } finally {
      this.busy.delete(role)
    }
  }
}
module.exports = { FishActors }
