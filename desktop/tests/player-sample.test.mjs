import assert from 'node:assert/strict'
import test from 'node:test'
import { inSample, playSample, sampleRanges, sampleReady } from '../ui/player-sample.mjs'

const narration = (i) => ({ id: i + 1, role: '旁白', text: '长'.repeat(36) })
const lines = Array.from({ length: 45 }, (_, i) => narration(i))
lines[20] = { ...lines[20], role: '青山' }
lines[21] = { ...lines[21], role: '云海' }
lines[22] = { ...lines[22], role: '明月' }
const range = { first: 19, last: 23 }

test('local voice sample choices prioritize mixed dialogue, preserve complete cues and do not overlap', () => {
  const picks = sampleRanges(lines)
  assert.equal(picks.length, 5)
  assert.deepEqual(picks[0], { first: 18, last: 22 })
  const seen = new Set()
  for (const choice of picks) {
    const section = sampleReady(lines, choice)
    assert.equal(section.ready, 0)
    assert.ok(section.lines.length <= 8)
    assert.equal(section.lines.map((c) => c.text).join('').length, 180)
    for (const { id } of section.lines) {
      assert.equal(seen.has(id), false)
      seen.add(id)
    }
  }
  assert.deepEqual(sampleRanges([]), [])
  assert.deepEqual(sampleRanges([{ text: '句'.repeat(800) }]), [{ first: 0, last: 0 }])
  assert.deepEqual(sampleRanges(Array.from({ length: 18 }, () => ({ text: '短' })))[0], {
    first: 0,
    last: 7,
  })
})

test('sample stop and seek boundaries use zero-based indices while queue IDs remain one-based', async () => {
  for (const i of [18, 24]) assert.ok(!inSample(range, i))
  for (const i of [19, 20, 23]) assert.ok(inSample(range, i))
  for (const invalid of [
    { first: 0, last: 8 },
    { first: 0, last: -1 },
    { first: 44, last: 45 },
  ])
    assert.throws(() => sampleReady(lines, invalid), /范围/)
  let opened = false,
    mode = '',
    cancelled = false,
    start
  const data = { cues: lines }
  const production = {
    making: () => false,
    follow: (d, first, callback, last) => {
      assert.equal(d, data)
      assert.equal(first, 20)
      assert.equal(last, 24)
      opened = true
      start = callback
    },
  }
  const options = {
    data,
    range,
    production,
    stopped: () => cancelled,
    begin: (type) => {
      mode = type
    },
  }
  await playSample(options)
  assert.ok(opened)
  assert.equal(mode, '')
  cancelled = true
  start()
  assert.equal(mode, '')
  cancelled = false
  await playSample(options)
  start()
  assert.equal(mode, 'follow')
  opened = false
  await playSample({
    ...options,
    continuity: {
      settle: async () => {
        cancelled = true
      },
    },
  })
  assert.ok(!opened)
})

test('an already recorded excerpt never launches a task, even when neighboring lines are missing', async () => {
  const data = { cues: lines.map((c, i) => (inSample(range, i) ? { ...c, current: 'v1' } : c)) }
  const options = {
    data,
    range,
    stopped: () => false,
    begin: (mode) => mode,
    production: { making: () => true, follow: () => assert.fail('unexpected synthesis') },
    continuity: { settle: () => assert.fail('unexpected preparation') },
  }
  assert.equal(await playSample(options), 'cache')
  data.cues[20].current = null
  assert.equal(await playSample(options), 'follow')
})
