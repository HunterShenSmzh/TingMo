import assert from 'node:assert/strict'
import test from 'node:test'
import {
  gapDelay,
  gapSelection,
  gapPresets,
  locate,
  resumeRewind,
  resumeSeconds,
  silenceEdges,
  sleepGain,
  timeline,
} from '../ui/player-timeline.mjs'

test('seek uses measured audio then persisted duration then estimates, preserving sub-second offsets', () => {
  const cues = [
    { durationMs: 3456, pause: 2 },
    { durationMs: 2100, pause: 0.3 },
    { text: '很长的原文。', speech: '风' },
  ]
  const edges = timeline(cues, [{ length: 1.5 }])
  assert.equal(edges[1], 1.5)
  assert.equal(edges[2], 3.6)
  assert.deepEqual(locate(edges, -10), { index: 0, ms: 0 })
  assert.deepEqual(locate(edges, 1.5), { index: 1, ms: 0 })
  assert.deepEqual(locate(edges, 2.764), { index: 1, ms: 1264 })
  assert.deepEqual(locate(edges, 99), { index: 2, ms: 460 })
  assert.equal(locate([0], 0), null)
})

test('resume validates chapter, cue and recording identity and clamps to the new duration', () => {
  const data = { book: { id: 2 }, chapter: 3 }
  const cue = { id: 7, current: 'original' }
  const saved = { chapter: 3, id: 7, version: 'original', ms: 1320 }
  const resume = (p) => resumeSeconds({ ...saved, ...p }, data, cue, 2)
  assert.equal(resume({}), 1.32)
  for (const change of [{ book: 3 }, { chapter: 4 }, { id: 8 }, { version: 'old' }, { ms: -1 }])
    assert.equal(resume(change), 0)
  assert.equal(resume({ ms: 5000 }), 1.999)
})

test('恢复播放可回退到前句，仅在同书同章、录音未变、没有缺句时跨句', () => {
  const data = {
    book: { id: 8 },
    chapter: 3,
    cues: [1, 2, 3].map((id) => ({ id, current: 'v' + id })),
  }
  const position = { book: 8, chapter: 3, id: 3, version: 'v3', ms: 1000 }
  const rewind = (delta, change = {}) =>
    resumeRewind(data, [0, 8, 11, 17], 2, { ...position, ...change }, delta)
  assert.equal(rewind(0), undefined)
  assert.deepEqual(rewind(5), { index: 0, ms: 7000 })
  assert.deepEqual(rewind(15), { index: 0, ms: 0 })
  for (const change of [
    { book: 3 },
    { id: 1 },
    { chapter: 2 },
    { version: 'old' },
    { ms: Number.NaN },
  ])
    assert.equal(rewind(5, change), undefined)
  data.cues[1].current = null
  assert.deepEqual(rewind(5), { index: 2, ms: 0 })
})

test('real-time pause accounts for speed, edge silence, waiting time, punctuation and authored pauses', () => {
  const samples = new Float32Array(24000)
  samples.fill(0.2, 2400, 19200)
  const { head, tail } = silenceEdges(samples, 24000)
  assert.deepEqual({ head, tail }, { head: 100, tail: 200 })
  const first = { text: '“停。”', pause: 0.3, end: 4, role: '甲' }
  const next = { start: 4, role: '甲' }
  const prefs = { gapMs: 400, speed: 2 }
  assert.equal(gapDelay(first, next, prefs, tail, head, 60), 190)
  assert.equal(gapDelay(first, next, prefs, tail, head, 500), 0)
  assert.equal(gapDelay({ ...first, pause: 1 }, next, prefs, tail, head, 60), 940)
  assert.equal(gapDelay({ ...first, pause: 0 }, next, prefs, tail, head, 60), 0)
  assert.equal(gapDelay({ ...first, text: '岸边' }, next, prefs, 0, 0, 0), 0)
  assert.equal(gapDelay({ ...first, text: '慢，' }, next, { ...prefs, gapMs: 325 }, 0, 0, 0), 160)
  assert.equal(gapDelay(first, next, { ...prefs, gapMs: 0 }, 0, 0, 60), 240)
})

test('sleep fade affects only the last ten seconds of a minute timer or final chapter', () => {
  assert.equal(sleepGain({ end: 15000 }, 10000, 3, true), 0.5)
  assert.equal(sleepGain({ end: 15000 }, 15001, 3, true), 0.03)
  assert.equal(sleepGain({ chapters: 2 }, 0, 3, true), 1)
  assert.equal(sleepGain({ chapters: 1 }, 0, 3, true), 0.3)
  assert.equal(sleepGain({ chapters: 1 }, 0, 3, false), 1)
})

test('playback presets match delivery rhythm at 1x, and preserve legacy and authored pauses', () => {
  const a = { role: '旁白', text: '她回头。', end: 4, pause: 0.3 }
  const b = { role: '梅', start: 5 }
  const settings = (mode, speed = 1) => ({ gapMs: gapPresets[mode], gapMode: mode, speed })
  const wait = (mode, speed) => gapDelay(a, b, settings(mode, speed), 70, 40, 20)
  assert.equal(gapSelection({ gapMs: 0 }), 'script')
  assert.equal(gapSelection({ gapMode: 'auto', gapMs: 0 }), 'script')
  assert.equal(gapSelection({ gapMode: 'natural', gapMs: 200 }), 'custom')
  assert.equal(wait('script'), 280)
  assert.equal(wait('raw'), 0)
  assert.equal(wait('natural'), 350)
  assert.equal(wait('compact'), 206)
  assert.equal(wait('relaxed'), 566)
  assert.equal(wait('natural', 2), 250)
  assert.equal(gapDelay({ ...a, pause: 1 }, b, settings('raw'), 70, 40, 20), 980)
  assert.equal(gapDelay(a, b, { gapMode: 'custom', gapMs: 0 }, 70, 40, 20), 0)
  const silent = {
    ...b,
    current: '54e8152d56bfcc4445148f8cbb7bd267a22fe6cfc290f70f60f11877c2b62505',
  }
  assert.equal(gapDelay(a, silent, settings('natural'), 70, 40, 20), 0)
})
