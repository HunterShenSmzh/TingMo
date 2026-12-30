'use strict'

const { createHash, randomUUID } = require('node:crypto')
const { unlink } = require('node:fs/promises')
const { HubSession, models } = require('./services-hub.cjs')
const { textValue } = require('./services-hub-models.cjs')
const { online } = require('./services-audio.cjs')
const { targetProfile } = require('./services-sample-reader.cjs')
const digest = (value) => createHash('sha256').update(value).digest('hex')
const expired = 'Hub 音色选择已变化，请重新核对。'
const traits = [
  /温柔|轻柔|温和|治愈|暖|gentle|warm/i,
  /低沉|浑厚|磁性|深沉|deep|bass/i,
  /明亮|清脆|清亮|清澈|甜美|bright|clear/i,
  /成熟|沉稳|稳重|可靠|calm/i,
  /活泼|俏皮|开朗|欢快|lively/i,
  /粗犷|沙哑|烟嗓|husky/i,
  /童声|孩子|儿童|child/i,
  /青年|年轻|少年|少女|young/i,
  /中年|middle/i,
  /老人|老年|elder/i,
]
const gender = (s) => (/女|female/i.test(s) ? 1 : /男|male/i.test(s) ? 2 : 0)
function person(a) {
  if (!textValue(a?.role, 128)) throw new Error('请检查参与选声的角色。')
  const names = [a.role, ...(Array.isArray(a.aliases) ? a.aliases.slice(0, 16) : [])]
    .filter((v) => textValue(v, 128))
    .map((s) => s.trim().toLowerCase())
  const style = [a.style, a.manner, a.age].filter((v) => textValue(v, 400)).join(' ')
  return { names, sex: gender(a.gender), hints: traits.filter((re) => re.test(style)) }
}

