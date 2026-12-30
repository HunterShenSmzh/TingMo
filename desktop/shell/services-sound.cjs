'use strict'

const { createHash, randomUUID } = require('node:crypto')
const { readFile } = require('node:fs/promises')
const { join } = require('node:path')
const { chatRequest } = require('./services-chat.cjs')
const { usageScope } = require('./services-usage.cjs')
const { soundSelection } = require('./services-sound-selection.cjs')
const kinds = ['music', 'beds', 'shots', 'stings']

// Keep the original 1-based positions even when analysis filters remove a line.
// Timing is only an estimate. Saved anchors are rebound to actual audio at playback.
function script(cues) {
  const bad = () => {
    throw Error('请检查本章台本，过滤后的内容为空或过长。')
  }
  if (!Array.isArray(cues) || !cues.length || cues.length > 10000) bad()
  let count = 0,
    size = 0,
    time = 0
  const rows = []
  const lines = cues.map((cue, i) => {
    const text = cue?.analysisText ?? cue?.text
    const role = cue?.role ?? '旁白'
    if (
      typeof text !== 'string' ||
      text.length > 8500 ||
      !text.isWellFormed() ||
      typeof role !== 'string' ||
      role.length > 64 ||
      !role.isWellFormed() ||
      /[\p{Cc}<>]|:\/\/|\b(?:sk-|bearer\s)/iu.test(role)
    )
      bad()
    size += text.length
    if (size > 400000) bad()
    const duration =
      Number.isSafeInteger(cue.durationMs) && cue.durationMs > 0 && cue.durationMs <= 3600000
        ? cue.durationMs
        : text.length * 230 + 300
    if (text.trim()) {
      count++
      rows.push([i + 1, time / 1000, duration / 1000, role, text])
    }
    time += duration
    return { text, role, duration }
  })
  if (!count) bad()
  return { lines, rows }
}
function label(item, repeated) {
  const { name, description, tags, category, seconds, kind } = item
  if (kind === 'music')
    return [name, seconds >= 120 && '长配', description].filter(Boolean).join('·')
  const hint =
    description && description !== name && description !== category
      ? description
      : (repeated || (kind === 'stings' && name.length <= 4)) &&
        tags?.find((s) => s.length >= 2 && s.length <= 10 && !name.includes(s) && !s.includes(name))
  return hint ? name + '·' + hint.slice(0, 14) : name
}
function palette(cues, assets, memory = {}) {
  if (!Array.isArray(assets) || !assets.length) throw Error('请先安装沉浸音效资源包。')
  const { lines, rows } = script(cues)
  const catalogue = soundSelection(lines, assets, memory)
  const codes = new Map(),
    selected = [],
    content = {}
  for (const kind of kinds) {
    const counts = new Map()
    for (const item of assets)
      if (item.kind === kind) counts.set(item.name, (counts.get(item.name) || 0) + 1)
    content[kind] = catalogue[kind]
      .map((item) => {
        const code = selected.push(item)
        codes.set(item.id, code)
        return code + ' ' + label(item, counts.get(item.name) > 1)
      })
      .join('|')
  }
  if (!selected.length) throw Error('本章没有匹配的音效候选，可改用本机匹配。')
  const prior = {}
  const codeFor = (id, kind) => {
    const code = codes.get(id)
    if (code && (!kind || selected[code - 1].kind === kind)) return code
  }
  if (codeFor(memory.score, 'music')) prior['上章尾曲'] = codeFor(memory.score, 'music')
  if (codeFor(memory.scene, 'beds')) prior['上章环境'] = codeFor(memory.scene, 'beds')
  const themes = new Map()
  for (const [, , , role] of rows) {
    if (!role || ['旁白', '对白'].includes(role) || themes.size >= 32) continue
    const code = codeFor(memory.themes?.[role], 'music')
    if (code) themes.set(role, code)
  }
  if (themes.size) prior['角色配乐参考'] = Object.fromEntries(themes)
  const recent = (Array.isArray(memory.recent) ? memory.recent : [])
    .slice(-64)
    .map((id) => codeFor(id))
    .filter(Boolean)
  if (recent.length) prior['近期多次使用'] = recent
  if (Object.keys(prior).length) content['前情参考'] = prior
  content['台本_段号p起秒预计秒数角色原文'] = rows
  return { content, lines, selected, assets, memory, count: rows.length }
}

