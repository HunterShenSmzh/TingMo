import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { mkdtemp, mkdir, stat } from 'node:fs/promises'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { fileURLToPath } from 'node:url'
import { Recordings, waveInfo } from '../shell/recordings.cjs'
import { UsageStats } from '../shell/stats.cjs'
import { createBackup } from '../shell/backup.cjs'
import { encodeWave, edit } from '../ui/pcm.mjs'

const project = fileURLToPath(new URL('../', import.meta.url))
await mkdir(join(project, 'build'), { recursive: true })
const root = await mkdtemp(join(project, 'build', 'cue-drafts-'))
const directory = join(root, 'active')
const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
const wave = (n, frames = 24000) => {
  const samples = new Float32Array(frames)
  samples[n * 100] = 0.75
  return Buffer.from(encodeWave({ sampleRate: 24000, channels: [samples] }))
}
// This fixture produces canonical mono PCM. Re-edit the actual recovered source
// samples, rather than creating a different synthetic clip of the right length.
const trim = (bytes, frames) => {
  const info = waveInfo(bytes)
  const channel = new Float32Array(info.frames)
  for (let i = 0; i < channel.length; i++) {
    const value = bytes.readInt16LE(44 + i * 2)
    channel[i] = value / (value < 0 ? 32768 : 32767)
  }
  return Buffer.from(
    encodeWave(edit({ sampleRate: info.sampleRate, channels: [channel] }, 'trim', 0, frames)),
  )
}
const absent = (path) => assert.rejects(stat(path), { code: 'ENOENT' })
const initial = { expectedSource: null, expectedRendered: null }
const expected = (draft) => ({ expectedSource: draft.source, expectedRendered: draft.rendered })
let calls = 0

async function useLibrary(path, task) {
  const jvm = spawn(
    java,
    ['-cp', join(project, 'build/studio/lib/*'), 'cn.tingmo.desktop.StudioBridge', path],
    {
      stdio: ['pipe', 'pipe', 'inherit'],
    },
  )
  const responses = createInterface({ input: jvm.stdout })[Symbol.asyncIterator]()
  let id = 0
  const request = async (method, params = {}) => {
    jvm.stdin.write(JSON.stringify({ id: ++id, method, params }) + '\n')
    const { value, done } = await responses.next()
    assert.equal(done, false)
    const data = JSON.parse(value)
    assert.equal(data.id, id)
    if (data.error) throw Error(data.error)
    return data.result
  }
  const records = new Recordings(path, request, {
    async render({ n }) {
      calls++
      return wave(n)
    },
  })
  const stats = new UsageStats(path, request, Date.now, {
    recordings: records,
    window: () => null,
    busy: () => false,
    dialog: { showMessageBox: async () => ({ response: 1 }) },
  })
  const call = (action, params = {}) => stats.call({ action, ...params })
  const fixture = async (text) => {
    const { id } = await request('importText', { title: text, text: text + '。' })
    const opened = await request('open', { book: id })
    assert.equal(opened.cues.length, 1)
    return { book: id, chapter: 1, id: opened.cues[0].id }
  }
  const render = (scope, n, op = 'play') => records.run({ ...scope, speech: { n } }, op)
  const draft = (scope, op, params = {}) => records.run({ ...scope, ...params }, op)
  try {
    await task({ request, records, call, fixture, render, draft })
  } finally {
    jvm.stdin.end()
    if (jvm.exitCode == null) await once(jvm, 'exit')
  }
}
let scope, other, a, b, c, x, saved, second, restored, noAudio
await useLibrary(directory, async ({ request, records, fixture, render, draft }) => {
  scope = await fixture('第一册')
  other = await fixture('第二册')
  a = (await render(scope, 1)).current
  second = (await render(other, 9)).current
  const trimmed = trim(await records.read(a), 12000)
  saved = (await draft(scope, 'draftSave', { ...initial, source: a, bytes: trimmed })).draft
  assert.equal(saved.stale, false)
  assert.equal((await request('recording', scope)).current, a)
  assert.equal((await request('recordingStats', {})).cues, 2)
  await assert.rejects(
    draft(scope, 'draftSave', { ...initial, source: a, bytes: wave(2) }),
    /草稿已变化/,
  )
  await assert.rejects(
    draft(scope, 'draftSave', { ...expected(saved), source: a, bytes: Buffer.alloc(44) }),
  )
  assert.deepEqual((await draft(scope, 'draftRead')).bytes, Buffer.from(trimmed))

  const choices = []
  const backup = createBackup({
    directory,
    request,
    window: () => null,
    dialog: { showOpenDialog: async () => ({ filePaths: choices.splice(0, 1) }) },
  })
  for (const audio of [true, false]) {
    choices.push(root)
    const snapshot = await backup.create({ scope: 'library', audio })
    assert.equal(snapshot.recordings, audio ? 3 : 0)
    choices.push(snapshot.path, root)
    const result = await backup.restore()
    if (audio) restored = result.path
    else noAudio = result.path
  }
  assert.equal((await request('recording', scope)).current, a)
  x = await records.store(wave(7))
})

