import assert from 'node:assert/strict'
import { mkdtemp, readFile, writeFile } from 'node:fs/promises'
import { spawn } from 'node:child_process'
import { createInterface } from 'node:readline'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { once } from 'node:events'
import { Recordings, waveInfo } from '../shell/recordings.cjs'
import { edit, encodeWave } from '../ui/pcm.mjs'

const project = fileURLToPath(new URL('../', import.meta.url))
const directory = await mkdtemp(join(project, 'build', 'tingmo-bridge-'))
const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
function bridge() {
  const child = spawn(
    java,
    ['-cp', join(project, 'build/studio/lib/*'), 'cn.tingmo.desktop.StudioBridge', directory],
    { stdio: ['pipe', 'pipe', 'inherit'] },
  )
  const lines = createInterface({ input: child.stdout })[Symbol.asyncIterator]()
  let id = 0
  return {
    async request(method, params) {
      const request = { id: ++id, method, params }
      child.stdin.write(JSON.stringify(request) + '\n')
      const result = await lines.next()
      assert.equal(result.done, false, 'JVM closed before replying')
      const message = JSON.parse(result.value)
      assert.equal(message.id, id)
      if (message.error) throw new Error(message.error)
      return message.result
    },
    async close() {
      if (child.exitCode !== null || child.signalCode !== null) return
      child.stdin.end()
      await once(child, 'exit')
    },
  }
}
let api = bridge(),
  calls = 0,
  fail = false
const narrator = {
  async render(_, force) {
    calls++
    if (fail) throw new Error('mock failure')
    return encodeWave({ sampleRate: 24000, channels: [new Float32Array(force ? 12000 : 24000)] })
  },
}
try {
  const scopes = []
  for (const n of [1, 2]) {
    const file = join(directory, `样书-${n}.txt`)
    await writeFile(file, `第一章 船\n风吹过。\n第${n}个路标。`)
    const { id } = await api.request('importBook', { path: file })
    const opened = await api.request('open', { book: id })
    scopes.push({ book: id, chapter: 1, id: opened.cues[0].id, speech: { voice: 'mock' } })
  }
  const [one, other] = scopes
  let studio = new Recordings(directory, api.request, narrator)
  const original = await studio.run(one, 'play')
  assert.equal((await studio.run(other, 'play')).current, original.current)
  const trimmed = encodeWave(
    edit({ sampleRate: 24000, channels: [new Float32Array(24000)] }, 'trim', 0, 12000),
  )
  const exported = join(directory, '另存的剪辑.wav')
  await writeFile(exported, trimmed)
  assert.equal(waveInfo(await readFile(exported)).frames, 12000)
  const beforeApply = await studio.run(one, 'read')
  assert.equal(beforeApply.current, original.current)
  assert.equal(waveInfo(beforeApply.bytes).frames, 24000)
  const edited = await studio.run({ ...one, version: original.current, bytes: trimmed }, 'apply')
  assert.notEqual(edited.current, original.current)
  assert.equal(edited.previous, original.current)
  await api.close()
  api = bridge()
  studio = new Recordings(directory, api.request, narrator)
  const afterApply = await studio.run(one, 'read')
  assert.equal(afterApply.current, edited.current)
  assert.equal(afterApply.previous, original.current)
  assert.equal(waveInfo(afterApply.bytes).frames, 12000)
  assert.equal(waveInfo((await studio.run(one, 'previous')).bytes).frames, 24000)
  assert.equal((await studio.run(other, 'read')).current, original.current)
  await assert.rejects(
    studio.run({ ...one, version: original.current, bytes: trimmed }, 'apply'),
    /录音已更改/,
  )
  assert.equal((await studio.run(one, 'read')).current, edited.current)
  assert.equal((await studio.run(one, 'restore')).current, original.current)
  assert.equal(waveInfo(await readFile(exported)).frames, 12000)
  assert.equal(waveInfo((await studio.run(one, 'read')).bytes).frames, 24000)
  console.log(
    'PASS exported WAV is independent; Apply survives real SQLite reopen with previous recording',
  )
  fail = true
  await assert.rejects(studio.run(one, 'retake'), /mock failure/)
  fail = false
  assert.equal((await studio.run(one, 'play')).current, original.current)
  const changed = await studio.run(one, 'retake')
  assert.equal(changed.previous, original.current)
  assert.equal(waveInfo(changed.bytes).frames, 12000)
  const tasks = [
    {
      book: one.book,
      first: 1,
      last: 1,
      chapter: 1,
      spent: 200000,
      pendingSpeech: [
        { chapter: 1, cues: [{ id: one.id, prior: changed.current }], host: 'voice.invalid' },
      ],
    },
    { book: other.book, first: 1, last: 1, chapter: 1 },
  ]
  await api.request('workState', { name: 'production', data: { tasks } })
  await api.close()
  api = bridge()
  assert.deepEqual(await api.request('workState', { name: 'production' }), { tasks })
  studio = new Recordings(directory, api.request, narrator)
  assert.equal((await studio.run(one, 'play')).current, changed.current)
  assert.equal((await studio.run(other, 'play')).current, original.current)
  assert.equal(waveInfo((await studio.run(one, 'restore')).bytes).frames, 24000)
  assert.equal(calls, 4)
  console.log(
    'PASS real StudioBridge/SQLite recording scope, failure, restart, queue state, restore and frame count',
  )
} finally {
  await api.close()
}
