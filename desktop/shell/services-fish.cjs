'use strict'

const { createHash, randomUUID } = require('node:crypto')
const { recordings } = require('./services-reference.cjs')
const { decodeSpeech, fishModels, validateVoices } = require('./services-audio.cjs')
const { voiceDirectory } = require('./services-voices.cjs')

const origin = 'https://api.fish.audio'
const pending = '尚未确认保存结果。请先查询「我的音色」，避免重复创建。'

function field(value, max, key) {
  if (
    typeof value !== 'string' ||
    value.length > max ||
    !value.trim() ||
    /[\p{Cc}]/u.test(value) ||
    !value.isWellFormed() ||
    (key.length >= 6 && value.includes(key))
  )
    throw new Error('请检查音色名称、描述和试听文本，勿填写密钥。')
  return value.trim()
}

function candidates(bytes) {
  try {
    const { candidates: items } = JSON.parse(bytes.toString('utf8'))
    if (!Array.isArray(items) || items.length < 1 || items.length > 2) throw new Error()
    return items.map(({ audio_base64: encoded, signature: value }) => {
      const signature = value ?? ''
      if (
        typeof encoded !== 'string' ||
        typeof signature !== 'string' ||
        signature.length > 16000 ||
        /[\p{Cc}]/u.test(signature)
      )
        throw new Error()
      const bytes = Buffer.from(encoded, 'base64')
      if (
        bytes.length < 480 ||
        bytes.length > 10_000_000 ||
        bytes.toString('base64').replace(/=+$/, '') !== encoded.replace(/={1,2}$/, '')
      )
        throw new Error()
      // Validate and normalize playback, but preserve signed original audio for saving.
      const preview = decodeSpeech({ protocol: 'hub' }, { bytes })
      return { bytes, signature, preview }
    })
  } catch {
    throw new Error('Fish 未返回可用的 WAV 样音，请核对用量后再试。')
  }
}

function privateVoice(item, id) {
  if (
    typeof item?._id !== 'string' ||
    !/^[a-f0-9]{32}$/i.test(item._id) ||
    (id && id !== item._id) ||
    item.visibility !== 'private' ||
    item.type !== 'tts' ||
    item.dmca_taken_down
  )
    throw new Error(pending)
  if (item.state === 'failed') return { ready: false, failed: true }
  return { id: item._id, ready: item.state === 'trained' }
}

// /apikey/self can include account information. Only the permission verdict
// leaves this function. Older responses without scopes cannot verify them.
function checkScopes(bytes, profile) {
  let info
  try {
    info = JSON.parse(bytes.toString('utf8'))
    if (!info || typeof info !== 'object' || Array.isArray(info) || info.error || info.disabled)
      throw new Error()
    if (!Object.hasOwn(info, 'effective_scopes')) return false
    if (
      !Array.isArray(info.effective_scopes) ||
      info.effective_scopes.some((s) => typeof s !== 'string')
    )
      throw new Error()
  } catch {
    throw new Error('Fish Audio 未返回有效的密钥权限信息。')
  }
  const scopes = new Set(info.effective_scopes)
  if (scopes.has('*')) return true
  if (!scopes.has('tts:write')) throw new Error('此 Fish Audio 密钥缺少语音合成权限（tts:write）。')
  if (profile.fishInline) return true
  if (
    profile.autoDesign &&
    !['voice_design:write', 'models:write', 'models:read'].every((s) => scopes.has(s))
  )
    throw new Error('Fish 自动设计需要音色设计和音色库读写权限。请核对密钥或关闭自动设计。')
  if ((!profile.voices.length || profile.autoCast) && !scopes.has('models:read'))
    throw new Error(
      'Fish 自动选声需要音色库读取权限（models:read）。可填写已有音色 ID 并关闭自动选声。',
    )
  return true
}

async function findNarrator(request, key) {
  // Follow FishApi.connect's search order. Ignore private, withdrawn and
  // untrained entries. Never issue a speech or model-creation request.
  for (const [language, query] of [
    ['zh', '旁白'],
    ['zh', ''],
    ['', ''],
  ]) {
    let cursor = ''
    for (let page = 1; page <= 100; page++) {
      const directory = voiceDirectory({
        protocol: 'fish',
        automatic: true,
        language,
        query,
        cursor,
      })
      const { voices, next } = directory.parse(await request(directory.url))
      for (const { id, name } of voices) {
        if (key.length >= 6 && id.includes(key.toLowerCase())) continue
        const safe =
          name &&
          name !== id &&
          name.isWellFormed() &&
          !/sk-|bearer\s|:\/\/|[a-z]:[\\/]|\\\\/iu.test(name) &&
          !(key.length >= 6 && name.includes(key))
        return { id, name: safe ? name : '音色 ' + id.slice(-6) }
      }
      if (!next) break
      cursor = next
    }
  }
  throw new Error('未找到可用的 Fish 公用旁白，请核对音色库权限或填写已有音色 ID。')
}