await useLibrary(restored, async ({ request, draft, records }) => {
  const opened = await draft(scope, 'draftRead')
  assert.equal(opened.source, a)
  assert.equal(opened.rendered, saved.rendered)
  assert.deepEqual(opened.originalBytes, wave(1))
  assert.equal(waveInfo(opened.bytes).frames, 12000)
  const changed = (
    await draft(scope, 'draftSave', {
      ...expected(saved),
      source: a,
      bytes: trim(opened.bytes, 10000),
    })
  ).draft
  await assert.rejects(draft(scope, 'draftDiscard', expected(saved)), /草稿已变化/)
  assert.equal((await request('recording', scope)).current, a)
  const applied = await draft(scope, 'draftApply', expected(changed))
  assert.equal(applied.previous, a)
  assert.equal(applied.current, changed.rendered)
  assert.equal(waveInfo(applied.bytes).frames, 10000)
  assert.equal(await draft(scope, 'draftRead'), null)
  assert.equal((await request('recording', other)).current, second)
  assert.deepEqual(await records.read(a), wave(1))
})
await useLibrary(restored, async ({ request, draft, records }) => {
  const state = await request('recording', scope)
  assert.equal(state.previous, a)
  assert.equal(waveInfo(await records.read(state.current)).frames, 10000)
  assert.equal(await draft(scope, 'draftRead'), null)
})
await useLibrary(noAudio, async ({ request, draft }) => {
  assert.equal(await draft(scope, 'draftRead'), null)
  assert.equal((await request('recordingStats', {})).cues, 0)
})

await useLibrary(directory, async ({ request, records, render, draft, call }) => {
  const opened = await draft(scope, 'draftRead')
  assert.equal(opened.stale, false)
  assert.equal(opened.rendered, saved.rendered)
  b = (await render(scope, 2, 'retake')).current
  c = (await render(scope, 3, 'retake')).current
  const refs = await request('recordingStats')
  assert.equal(refs.cues, 2)
  assert.ok(refs.versions.includes(a) && refs.versions.includes(saved.rendered))
  await call('maintain', { mode: 'clean' })
  await absent(records.file(x))
  assert.deepEqual(await records.read(a), wave(1))
  assert.equal((await request('recording', scope)).current, c)
  assert.equal((await request('recording', scope)).previous, b)
})
await useLibrary(directory, async ({ request, records, draft, call }) => {
  const reopened = await draft(scope, 'draftRead')
  assert.equal(reopened.stale, true)
  assert.deepEqual(reopened.originalBytes, wave(1))
  assert.equal(waveInfo(reopened.bytes).frames, 12000)
  await assert.rejects(draft(scope, 'draftApply', expected(saved)), /已更改/)
  await assert.rejects(
    draft(scope, 'draftSave', { ...expected(saved), source: a, bytes: wave(4) }),
    /已更改/,
  )
  assert.equal((await request('recording', scope)).current, c)
  assert.equal((await request('recording', scope)).previous, b)
  assert.equal((await draft(scope, 'draftRead')).rendered, saved.rendered)
  await draft(scope, 'draftDiscard', expected(saved))
  await call('maintain', { mode: 'clean' })
  await absent(records.file(a))
  await absent(records.file(saved.rendered))
  await records.read(b)
  await records.read(c)
  assert.equal((await request('recording', other)).current, second)
})
assert.equal(calls, 4)
console.log(
  'PASS real rendered draft, backup/restore, atomic consume, restart, A/B/C/X references and stale version',
)