function missing(items, { lines, selected, assets }) {
  if (!Array.isArray(items)) return []
  const seen = new Set(),
    gaps = []
  const included = new Set(selected.map((v) => v.kind + ':' + (v.family || v.id)))
  for (const item of items.slice(0, 12)) {
    if (!Array.isArray(item) || !kinds.includes(item[0]) || typeof item[1] !== 'string') continue
    const kind = item[0],
      name = item[1].trim()
    const key = kind + ':' + name
    if (!/^[一-鿿]{2,12}$/u.test(name) || seen.has(key)) continue
    if (
      lines.some(
        ({ role, text }) =>
          (role !== '旁白' && role.length >= 2 && name.includes(role)) ||
          (name.length > 5 && text.includes(name)),
      )
    )
      continue
    const found = assets.filter(
      (v) => v.kind === kind && (v.name === name || v.family === name || v.tags?.includes(name)),
    )
    if (found.some((v) => included.has(v.kind + ':' + (v.family || v.id)))) continue
    gaps.push({ kind, name, filtered: !!found.length })
    seen.add(key)
    if (gaps.length === 6) break
  }
  return gaps
}
function parseSound(text, snapshot) {
  const { lines, selected, assets, memory } = snapshot
  const bad = () => {
    throw Error('AI 音效编排结果无效，请使用本机匹配。')
  }
  let answer
  try {
    answer = JSON.parse(
      text
        .trim()
        .replace(/^\x60{3}(?:json)?\s*/i, '')
        .replace(/\s*\x60{3}$/, ''),
    )
  } catch {
    bad()
  }
  const events = [],
    seen = new Set()
  let count = 0
  const time = (e) => e.fraction * lines[e.line - 1].duration + e.offset
  for (const kind of kinds) {
    const rows = answer?.[kind]
    if (rows === undefined && kind === 'stings') continue
    if (!Array.isArray(rows) || rows.length > 512) bad()
    count += rows.length
    for (const row of rows) {
      if (!row || !Number.isSafeInteger(row.p) || typeof row.a !== 'string' || row.a.length > 12)
        continue
      const cue = lines[row.p - 1]
      if (!cue?.text.trim()) continue
      let item
      if (Object.hasOwn(row, 'id')) {
        const code =
          typeof row.id === 'string' && /^[1-9][0-9]{0,3}$/.test(row.id) ? Number(row.id) : row.id
        if (Number.isSafeInteger(code)) item = selected[code - 1]
      } else if (typeof row.name === 'string') {
        const names = selected.filter((v) => v.kind === kind && v.name === row.name)
        if (names.length === 1) item = names[0]
      }
      if (!item || item.kind !== kind) continue
      const pos = cue.text.indexOf(row.a)
      if (pos < 0 || (row.a && cue.text.lastIndexOf(row.a) !== pos)) continue
      const dt = row.dt ?? 0,
        depth = row.z ?? 2
      if (
        !Number.isFinite(dt) ||
        Math.abs(dt) > 1.5 ||
        !Number.isInteger(depth) ||
        depth < 1 ||
        depth > 4
      )
        continue
      if (kind === 'beds' && (!Number.isInteger(row.sec) || row.sec < 3)) continue
      const event = {
        line: row.p,
        kind,
        id: item.id,
        fraction: pos / cue.text.length,
        offset: Math.trunc(dt * 1000),
        span: kind === 'beds' ? Math.min(15, row.sec) * 1000 : 0,
        depth,
      }
      const key = JSON.stringify(event)
      if (!seen.has(key)) events.push(event)
      seen.add(key)
    }
  }
  if (count && !events.length) bad()
  events.sort((a, b) => a.line - b.line || time(a) - time(b))
  const { rotateTakes } = require('../ui/sound-plan.mjs')
  return { events: rotateTakes(events, assets, memory), gaps: missing(answer.missing, snapshot) }
}

// Quotes are ephemeral, single-use and bound to the model, exact input,
// prices, caller and candidate IDs. No prose or API credential goes on disk.
class SoundRequests {
  quotes = new Map()
  async prepare(profile, params, assets) {
    const snapshot = palette(params.cues, assets, params.memory || {})
    const prompt = await readFile(join(__dirname, 'services-sound-director.txt'), 'utf8')
    const request = chatRequest(profile, prompt, JSON.stringify(snapshot.content), 27000, {
      thinking: true,
    })
    const digest = createHash('sha256')
      .update(
        JSON.stringify([
          params.revision,
          usageScope(params),
          request.body,
          request.cost,
          snapshot.selected.map((v) => v.id),
        ]),
      )
      .digest('hex')
    if (params.op === 'planDirection') {
      const quote = randomUUID()
      if (this.quotes.size >= 32) this.quotes.delete(this.quotes.keys().next().value)
      this.quotes.set(quote, { digest, expires: Date.now() + 900000 })
      return { quote, cost: request.cost / 1e6, count: snapshot.count }
    }
    const saved = this.quotes.get(params.quote)
    if (
      !saved ||
      saved.expires < Date.now() ||
      saved.digest !== digest ||
      params.confirmed !== true
    )
      throw Error('请先确认本次编排的台本、素材和用量。')
    this.quotes.delete(params.quote)
    return { ...request, parse: (text) => parseSound(text, snapshot) }
  }
}

module.exports = { SoundRequests, palette, parseSound }
