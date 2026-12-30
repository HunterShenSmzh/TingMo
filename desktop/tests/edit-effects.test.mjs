import test from 'node:test'
import assert from 'node:assert/strict'
import { stretch, spliceSound } from '../ui/effects.mjs'
const mono = (samples) => ({ sampleRate: 24000, channels: [Float32Array.from(samples)] })
test('time stretch retains frequency and unselected frames, including stereo alignment', () => {
  const wave = Float32Array.from({ length: 30000 }, (_, i) =>
    Math.sin((2 * Math.PI * 240 * i) / 24000),
  )
  const pcm = { sampleRate: 24000, channels: [wave, wave.map((v) => -v)] }
  for (const speed of [0.75, 0.9, 1.25, 1.5, 2]) {
    const {
      channels: [a, b],
    } = stretch(pcm, 3000, 27000, speed)
    const count = Math.round(24000 / speed)
    assert.equal(a.length, 6000 + count)
    assert.deepEqual(a.subarray(0, 3000), wave.subarray(0, 3000))
    assert.deepEqual(a.subarray(-3000), wave.subarray(-3000))
    let crossings = 0
    for (let i = 3000; i < 3000 + count; i++) {
      if (a[i - 1] <= 0 && a[i] > 0) crossings++
      assert.ok(Math.abs(a[i] + b[i]) < 1e-6)
    }
    assert.ok(Math.abs((crossings * 24000) / count - 240) < 5)
  }
  assert.throws(() => stretch(pcm, 0, 0, 2), /选/)
})
test('sound insertion shifts later speech, overlay retains timing and reports clipping', () => {
  const pcm = mono([0.5, 0.25, -0.5])
  const fx = mono([1, -1])
  const insert = spliceSound(pcm, fx, 1)
  assert.deepEqual([...insert.channels[0]], [0.5, 1, -1, 0.25, -0.5])
  const overlay = spliceSound(pcm, fx, 1, true)
  assert.deepEqual([...overlay.channels[0]], [0.5, 1, -1])
  assert.ok(overlay.clipped)
  assert.deepEqual([...pcm.channels[0]], [0.5, 0.25, -0.5])
  assert.throws(() => spliceSound(pcm, fx, -1))
})