function select(people, pool) {
  const matched = new Set()
  const named = (who, v) => who.names.some((n) => v.lower.includes(n))
  // Reserve a name match for the right actor even if a narrator comes first.
  for (const v of pool) {
    v.lower = v.name.toLowerCase()
    v.owner = people.findIndex((p) => named(p, v))
  }
  return people.map((person, i) => {
    let best,
      top = -Infinity
    for (const item of pool) {
      if (matched.has(item.key) || (item.owner > i && !named(person, item))) continue
      const g = gender(item.name)
      const points =
        (named(person, item) ? 1000 : 0) +
        (g && person.sex ? (g === person.sex ? 30 : -90) : 0) +
        (item.voice ? 12 : 0) +
        person.hints.filter((re) => re.test(item.name)).length * 3
      if (points > top) {
        best = item
        top = points
      }
    }
    if (!best) throw new Error('Hub 音色库没有足够的独立参考音，请先补充或手动选声。')
    matched.add(best.key)
    return best
  })
}
function label(row) {
  if (textValue(row.name, 80) && !/[\\/]/.test(row.name)) return row.name.replaceAll(',', '，')
  return 'Hub 声音'
}
const source = (row) => digest(row.path.replaceAll('\\', '/'))
function usable(row, model) {
  return (
    row && (!model.needsText || row.text) && (model.id !== 'vibevoice' || !row.path.includes(','))
  )
}
function alias(item, voices) {
  const name = item.name.replaceAll('，', ' ').trim()
  let id = name + ' · ' + item.vid
  if (id.length > 120 || !textValue(id, 120)) id = 'Hub · ' + digest(item.vid).slice(0, 16)
  let value = id
  for (let i = 2; voices.has(value); i++) value = id + ' ' + i
  voices.add(value)
  return value
}
class HubMatching {
  async run(service, p, data) {
    const profile = p.reader ? targetProfile(data, p.reader) : data.speech
    const targetId = p.reader?.profileId || ''
    const model = models.find((m) => m.id === profile?.model)
    if (
      !profile?.autoCast ||
      !profile.hubDirectory ||
      (p.reader && (p.reader.primary || p.reader.voice)) ||
      profile.protocol !== 'hub' ||
      !['reference', 'single'].includes(model?.type) ||
      p.revision !== data.revision ||
      p.confirmed !== true
    )
      throw new Error(expired)
    const hub = new HubSession(profile.url, service.hub.send)
    if (p.op === 'hubMatchPlan') {
      if (
        !Array.isArray(p.people) ||
        !p.people.length ||
        p.people.length > 150 ||
        !Array.isArray(p.used) ||
        p.used.length > 3000
      )
        throw new Error('每次可匹配 1 至 150 位角色。')
      const people = p.people.map(person)
      // This is the only network call. Keep names, aliases and character traits local.
      const directory = await hub.voices()
      if (directory.size > 5000) throw new Error('Hub 音色库过大，请手动选择。')
      const busy = new Set(),
        occupied = new Set(),
        used = new Set(p.used.map((v) => JSON.stringify([v.profileId || '', v.voice])))
      const pool = []
      for (const { id, value } of [{ id: '', value: data.speech }, ...data.profiles]) {
        if (value?.protocol !== 'hub' || value.url !== profile.url) continue
        for (const ref of value.references || []) {
          const reserved = used.has(JSON.stringify([id, online + ref.voice]))
          if (id !== targetId && !reserved) continue
          const item = await service.samples.read(value, ref.voice)
          const row = item.vid && directory.get(item.vid)
          if (item.vid && !row) continue
          const key = row ? source(row) : digest(item.audio)
          if (reserved) busy.add(key)
          if (id !== targetId) continue
          occupied.add(key)
          if (
            row &&
            (!usable(row, model) || (model.acceptsText && row.text && item.text !== row.text))
          )
            continue
          pool.push({ key, voice: ref.voice, name: ref.voice, vid: item.vid, text: item.text })
        }
      }
      for (const item of [...directory.values()].sort((a, b) => a.id.localeCompare(b.id))) {
        const key = source(item)
        if (!occupied.has(key) && usable(item, model))
          pool.push({
            key,
            name: label(item),
            vid: item.id,
            text: model.acceptsText ? item.text : '',
          })
      }
      const chosen = select(
        people,
        pool.filter((v) => !busy.has(v.key)),
      )
      const voices = new Set(profile.voices)
      const rows = chosen.map((v) => ({
        voice: v.voice || alias(v, voices),
        vid: v.vid,
        text: v.text,
        key: v.key,
        existing: !!v.voice,
      }))
      if (voices.size > 150) throw new Error('选声后将超过 150 个音色，请先整理当前 Hub 配置。')
      const ticket = randomUUID()
      this.plan = {
        ticket,
        revision: p.revision,
        rows,
        scope: p.reader?.routeScope,
        expires: Date.now() + 600000,
      }
      return { ticket, rows: rows.map(({ voice, existing }) => ({ voice, existing })) }
    }
    const plan = this.plan
    if (
      p.op !== 'hubMatchApply' ||
      !plan ||
      plan.ticket !== p.ticket ||
      plan.revision !== p.revision ||
      plan.scope !== p.reader?.routeScope ||
      Date.now() > plan.expires
    )
      throw new Error(expired)
    this.plan = null
    const current = await hub.voices()
    const added = []
    try {
      for (const item of plan.rows) {
        if (!item.vid) continue
        const row = current.get(item.vid)
        if (
          !usable(row, model) ||
          source(row) !== item.key ||
          (model.acceptsText && row.text && row.text !== item.text)
        )
          throw new Error(expired)
        if (item.existing) continue
        if (!service.canProtect()) throw new Error('本机密钥保护不可用，无法保存样音。')
        const id = await service.samples.persist(profile, item.voice, item)
        added.push({ voice: item.voice, id })
      }
      const next = await service.transaction((d) => {
        if (d.revision !== p.revision) throw new Error(expired)
        if (!added.length) return
        const target = p.reader ? targetProfile(d, p.reader) : d.speech
        target.voices.push(...added.map((r) => r.voice))
        target.references ??= []
        target.references.push(...added)
        d.revision++
      })
      return service.state(next)
    } catch (e) {
      for (const item of added) await unlink(service.samples.path(item.id)).catch(() => {})
      throw e
    }
  }
}

module.exports = { HubMatching }
