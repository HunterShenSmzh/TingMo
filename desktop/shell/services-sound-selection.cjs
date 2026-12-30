'use strict'

const { families, atmosphere, settings, everyday } = require('./services-sound-words.cjs')
const imagined =
  /没有|并未|未曾|没能|没敢|不敢|不能|不要|禁止|无声|悄无声息|听不到|听不见|要是|如果|假如|倘若|本想|本要|差点|仿佛|好像|如同|宛如|回忆|想起|梦见|据说|听说/
const simplify = (word) => word.replace(/[了着的]/g, '')
const words = (item) => [item.name, ...(item.tags || [])]
const group = (item) => item.family || item.id
const contains = (text, terms) => terms.some((term) => text.includes(term))
function counts(values) {
  const result = new Map()
  for (const value of values) result.set(value, (result.get(value) || 0) + 1)
  return result
}

// Material and action reinforce one another in one clause only. Build a
// reverse index once rather than rescanning the chapter for every tag.
function chapter(parts) {
  const raw = parts.join('\n')
  const related = families.filter((terms) => contains(raw, terms))
  const absent = settings.filter((terms) => !contains(raw, terms))
  const clauses = parts.map(simplify)
  const pairs = new Map()
  for (const [index, text] of clauses.entries()) {
    for (let n = 1; n < text.length; n++) {
      const pair = text.slice(n - 1, n + 1)
      if (!pairs.has(pair)) pairs.set(pair, [])
      const lines = pairs.get(pair)
      if (lines.at(-1) !== index) lines.push(index)
    }
  }
  function match(terms, frequency) {
    const votes = new Map(),
      seen = new Set()
    let best = 0
    for (const term of terms.map(simplify)) {
      for (let n = 1; n < term.length; n++) {
        const pair = term.slice(n - 1, n + 1)
        const lines = pairs.get(pair)
        if (!lines) continue
        if (n === 1 && lines.some((i) => clauses[i].includes(term))) return 100 + term.length
        if (seen.has(pair)) continue
        seen.add(pair)
        const score = Math.min(16, 18 - (frequency.get(pair) || 0))
        if (score <= 0 || best >= 80) continue
        for (const line of lines) {
          const sum = (votes.get(line) || 0) + score
          votes.set(line, sum)
          best = Math.max(best, sum)
        }
      }
    }
    return Math.min(best, 80)
  }
  const nearby = new Map()
  // Find the mood around the named place, ignoring changes in other scenes.
  function ambienceFit({ name, description }, labels) {
    const moods = atmosphere.filter((terms) => contains(name + '|' + (description || ''), terms))
    if (!moods.length) return 0
    let other = false
    for (const terms of related) {
      if (!contains(labels.join('|'), terms)) continue
      if (!nearby.has(terms)) {
        const indices = new Set()
        for (const term of terms)
          for (const i of pairs.get(term.slice(0, 2)) || [])
            if (clauses[i].includes(term)) indices.add(i)
        const places = Array.from(indices, (i) =>
          clauses.slice(Math.max(0, i - 1), i + 2).join('|'),
        ).join('|')
        nearby.set(
          terms,
          atmosphere.filter((words) => contains(places, words)),
        )
      }
      for (const mood of nearby.get(terms)) {
        if (moods.includes(mood)) return 54
        other = true
      }
    }
    return other ? -16 : 0
  }
  return {
    match,
    related,
    ambienceFit,
    mentions: (name) => pairs.has(name.slice(0, 2)),
    unsupported: (name, category) =>
      absent.some((terms) => contains(name + '|' + (category || ''), terms)),
  }
}

function soundSelection(cues, assets, memory = {}) {
  const clauses = cues
    .flatMap((c) => c.text.split(/[，。！？；：、,.!?;:\n]+/))
    .filter((s) => s.trim())
  const present = clauses.filter((s) => !imagined.test(s))
  const physical = chapter(present)
  const emotion = present.length === clauses.length ? physical : chapter(clauses)
  const omitted = clauses.filter((s) => imagined.test(s)).join('\n')
  const recent = counts(Array.isArray(memory.recent) ? memory.recent : [])
  const frequency = new Map()
  for (const asset of assets) {
    if (asset.kind === 'music') continue
    const distinct = new Set()
    for (const term of [...words(asset), asset.description || ''].map(simplify))
      for (let n = 1; n < term.length; n++) distinct.add(term.slice(n - 1, n + 1))
    for (const pair of distinct) frequency.set(pair, (frequency.get(pair) || 0) + 1)
  }
  function pick(kind, min, max) {
    const mood = kind === 'stings'
    const index = mood ? emotion : physical
    const items = assets.filter((item) => item.kind === kind)
    const ranked = []
    for (const item of items) {
      const { id, name, description = '', category } = item
      const labels = words(item)
      const relevance = index.match(labels, frequency)
      const preferred = id === memory.scene
      const mentioned = index.mentions(name)
      if (!mood && relevance < 100) {
        if (contains(omitted, labels)) continue
        if (!preferred && index.unsupported(name, category) && (kind === 'beds' || !mentioned))
          continue
      }
      const acoustic = Math.min(36, index.match([description.split('，非')[0]], frequency)) >> 1
      const info = [...labels, description].join('|')
      let themes = 0
      for (const terms of index.related)
        themes += contains(name, terms) ? 18 : contains(info, terms) ? 9 : 0
      const place = kind === 'beds' ? index.ambienceFit(item, labels) : 0
      const score =
        relevance +
        acoustic +
        place +
        Math.min(48, themes) +
        (mentioned ? 18 : 0) +
        (preferred ? 32 : 0) +
        (everyday.has(name) ? 4 : 0) -
        Math.min(3, recent.get(id) || 0) * 3
      ranked.push({ item, score, keep: relevance >= 100 || preferred || everyday.has(name) })
    }
    ranked.sort((a, b) => b.score - a.score || (a.item.id < b.item.id ? -1 : 1))
    const families = new Set()
    const sorted = ranked.filter(({ item }) => {
      if (families.has(group(item))) return false
      families.add(group(item))
      return true
    })
    const limit = Math.min(max, Math.max(min, sorted.filter((v) => v.keep || v.score >= 14).length))
    const chosen = new Set()
    for (const { item, keep } of sorted) if (keep && chosen.size < limit) chosen.add(item)
    const groups = new Map()
    for (const { item, score } of sorted) {
      if (chosen.size >= limit) break
      if (chosen.has(item) || (!mood && score <= 0)) continue
      const key = item.category || item.id.split('_')[0]
      const used = groups.get(key) || 0
      if (used < Math.floor(limit / 4)) {
        chosen.add(item)
        groups.set(key, used + 1)
      }
    }
    for (const { item, score } of sorted) {
      if (chosen.size >= limit) break
      if (score > 0 || mood || items.length <= min) chosen.add(item)
    }
    return sorted.map((v) => v.item).filter((item) => chosen.has(item))
  }
  return {
    music: assets.filter((v) => v.kind === 'music'),
    beds: pick('beds', 15, 30),
    shots: pick('shots', 80, 150),
    stings: pick('stings', 30, 50),
  }
}

module.exports = { soundSelection }
