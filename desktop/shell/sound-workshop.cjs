'use strict'
const { createHash } = require('node:crypto')
const { localPlan, soundTimeline } = require('../ui/sound-plan.mjs')

const hash = (value) => createHash('sha256').update(JSON.stringify(value)).digest('hex')
const validId = (id) => typeof id === 'string' && /^[a-zA-Z0-9_-]{1,120}$/.test(id)
const kinds = new Set(['beds', 'shots', 'music', 'stings'])
const number = (x, lo, hi, fallback) => (Number.isFinite(x) && x >= lo && x <= hi ? x : fallback)
const take = (rows, n) => (Array.isArray(rows) ? rows.slice(0, n) : [])

function preferences(value) {
  const volume = (key, fallback) => number(value?.[key], 0, 1, fallback)
  const track = (key) => (validId(value?.[key]) ? value[key] : '')
  return {
    effects: value?.effects === true,
    effectsVolume: volume('effectsVolume', 0.5),
    scene: track('scene'),
    sceneVolume: volume('sceneVolume', 0.14),
    score: track('score'),
    scoreVolume: volume('scoreVolume', 0.08),
    pureVoice: value?.pureVoice === true,
    directed: value?.directed === true,
  }
}

function cleanEvents(rows, length, catalogue, manual, editing = false) {
  if (!Array.isArray(rows)) return
  const events = []
  const points = new Set()
  for (const row of take(rows, 16000)) {
    const { kind, id, line } = row || {}
    if (
      !kinds.has(kind) ||
      !Number.isInteger(line) ||
      line < 1 ||
      line > length ||
      !(
        (id === '' && (kind === 'beds' || kind === 'music')) ||
        (validId(id) && (!editing || catalogue.get(id)?.kind === kind))
      )
    )
      continue
    if (editing && manual) {
      const { depth = 2, fraction = 0, offset = 0, span = 0 } = row
      if (
        !Number.isInteger(depth) ||
        depth < 1 ||
        depth > 4 ||
        !Number.isFinite(fraction) ||
        fraction < 0 ||
        fraction > 1 ||
        !Number.isInteger(offset) ||
        Math.abs(offset) > 1500 ||
        !Number.isInteger(span) ||
        span < 0 ||
        span > 3600000
      )
        throw Error('音效参数超出范围，请调整位置、强度或持续时间。')
      const point = [kind === 'stings' ? 'shots' : kind, line, fraction, offset].join('/')
      if (points.has(point)) throw Error('同一音轨的触发位置重叠，请调整时间。')
      points.add(point)
    }
    events.push({
      kind,
      id,
      line,
      depth: Number.isInteger(row.depth) ? number(row.depth, 1, 4, 2) : 2,
      fraction: number(row.fraction, 0, 1, 0),
      offset: Math.round(number(row.offset, -1500, 1500, 0)),
      span: Math.round(number(row.span, 0, 3600000, 0)),
      ...(manual && { manual: true }),
    })
  }
  if (editing && events.length !== rows.length) throw Error('音库或台词已变化，请重新选取音效。')
  return events.sort((a, b) => a.line - b.line || a.fraction - b.fraction || a.offset - b.offset)
}

function gapsOf(rows) {
  const seen = new Set()
  const result = []
  for (const row of take(rows, 24)) {
    if (!kinds.has(row?.kind) || typeof row.name !== 'string') continue
    const name = row.name.trim().replace(/\s+/gu, ' ').slice(0, 64)
    const key = row.kind + '/' + name.toLowerCase()
    if (!name || seen.has(key)) continue
    seen.add(key)
    result.push({ kind: row.kind, name, filtered: row.filtered === true })
    if (result.length === 6) break
  }
  return result
}

