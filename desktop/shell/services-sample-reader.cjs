'use strict'

const { randomUUID, createHash } = require('node:crypto')
const { route, routeScope } = require('./services-profiles.cjs')
const { online } = require('./services-audio.cjs')
const { voiceSpec } = require('../ui/services-custom.mjs')

const changed = () => new Error('角色朗读模型或制样来源已变化，请重新核对。')
const enabled = (value) =>
  value && (value.secret || ['hub', 'custom', 'openai'].includes(value.protocol))

function targetProfile(data, reader) {
  if (!reader || typeof reader.profileId !== 'string') throw changed()
  const profile = route(data, reader.profileId)
  if (!enabled(profile) || reader.routeScope !== routeScope(profile, reader.profileId))
    throw changed()
  if (
    reader.voice != null &&
    (typeof reader.voice !== 'string' ||
      !reader.voice.startsWith(online) ||
      !profile.voices.includes(reader.voice.slice(online.length)))
  )
    throw new Error('独立朗读音色已变化，请重新选择。')
  return profile
}

// A synthetic label is local to the reference slot. Never invent an ID
// that will be sent to a custom endpoint as a real server-side voice.
function spareSlot(profile) {
  if (
    !(profile.requiresReference || profile.acceptsReference) ||
    profile.voices.length >= 150 ||
    (profile.protocol === 'custom' && voiceSpec(profile.template).ids)
  )
    return null
  for (let i = 1; i <= 150; i++) {
    const label = '角色样音 ' + String(i).padStart(2, '0')
    if (!profile.voices.includes(label)) return online + label
  }
  return null
}

function normalize(data, raw, selection) {
  const profile = targetProfile(data, raw)
  const reader = { profileId: raw.profileId, routeScope: raw.routeScope }
  if (raw.voice) {
    reader.voice = raw.voice
    if (raw.locked === true) reader.locked = true
  }
  if (raw.fallback && !raw.primary) throw changed()
  if (raw.nativeDesign === true) {
    if (raw.primary || profile.protocol !== 'moss' || !profile.mossOwner)
      throw new Error('专属设计需要已同步的 MOSS 模型，不能与外部制样来源并用。')
    reader.nativeDesign = true
  }
  if (raw.primary) {
    if (profile.protocol === 'moss') {
      if (!profile.mossOwner) throw new Error('请先同步该 MOSS 账号的音色目录。')
      const price = raw.registerPrice
      if (!Number.isFinite(price) || price < 0 || price > 1000000)
        throw new Error('请填写 MOSS 每次注册的价格，免费填 0。')
      reader.registerPrice = price
    } else if (!profile.requiresReference && !profile.acceptsReference)
      throw new Error('所选朗读模型不接收参考音。')
    const choice = selection(
      data,
      {
        primary: raw.primary,
        fallback: raw.fallback,
        discover: raw.discover === true,
      },
      true,
    )
    reader.primary = choice.primary
    if (choice.fallback) reader.fallback = choice.fallback
    if (choice.discover) reader.discover = true
  }
  if (
    reader.voice &&
    profile.requiresReference &&
    !reader.primary &&
    !profile.references?.some((r) => online + r.voice === reader.voice)
  )
    throw new Error('所选音色缺少参考音，请指定制样来源或先绑定样音。')
  return reader
}

function checkDestination(data, p) {
  const profile = targetProfile(data, p.reader)
  if (
    p.targetId !== p.reader.profileId ||
    p.emotion ||
    p.pin !== true ||
    !p.reader.primary ||
    (!profile.requiresReference && !profile.acceptsReference) ||
    typeof p.targetVoice !== 'string' ||
    !p.targetVoice.startsWith(online) ||
    (p.reader.voice && p.reader.voice !== p.targetVoice)
  )
    throw changed()
  const voice = p.targetVoice.slice(online.length)
  if (profile.references?.some((r) => r.voice === voice))
    throw new Error('这个音色已有样音，独立选声不会覆盖。')
  if (!profile.voices.includes(voice) && spareSlot(profile) !== p.targetVoice) throw changed()
  return { profile, voice }
}

const digest = (s) => createHash('sha256').update(JSON.stringify(s)).digest('hex')

// A short-lived quote freezes one book/role, the destination, both possible
// sources and any linked account. It never substitutes for user consent.
class ReaderTickets {
  constructor() {
    this.rows = new Map()
  }
  async stamp(service, data, p, reader, sampleRoute) {
    if (
      !Number.isSafeInteger(p.book) ||
      p.book < 1 ||
      typeof p.roleKey !== 'string' ||
      p.roleKey.length > 256 ||
      !p.roleKey ||
      p.revision !== data.revision ||
      !reader.primary
    )
      throw changed()
    const target = targetProfile(data, reader)
    const accounts = []
    for (const profile of [
      target,
      ...[reader.primary, reader.fallback]
        .filter(Boolean)
        .map((v) => sampleRoute(data, v.profileId)),
    ]) {
      if (!profile) throw changed()
      if (profile.linked) accounts.push(await service.headers(profile))
    }
    return digest([
      data.revision,
      p.book,
      p.roleKey,
      p.batchId,
      p.targetVoice,
      p.narrator === true,
      p.language,
      p.voiceGender,
      p.voiceAge,
      reader,
      accounts,
    ])
  }
  async issue(service, data, p, reader, sampleRoute) {
    if (targetProfile(data, reader).protocol !== 'moss') checkDestination(data, p)
    const stamp = await this.stamp(service, data, p, reader, sampleRoute)
    const readerTicket = randomUUID()
    if (this.rows.size >= 24) this.rows.delete(this.rows.keys().next().value)
    this.rows.set(readerTicket, { stamp, expires: Date.now() + 600000, used: new Set() })
    return { readerTicket }
  }
  async verify(service, data, p, reader, sampleRoute, consume = false) {
    const row = this.rows.get(p.readerTicket)
    if (
      !row ||
      row.expires < Date.now() ||
      row.stamp !== (await this.stamp(service, data, p, reader, sampleRoute))
    )
      throw changed()
    if (!consume) return
    const attempt = p.fallbackOf ? 'fallback' : 'primary'
    if (row.used.has(attempt) || row.used.has('fallback'))
      throw new Error('本次制样请求已提交，请先核对结果。')
    row.used.add(attempt)
  }
}
module.exports = { targetProfile, spareSlot, normalize, checkDestination, ReaderTickets }
