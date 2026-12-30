import test from 'node:test'
import assert from 'node:assert/strict'
import { applyLevel, levelGain, leveledWave, exportGap, measureEdges } from '../ui/audio-level.mjs'
import { encodeWave } from '../ui/pcm.mjs'

test('loudness metering normalizes sustained speech at different rates without boosting silence', () => {
  for (const rate of [16000, 24000, 44100, 48000]) {
    const samples = Int16Array.from({ length: rate }, (_, i) =>
      Math.round(3000 * Math.sin((i * 2000 * Math.PI) / rate)),
    )
    const gain = levelGain(samples, rate)
    assert.ok(gain > 1.6 && gain < 1.85)
    applyLevel(samples, rate)
    assert.ok(Math.abs(levelGain(samples, rate) - 1) < 0.005)
    assert.equal(levelGain(new Int16Array(rate), rate), 1)
    assert.equal(levelGain(samples.subarray(0, 300), rate), 1)
  }
})
test('leveling works on a copy even for buffers pointing to part of a WAV container', () => {
  const original = Buffer.from(
    encodeWave({
      sampleRate: 24000,
      channels: [Float32Array.from({ length: 24000 }, (_, i) => Math.sin(i * 0.12) * 0.55)],
    }),
  )
  const larger = Buffer.concat([Buffer.alloc(9), original])
  const changed = Buffer.from(leveledWave(larger.subarray(9)))
  assert.deepEqual(larger.subarray(9), original)
  assert.deepEqual(changed.subarray(0, 44), original.subarray(0, 44))
  assert.notDeepEqual(changed, original)
  assert.equal(changed.length, original.length)
  assert.equal(leveledWave(larger), larger)
})
test('pacing uses paragraph breaks, discounts existing quiet edges, and honors explicit edits', () => {
  const pcm = new Int16Array(24000)
  pcm.fill(400, 2400, 19200)
  assert.deepEqual(measureEdges(pcm, 24000), { head: 100, tail: 200 })
  const a = { text: '“到了吗？”', role: '南', pause: 0.3, end: 8 },
    b = { role: '北', start: 9 }
  assert.equal(exportGap(a, b, 200, 100, 'natural'), 180)
  assert.equal(exportGap(a, b, 200, 100, 'compact'), 36)
  assert.equal(exportGap(a, b, 200, 100, 'relaxed'), 396)
  assert.equal(exportGap(a, b, 500, 100, 'natural'), 0)
  assert.equal(exportGap(a, null, 0, 0, 'natural'), 0)
  assert.equal(exportGap(a, b, 0, 0, 'raw'), 0)
  assert.equal(exportGap(a, b, 50, 100, 'script'), 300)
  assert.equal(exportGap({ ...a, pause: 0.13 }, b, 200, 100, 'raw'), 130)
  assert.throws(() => exportGap({ ...a, pause: -1 }, b, 0, 0, 'raw'))
})
