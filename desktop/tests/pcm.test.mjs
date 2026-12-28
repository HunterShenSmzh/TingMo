import { test } from 'node:test'
import assert from 'node:assert/strict'
import { edit, encodeWave, peaks, stamp } from '../ui/pcm.mjs'

const audio = {
  sampleRate: 24000,
  channels: [Float32Array.of(-1, 0.25, 0.5, 1), Float32Array.of(0.5, 0.25, 0, -1)],
}
const samples = (op, start = 1, end = 3, gain = 0) =>
  edit(audio, op, start, end, gain).channels.map((a) => Array.from(a))
test('stereo edits preserve sample correspondence and source', () => {
  assert.deepEqual(samples('cut'), [
    [-1, 1],
    [0.5, -1],
  ])
  assert.deepEqual(samples('trim'), [
    [0.25, 0.5],
    [0.25, 0],
  ])
  assert.deepEqual(samples('silent'), [
    [-1, 0, 0, 1],
    [0.5, 0, 0, -1],
  ])
  assert.deepEqual([...audio.channels[0]], [-1, 0.25, 0.5, 1])
  assert.throws(() => edit(audio, 'cut', 0, 4))
  assert.throws(() => edit(audio, 'trim', 2, 2))
  assert.throws(() => edit(audio, 'silent', -1, 2))
})
test('fades, headroom, gain clipping and silence', () => {
  assert.deepEqual(samples('in')[0], [-1, 0, 0.5, 1])
  assert.deepEqual(samples('out')[0], [-1, 0.25, 0, 1])
  assert.equal(samples('gain', 1, 3, 12)[0][2], 1)
  assert.ok(Math.abs(samples('normalize')[0][2] - 0.98) < 0.00001)
  assert.throws(() => edit(edit(audio, 'silent', 0, 4), 'normalize', 0, 4))
})
test('PCM16 header, little-endian interleaving and duration', () => {
  const wave = Buffer.from(encodeWave(audio))
  assert.equal(wave.length, 60)
  assert.equal(wave.readUInt32LE(4), 52)
  assert.equal(wave.readUInt32LE(24), 24000)
  assert.equal(wave.readUInt16LE(22), 2)
  assert.equal(wave.readUInt32LE(40), 16)
  assert.equal(wave.readInt16LE(44), -32768)
  assert.equal(wave.readInt16LE(46), 16384)
  assert.equal(wave.readInt16LE(56), 32767)
  assert.deepEqual([...peaks(audio.channels[0], 2)], [1, 1])
  assert.equal(stamp(59.9997, true), '01:00.000')
})
