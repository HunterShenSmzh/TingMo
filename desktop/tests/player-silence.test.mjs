import assert from 'node:assert/strict'
import test from 'node:test'
import {
  canShorten,
  gapDelay,
  listenRate,
  longSilences,
  skipSilence,
} from '../ui/player-timeline.mjs'

test('expression changes the audible rate and each side of a real-time gap independently', () => {
  const prefs = { expression: true, skipLongSilence: true, speed: 2, gapMs: 525 }
  const before = { text: '好。', pause: 0.3, mood: '喜悦' },
    after = { mood: '低语' }
  assert.equal(listenRate(prefs, before), 2.06)
  assert.equal(listenRate(prefs, after), 1.88)
  assert.equal(listenRate(prefs, { mood: '平静' }), 2)
  assert.equal(listenRate({ ...prefs, expression: false }, after), 2)
  assert.equal(gapDelay(before, after, prefs, 206, 188, 0), 325)
  assert.equal(canShorten(prefs), false)
  assert.equal(canShorten({ ...prefs, expression: false }), true)
})

test('quiet detection respects the 1.1 second threshold and a single audible frame', () => {
  const rate = 24000
  const samples = new Float32Array(2.2 * rate).fill(140 / 32768)
  samples[26400] = -141 / 32768
  const initial = samples.slice()
  const skips = longSilences(samples, rate)
  assert.equal(skips.length, 1)
  assert.ok(Math.abs(skips[0][0] - 0.0825) < 1e-6)
  assert.ok(Math.abs(skips[0][1] - 1.0175) < 1e-6)
  assert.deepEqual(samples, initial)
  assert.deepEqual(longSilences(samples.subarray(26401), rate), [])
})

test('shortening retains both edges, caps lengthy rests and leaves audio positions intact', () => {
  const rate = 16000
  const samples = new Float32Array(16 * rate)
  samples.fill(-0.08, 2 * rate, 3 * rate)
  samples.fill(0.08, 13 * rate, 14 * rate)
  const skips = longSilences(samples, rate)
  assert.deepEqual(skips, [
    [0.15, 1.85],
    [3.6, 12.4],
    [14.15, 15.85],
  ])
  assert.equal(skipSilence(skips, 0.1), 0.1)
  assert.equal(skipSilence(skips, 0.15), 1.85)
  assert.equal(skipSilence(skips, 1.85), 1.85)
  assert.equal(skipSilence(skips, 2.5), 2.5)
  assert.equal(skipSilence(skips, 7), 12.4)
  assert.equal(skipSilence(skips, 14.5), 15.85)
  assert.equal(skipSilence(skips, 16), 16)
  assert.equal(skipSilence([], 2.5), 2.5)
})

test('intentional real-time pauses take precedence over automatic silence shortening', () => {
  const prefs = { skipLongSilence: true, gapMs: 550, speed: 2 }
  assert.equal(canShorten(prefs), false)
  assert.equal(canShorten({ ...prefs, speed: 1.5 }), true)
  assert.equal(canShorten({ ...prefs, gapMs: 0 }), true)
  assert.equal(canShorten({ ...prefs, gapMs: 0, skipLongSilence: false }), false)
})