class FishStudio {
  constructor() {
    this.drafts = new Map()
  }

  discard(ticket) {
    if (this.preview?.ticket === ticket) this.preview = undefined
  }

  async connect({ confirmed, profile, authorization, request }) {
    if (confirmed !== true) throw new Error('请先确认连接 Fish Audio。')
    if (
      profile?.protocol !== 'fish' ||
      profile.url !== origin + '/v1/tts' ||
      profile.auth !== 'Bearer' ||
      !fishModels.includes(profile.model) ||
      !Array.isArray(profile.voices) ||
      typeof authorization !== 'string' ||
      !/^Bearer [\x21-\x7e]{1,4096}$/.test(authorization)
    )
      throw new Error('请检查 Fish Audio 服务和密钥。')
    const voices = profile.voices.length || profile.fishInline ? validateVoices(profile) : []
    const verified = checkScopes(await request(origin + '/apikey/self'), profile)
    if (voices.length) return { voices, verified, narrator: null }
    const narrator = await findNarrator(request, authorization.slice(7))
    return { voices: [narrator.id], verified, narrator }
  }

  async run(params, authorization, reserve, request) {
    const { op, revision, submission } = params
    const key = authorization.slice(7)
    const account = createHash('sha256').update(authorization).digest('hex')
    if (op === 'fishDesign') {
      if (params.confirmed !== true) throw new Error('请先确认生成样音及费用。')
      const body = {
        instruction: field(params.brief, 2000, key),
        reference_text: field(params.sample, 150, key),
        n: 2,
      }
      await reserve()
      const bytes = await request(
        origin + '/v1/voice-design',
        body,
        { model: 'voice-design-1' },
        16 * 1024 * 1024,
      )
      const items = candidates(bytes)
      const ticket = randomUUID()
      this.preview = { ticket, account, revision, items }
      return { ticket, clips: items.map((item) => item.preview) }
    }
    if (typeof submission !== 'string' || !/^[a-f0-9-]{32,36}$/i.test(submission))
      throw new Error('请重新打开音色窗口。')
    const draft = this.drafts.get(submission)
    if (op === 'fishCheck') {
      if (!draft || draft.account !== account || draft.revision !== revision)
        throw new Error('请使用创建时的账户，在「我的音色」核对。')
      try {
        const url =
          origin + '/model' + (draft.id ? '/' + draft.id : '?self=true&page_size=100&page_number=1')
        const reply = JSON.parse((await request(url)).toString('utf8'))
        const matches = draft.id
          ? [reply]
          : reply.items.filter((i) => i.description === draft.receipt)
        if (matches.length !== 1) throw new Error()
        const voice = privateVoice(matches[0], draft.id)
        draft.id = voice.id
        return voice
      } catch {
        throw new Error(pending)
      }
    }
    if (op !== 'fishCreate' || params.confirmed !== true) throw new Error('请先确认创建私有音色。')
    if (draft) throw new Error(pending)
    const title = field(params.title, 80, key)
    let clips
    if (params.mode === 'clone' && params.authorized === true) {
      clips = recordings(params.clips)
    } else if (params.mode === 'design') {
      const item = this.preview
      if (
        !item ||
        item.ticket !== params.design ||
        item.account !== account ||
        item.revision !== revision ||
        !Number.isInteger(params.choice) ||
        !item.items[params.choice]
      )
        throw new Error('请使用生成样音时的账户和有效候选。')
      clips = [item.items[params.choice]]
    } else throw new Error('请确认已获授权使用所选录音。')
    const receipt = '听墨 · ' + randomUUID()
    const body = new FormData()
    for (const [name, value] of Object.entries({
      type: 'tts',
      title,
      visibility: 'private',
      train_mode: 'fast',
      description: receipt,
    }))
      body.append(name, value)
    for (const [index, clip] of clips.entries()) {
      body.append(
        'voices',
        new Blob([clip.bytes], { type: 'audio/wav' }),
        'voice-' + index + '.wav',
      )
      if (clip.signature) body.append('voice_design_signatures', clip.signature)
    }
    // No recorded voices are retained here. A lost POST can be reconciled by
    // its unique receipt, never by a possibly ambiguous user-supplied name.
    const entry = { account, revision, receipt }
    if (this.drafts.size >= 100) this.drafts.delete(this.drafts.keys().next().value)
    this.drafts.set(submission, entry)
    try {
      await reserve()
    } catch (e) {
      this.drafts.delete(submission)
      throw e
    }
    try {
      const result = await request(origin + '/model', body)
      const voice = privateVoice(JSON.parse(result.toString('utf8')))
      entry.id = voice.id
      return voice
    } catch (e) {
      // Once sent, never retry a create request, even on network failure.
      if ([400, 401, 402, 403, 422, 429].includes(e.httpStatus))
        return { ready: false, failed: true }
      return { ready: false, uncertain: true }
    }
  }
}
module.exports = { FishStudio, candidates, privateVoice, field }
