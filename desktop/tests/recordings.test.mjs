import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtemp, readFile, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { Recordings, waveInfo } from '../shell/recordings.cjs'
import { encodeWave } from '../ui/pcm.mjs'

const wav = (frames, level = 0) =>
  encodeWave({ sampleRate: 24000, channels: [new Float32Array(frames).fill(level)] })
const cue = (book = 1, id = 1) => ({ book, chapter: 1, id, speech: { voice: 'test' } })

test('recording bytes stay immutable, shared source is isolated per cue, explicit retake and restore survive reopening', async (t) => {
  const root = await mkdtemp(join(tmpdir(), 'tingmo-recordings-'))
  t.after(() => rm(root, { recursive: true, force: true }))
  const records = new Map()
  let calls = 0,
    fail = false,
    rejectWrite = false
  const request = async (type, p) => {
    const key = `${p.book}/${p.chapter}/${p.id}`
    const before = records.get(key) || { current: null, previous: null }
    if (type === 'recording') return before
    assert.equal(type, 'setRecording')
    assert.equal(p.expected, before.current)
    if (rejectWrite) throw new Error('db write failed')
    const state =
      p.version === before.current ? before : { current: p.version, previous: before.current }
    records.set(key, state)
    return state
  }
  const narrator = {
    async render(_, force) {
      calls++
      if (fail) throw new Error('synthesis failed')
      return force ? wav(12000, 0.1) : wav(24000)
    },
  }
  let service = new Recordings(root, request, narrator)
  const [first, duplicate] = await Promise.all([
    service.run(cue(), 'play'),
    service.run(cue(), 'play'),
  ])
  assert.equal(first.current, duplicate.current)
  assert.equal(calls, 1)
  const other = await service.run(cue(2), 'play')
  assert.equal(other.current, first.current)
  fail = true
  await assert.rejects(service.run(cue(), 'retake'), /synthesis failed/)
  assert.equal((await service.run(cue(), 'play')).current, first.current)
  fail = false
  rejectWrite = true
  await assert.rejects(service.run(cue(), 'retake'), /db write failed/)
  rejectWrite = false
  assert.equal((await service.run(cue(), 'play')).current, first.current)
  const next = await service.run(cue(), 'retake')
  assert.notEqual(next.current, first.current)
  assert.equal(next.previous, first.current)
  assert.equal(waveInfo(next.bytes).frames, 12000)
  assert.equal(waveInfo(await readFile(service.file(first.current))).frames, 24000)
  service = new Recordings(root, request, narrator)
  const reopened = await service.run(cue(), 'play')
  assert.equal(reopened.current, next.current)
  assert.equal((await service.run(cue(2), 'play')).current, other.current)
  const restored = await service.run(cue(), 'restore')
  assert.equal(restored.current, first.current)
  assert.equal(restored.previous, next.current)
  assert.equal(waveInfo(restored.bytes).frames, 24000)
  assert.equal(calls, 5)
})

test('rejects invalid or truncated recording before activation', async (t) => {
  const root = await mkdtemp(join(tmpdir(), 'tingmo-invalid-'))
  t.after(() => rm(root, { recursive: true, force: true }))
  const service = new Recordings(
    root,
    async (type) => {
      assert.equal(type, 'recording')
      return { current: null, previous: null }
    },
    { render: async () => wav(24000).subarray(0, 400) },
  )
  await assert.rejects(service.run(cue(), 'play'), /PCM WAV/)
  await assert.rejects(service.run(cue(), 'restore'), /上一版/)
  assert.throws(() => service.file('../outside'), /版本无效/)
})

test('local narrator cache is reused and a forced failure never replaces it', async (t) => {
  const { Narrator } = await import('../shell/narrator.cjs')
  const root = await mkdtemp(join(tmpdir(), 'tingmo-narrator-'))
  t.after(() => rm(root, { recursive: true, force: true }))
  const narrator = new Narrator(root)
  narrator.voices = async () => ['test']
  let calls = 0,
    fail = false
  narrator.request = async () => {
    calls++
    if (fail) throw new Error('failed retake')
    return { data: Buffer.from(wav(calls === 1 ? 24000 : 12000)).toString('base64') }
  }
  const params = { voice: 'test', text: '自写测试。', rate: 0, volume: 100 }
  assert.equal(waveInfo(await narrator.render(params)).frames, 24000)
  assert.equal(waveInfo(await narrator.render(params)).frames, 24000)
  fail = true
  await assert.rejects(narrator.render(params, true), /failed retake/)
  assert.equal(waveInfo(await narrator.render(params)).frames, 24000)
  fail = false
  assert.equal(waveInfo(await narrator.render(params, true)).frames, 12000)
  assert.equal(waveInfo(await narrator.render(params)).frames, 12000)
  assert.equal(calls, 3)
})