if (process.env.TINGMO_TEST_FFMPEG === '1') {
  let compressScope, source, draftHash, mp3
  await useLibrary(directory, async ({ request, records, fixture, render, draft, call }) => {
    compressScope = await fixture('压缩书')
    source = (await render(compressScope, 5)).current
    draftHash = (
      await draft(compressScope, 'draftSave', { ...initial, source, bytes: wave(5, 12000) })
    ).draft
    // The legacy direct swap must not delete protected source audio.
    const compressed = await records.compress(wave(5))
    assert.ok(compressed)
    const swap = await request('manageAudio', {
      action: 'swap',
      book: compressScope.book,
      old: source,
      next: compressed.version,
      count: 1,
      durationMs: 1000,
    })
    assert.equal(swap.changed, 0)
    const selection = [{ book: compressScope.book, chapter: 1 }]
    const result = await call('compressChapters', { selection, release: true })
    assert.equal(result.changed, 1)
    assert.equal(result.removed, 0)
    mp3 = (await request('recording', compressScope)).current
    assert.notEqual(mp3, source)
    assert.deepEqual(await records.read(source), wave(5))
  })
  await useLibrary(directory, async ({ request, records, draft, call }) => {
    const reopened = await draft(compressScope, 'draftRead')
    assert.equal(reopened.stale, true)
    assert.deepEqual(reopened.originalBytes, wave(5))
    assert.equal(reopened.rendered, draftHash.rendered)
    await assert.rejects(draft(compressScope, 'draftApply', expected(draftHash)), /已更改/)
    await draft(compressScope, 'draftDiscard', expected(draftHash))
    await call('maintain', { mode: 'clean' })
    await absent(records.file(source))
    await absent(records.file(draftHash.rendered))
    assert.equal((await request('recording', compressScope)).current, mp3)
    await records.read(mp3)
  })
  console.log('PASS legacy swap and chapter MP3 release retain exact draft source until discard')
}

await useLibrary(directory, async ({ request, records, fixture, render, draft, call }) => {
  const removeScope = await fixture('待删除书')
  const shared = (await render(removeScope, 9)).current
  assert.equal(shared, second)
  const result = (
    await draft(removeScope, 'draftSave', { ...initial, source: shared, bytes: wave(8, 12000) })
  ).draft
  const selection = { books: [removeScope.book], includeAudio: true }
  const inspected = await request('bookOriginals', { ...selection, action: 'inspect' })
  await request('bookOriginals', { ...selection, action: 'remove', revision: inspected.revision })
  await call('maintain', { mode: 'clean' })
  await absent(records.file(result.rendered))
  await records.read(second)
  assert.equal((await request('recording', other)).current, second)
})
console.log('PASS deleted book cascades draft references and reclaims only unshared audio')

await useLibrary(directory, async ({ request, records, fixture, render, draft, call }) => {
  const clearScope = await fixture('清空录音书')
  const source = (await render(clearScope, 6)).current
  const saved = (
    await draft(clearScope, 'draftSave', { ...initial, source, bytes: wave(6, 12000) })
  ).draft
  await call('maintain', { book: clearScope.book, mode: 'clear' })
  const storage = await request('recordingStats', { book: clearScope.book })
  assert.equal(storage.cues, 0)
  assert.deepEqual(new Set(storage.versions), new Set([source, saved.rendered]))
  const opened = await draft(clearScope, 'draftRead')
  assert.equal(opened.stale, true)
  assert.deepEqual(opened.originalBytes, wave(6))
  await draft(clearScope, 'draftDiscard', expected(saved))
  await call('maintain', { mode: 'clean' })
  await absent(records.file(source))
  await absent(records.file(saved.rendered))
})
console.log(
  'PASS clear recording state does not count a draft as a recorded cue or remove its source',
)