function marksOf(rows, cues) {
  const ids = new Set(cues.map((c) => c.id))
  const byId = new Map()
  for (const row of take(rows, 32000)) {
    if (!row || !ids.has(row.id)) continue
    const mark = { id: row.id }
    if (
      [
        'none',
        'rain',
        'window_rain',
        'sea',
        'wind',
        'forest',
        'night',
        'env_thunder',
        'env_falls',
        'env_frogs',
        'env_leaves',
        'env_hearth',
        'env_clock',
        'env_rail',
        'env_fountain',
      ].includes(row.scene)
    )
      mark.scene = row.scene
    if (['none', 'calm', 'tense', 'tender'].includes(row.score)) mark.score = row.score
    if (row.keepScene === true) mark.keepScene = true
    if (row.keepScore === true) mark.keepScore = true
    byId.set(row.id, mark)
  }
  return byId
}

// Remember only a role digest, never another chapter's dialogue. Translate it
// back only when this same character actually appears in the current chapter.
function remember(cues, events, gaps) {
  const votes = new Map(),
    recent = []
  let score = '',
    scene = '',
    at = 0
  for (const [i, cue] of cues.entries()) {
    while (at < events.length && events[at].line <= i + 1) {
      const { kind, id } = events[at++]
      if (kind === 'music') score = id
      else if (kind === 'beds') scene = id
      else recent.push(id)
    }
    if (!score || !cue.role || cue.role === '旁白') continue
    if (!votes.has(cue.role)) votes.set(cue.role, new Map())
    const counts = votes.get(cue.role)
    counts.set(score, (counts.get(score) || 0) + 1)
  }
  const themes = [...votes]
    .slice(0, 96)
    .map(([role, counts]) => [hash(role), [...counts].sort((a, b) => b[1] - a[1])[0][0]])
  return { score, scene, recent: recent.slice(-28).reverse(), themes, gaps }
}

function continuity(cues, history, catalogue) {
  const memory = { score: '', scene: '', recent: [], themes: {}, lastTakes: {} }
  const roles = new Map(
    [...new Set(cues.map((c) => c.role).filter(Boolean))].map((role) => [hash(role), role]),
  )
  const votes = new Map()
  for (const [i, item] of take(history, 16).entries()) {
    if (!item) continue
    if (i === 0) {
      if (catalogue.get(item.score)?.kind === 'music') memory.score = item.score
      if (catalogue.get(item.scene)?.kind === 'beds') memory.scene = item.scene
    }
    for (const id of take(item.recent, 28)) {
      const asset = catalogue.get(id)
      if (!asset || !['shots', 'stings'].includes(asset.kind)) continue
      if (memory.recent.length < 30 && !memory.recent.includes(id)) memory.recent.push(id)
      if (asset.family && !Object.hasOwn(memory.lastTakes, asset.family))
        memory.lastTakes[asset.family] = id
    }
    for (const pair of take(item.themes, 96)) {
      if (!Array.isArray(pair)) continue
      const role = roles.get(pair[0]),
        id = pair[1]
      if (!role || catalogue.get(id)?.kind !== 'music') continue
      if (!votes.has(role)) votes.set(role, new Map())
      const counts = votes.get(role)
      counts.set(id, (counts.get(id) || 0) + 1)
    }
  }
  memory.themes = Object.fromEntries(
    [...votes].map(([role, counts]) => [role, [...counts].sort((a, b) => b[1] - a[1])[0][0]]),
  )
  return memory
}

