'use strict'
const { waveInfo } = require('./recordings.cjs')
const { isDeepStrictEqual } = require('node:util')

// Remove only the quiet centre of an internal boundary, never the external edges.
// The timeline already applies the chosen sentence pause. Keep 15ms at either
// edge, protect quiet consonants, and never alter non-standard RIFF containers.
function trimBoundary(raw, first, last) {
  const { frames, sampleRate } = waveInfo(raw)
  if (frames * 2 !== raw.length - 44 || raw.toString('ascii', 36, 40) !== 'data') return raw
  const keep = Math.ceil(sampleRate * 0.015)
  let start = 0,
    end = frames
  if (!first) {
    while (start < frames && Math.abs(raw.readInt16LE(44 + start * 2)) < 45) start++
    start = Math.max(0, start - keep)
  }
  if (!last) {
    while (end > 0 && Math.abs(raw.readInt16LE(44 + (end - 1) * 2)) < 45) end--
    end = Math.min(frames, end + keep)
  }
  if (end - start < sampleRate * 0.08 || (!start && end === frames)) return raw
  const result = Buffer.concat([raw.subarray(0, 44), raw.subarray(44 + 2 * start, 44 + 2 * end)])
  result.writeUInt32LE(result.length - 8, 4)
  result.writeUInt32LE(result.length - 44, 40)
  return result
}

async function produce(recordings, { book, chapter, items, mp3 }) {
  const scripts = []
  for (const line of items) {
    const before = await recordings.request('recording', { book, chapter, id: line.id })
    if (line.expected != null) {
      if (before.current !== line.expected) throw Error('选中的录音已变更，请重新核对。')
    } else if (before.current) return null
    if (
      !before.script ||
      ['id', 'role', 'mood', 'pause', 'speech', 'delivery'].some(
        (k) => !isDeepStrictEqual(before.script[k] ?? null, line.expectedScript?.[k] ?? null),
      )
    )
      throw Error('台本已变更，合句前请再次核对。')
    scripts.push(before.script)
  }
  const result = await recordings.narrator.renderGroup(items.map((row) => row.speech))
  // A null result means no request was sent. Never retry a failed or partial render here.
  if (result === null) return null
  if (!result || result.waves?.length !== items.length)
    throw Error('合句分段不完整，请核对服务记录。')
  const updates = []
  let fallback = false
  for (const [index, { id, speech }] of items.entries()) {
    const raw = result.waves[index]
    const wave = result.edgeTrimmed
      ? raw
      : trimBoundary(raw, index === 0, index === items.length - 1)
    const { frames, sampleRate } = waveInfo(wave)
    let version
    if (mp3 === true && !fallback) {
      try {
        version = (await recordings.compress(wave))?.version
      } catch {
        fallback = true
      }
    }
    version ??= await recordings.store(wave)
    const route = require('./recording-route.cjs').takeRoute(
      speech,
      Boolean(speech.continuous && index + 1 < items.length && !result.warning),
    )
    updates.push({
      book,
      chapter,
      id,
      expected: items[index].expected ?? null,
      version,
      expectedScript: scripts[index],
      durationMs: Math.round((frames * 1000) / sampleRate),
      route,
    })
  }
  // All immutable files must be ready before a single SQLite transaction links the takes.
  const saved = await recordings.request('setRecordingGroup', { book, chapter, items: updates })
  if (recordings.narrator.moss?.previews)
    for (const [i, update] of updates.entries())
      await require('./services-moss-local.cjs').rememberTake(
        recordings.narrator,
        result.waves[i],
        update,
        update.version,
        scripts[i].role,
      )
  return {
    items: saved.items.map((item, i) => ({ ...item, durationMs: updates[i].durationMs, fallback })),
    warning: result.warning,
  }
}

async function runGroup(recordings, params) {
  const { book, chapter, items } = params
  if (recordings.maintenance) throw Error('请先完成录音管理。')
  if (
    ![book, chapter].every((n) => Number.isSafeInteger(n) && n > 0) ||
    !Array.isArray(items) ||
    items.length < 2 ||
    items.length > 3 ||
    items.some(
      (line, i) =>
        !Number.isSafeInteger(line.id) ||
        line.id < 1 ||
        line.id !== items[0].id + i ||
        line.speech?.cueId !== line.id ||
        line.speech?.book !== book,
    )
  )
    throw Error('请选择同章连续的两到三句。')
  const keys = items.map((line) => [book, chapter, line.id].join('/'))
  if (items.some((i) => !!i.expected !== !!items[0].expected))
    throw Error('同一组合句只能同时重配或同时新建。')
  if (keys.some((k) => recordings.jobs.has(k))) return null
  const task = produce(recordings, params)
  for (const k of keys) recordings.jobs.set(k, task)
  try {
    return await task
  } finally {
    for (const k of keys) if (recordings.jobs.get(k) === task) recordings.jobs.delete(k)
  }
}
module.exports = { runGroup, trimBoundary }
