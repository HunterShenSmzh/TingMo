import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdir, mkdtemp, readFile, writeFile, unlink, rmdir } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'
import { Recordings, waveInfo } from '../shell/recordings.cjs'
import { encodeWave } from '../ui/pcm.mjs'

const build = fileURLToPath(new URL('../build/', import.meta.url))
await mkdir(build, { recursive: true })

const wav = (frames, level = 0) =>
  encodeWave({ sampleRate: 24000, channels: [new Float32Array(frames).fill(level)] })
const cue = (book = 1, id = 1) => ({ book, chapter: 1, id, speech: { voice: 'test' } })

test('failed compression keeps the paid synthesis and returns a warning without retrying', async () => {
  const root = await mkdtemp(join(build, 'tingmo-compression-'))
  let attempts = 0
  const db = async (op, params) =>
    op === 'recording' ? { current: null } : { current: params.version }
  const service = new Recordings(root, db, {
    render: async () => {
      attempts++
      return wav(12000)
    },
  })
  service.compress = async () => {
    throw new Error('no encoder')
  }
  const { current, fallback } = await service.run({ ...cue(), mp3: true }, 'play')
  assert.equal(fallback, true)
  assert.equal(attempts, 1)
  assert.equal(waveInfo(await service.read(current)).frames, 12000)
})

test(
  'compressed cue and applied WAV retain their own versions and restore after restart',
  { skip: process.env.TINGMO_TEST_FFMPEG !== '1' },
  async () => {
    const root = await mkdtemp(join(build, 'tingmo-mixed-'))
    let record = { current: null, previous: null }
    const request = async (op, params) => {
      if (op === 'recording') return record
      assert.equal(params.expected, record.current)
      record = { current: params.version, previous: record.current }
      return record
    }
    const service = new Recordings(root, request, { render: async () => wav(24000, 0.1) })
    const result = await service.run({ ...cue(), mp3: true }, 'play')
    assert.equal(result.fallback, false)
    assert.equal((await service.stored(result.current)).format, 'mp3')
    const edit = await service.run({ ...cue(), version: result.current, bytes: wav(3000) }, 'apply')
    assert.equal((await service.stored(edit.current)).format, 'wav')
    const reopened = new Recordings(root, request)
    const restored = await reopened.run(cue(), 'restore')
    assert.equal(restored.current, result.current)
    assert.equal(restored.previous, edit.current)
    assert.deepEqual(restored.bytes, result.bytes)
    const damaged = (await service.stored(result.current)).bytes
    damaged[300] ^= 1
    await writeFile(service.file(result.current, 'mp3'), damaged)
    await assert.rejects(reopened.read(result.current), /损坏/)
  },
)

test('recording bytes stay immutable, shared source is isolated per cue, explicit retake and restore survive reopening', async () => {
  const root = await mkdtemp(join(build, 'tingmo-recordings-'))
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

test('rejects invalid or truncated recording before activation', async () => {
  const root = await mkdtemp(join(build, 'tingmo-invalid-'))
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

test('same-content repair, in-book edits, stale writes and context preview', async () => {
  const root = await mkdtemp(join(build, 'tingmo-edit-'))
  const saved = new Map(),
    paths = new Set()
  const service = new Recordings(
    root,
    async (op, p) => {
      const before = saved.get(p.id) || { current: null, previous: null }
      if (op === 'recording') return before
      assert.equal(p.expected, before.current)
      assert.equal(typeof p.durationMs, 'number')
      paths.add(service.file(p.version))
      if (p.version === before.current) return before
      const next = { current: p.version, previous: before.current, durationMs: p.durationMs }
      saved.set(p.id, next)
      return next
    },
    { render: async () => wav(2400) },
  )
  try {
    assert.equal(await service.run(cue(), 'read'), null)
    const first = await service.run(cue(), 'play')
    await service.run(cue(1, 2), 'play')
    const bad = Buffer.from(first.bytes)
    bad[80] ^= 1
    await writeFile(service.file(first.current), bad)
    await assert.rejects(service.run(cue(), 'play'), /损坏/)
    const fixed = await service.run(cue(), 'retake')
    assert.equal(fixed.current, first.current)
    assert.equal(fixed.previous, null)
    assert.deepEqual((await service.run(cue(1, 2), 'read')).bytes, Buffer.from(first.bytes))
    const payload = { ...cue(), version: first.current, bytes: wav(1200) }
    const edited = await service.run(payload, 'apply')
    assert.equal(edited.durationMs, 50)
    assert.equal(edited.previous, first.current)
    await assert.rejects(service.run(payload, 'apply'), /已更改/)
    assert.equal((await service.run(cue(1, 2), 'read')).current, first.current)
    assert.equal((await service.run(cue(), 'restore')).durationMs, 100)
  } finally {
    for (const path of paths) await unlink(path)
    if (paths.size) await rmdir(service.directory)
    await rmdir(root)
  }
})

test('local narrator cache is reused and a forced failure never replaces it', async () => {
  const { Narrator } = await import('../shell/narrator.cjs')
  const root = await mkdtemp(join(build, 'tingmo-narrator-'))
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