function createWorkshop({ request, packs }) {
  const config = async () => preferences(await request('workState', { name: 'immersion' }))
  const state = async () => {
    const [library, settings] = await Promise.all([packs.call({ action: 'state' }), config()])
    return {
      ...library,
      settings,
      revision: hash([library.version, library.packs, library.assets.map((a) => a.id)]),
    }
  }

  async function resolve(p, cues, library) {
    const { book, chapter, action } = p
    const scope = { book, chapter }
    const record = await request('soundPlan', { action: 'get', ...scope })
    const key = hash(cues.map((c) => [c.id, c.text]))
    const revision = hash([key, record.data?.stamp || ''])
    if (p.revision && revision !== p.revision) throw Error('本章已更新，请重新打开音效编辑。')
    const raw = record.data?.key === key ? record.data : {}
    const { assets, settings } = library
    const catalogue = new Map(assets.map((a) => [a.id, a]))
    const memory = continuity(cues, record.history, catalogue)
    const data = {
      key,
      marks: [...marksOf(raw.marks, cues).values()],
      ai: cleanEvents(raw.ai, cues.length, catalogue, false),
      manual: cleanEvents(raw.manual, cues.length, catalogue, true),
      gaps: gapsOf(raw.gaps),
      choice: ['later', 'local'].includes(raw.choice) ? raw.choice : '',
    }
    const has = (e) => !e.id || catalogue.get(e.id)?.kind === e.kind
    const write = action !== 'plan'
    if (action === 'manual' || action === 'directed') {
      if (!p.revision || !Array.isArray(p.events)) throw Error('请重新打开章节。')
      if (action === 'manual')
        data.manual = cleanEvents(p.events, cues.length, catalogue, true, true)
      else {
        data.ai = cleanEvents(p.events, cues.length, catalogue, false, true)
        data.gaps = gapsOf(p.gaps)
        data.choice = ''
      }
    } else if (action === 'reset') {
      if (!p.revision) throw Error('请重新打开章节。')
      delete data.manual
    } else if (action === 'marks')
      data.marks = [...marksOf([...data.marks, ...take(p.marks, 16000)], cues).values()]
    else if (action === 'local' || action === 'later') data.choice = action
    const marks = marksOf(data.marks, cues)
    const lines = cues.map((c) => ({
      text: c.analysisText ?? c.text,
      role: c.role,
      hints: marks.get(c.id),
    }))
    const aiValid = !!data.ai && data.ai.every(has)
    const directed = settings.directed && aiValid && data.choice !== 'local'
    const base = data.manual || (directed ? data.ai : localPlan(lines, assets, memory))
    const events = base.filter(has)
    if (write) {
      data.stamp = require('node:crypto').randomUUID()
      const summary = remember(lines, events, data.gaps)
      if (data.gaps.length && data.ai)
        summary.required = [...new Set(data.ai.map((e) => e.id).filter(Boolean))]
      await request('soundPlan', { action: 'put', ...scope, data, summary })
    }
    return {
      revision: write ? hash([key, data.stamp]) : revision,
      events,
      memory,
      manual: !!data.manual,
      directed: !!directed,
      hasAI: aiValid,
      missing: base.length - events.length,
      choice: data.choice,
      marked: data.marks.length > 0,
    }
  }

  async function run(p) {
    if (p.action === 'state') return state()
    if (p.action === 'settings') {
      const data = preferences(p.settings)
      await request('workState', { name: 'immersion', data })
      return data
    }
    if (p.action === 'gaps') {
      const { assets } = await packs.call({ action: 'state' })
      return request('soundPlan', { action: 'gaps', assets: assets.map((a) => a.id) })
    }
    if (['import', 'remove', 'download', 'read'].includes(p.action)) {
      const result = await packs.call({ action: p.action, id: p.id, pack: p.pack })
      return p.action === 'read' ? result : { ...result, settings: await config() }
    }
    if (!['plan', 'manual', 'directed', 'marks', 'local', 'later', 'reset'].includes(p.action))
      throw Error('未知音效操作。')
    const { cues } = await request('open', {
      book: p.book,
      chapter: p.chapter,
      mode: 'peek',
      compact: true,
      readOnly: true,
    })
    return resolve(p, cues, await state())
  }
  let writes = Promise.resolve()
  function call(p) {
    if (p.action === 'cancel') return packs.call({ action: 'cancel' })
    if (p.action === 'progress') {
      const { phase, received, total } = packs.state()
      return { phase, received, total }
    }
    if (['read', 'state', 'gaps', 'plan'].includes(p.action)) return run(p)
    const task = writes.then(() => run(p))
    writes = task.catch(() => {})
    return task
  }
  async function mix(book, chapter, cues, settings) {
    const library = await state()
    library.settings.directed = true
    const plan = await resolve({ action: 'plan', book, chapter }, cues, library)
    return soundTimeline(cues, library.assets, plan.events, settings).map((item) => ({
      ...item,
      file: packs.file(item.id),
    }))
  }
  return { call, state, mix }
}

module.exports = { createWorkshop, preferences, cleanEvents, gapsOf, remember, continuity }
