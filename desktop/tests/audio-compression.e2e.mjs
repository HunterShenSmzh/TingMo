import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { mkdtemp, readFile, stat, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { fileURLToPath } from 'node:url'
import { Recordings } from '../shell/recordings.cjs'
import { UsageStats } from '../shell/stats.cjs'
import { encodeWave } from '../ui/pcm.mjs'
import { compressionRows } from '../ui/stats-compression.mjs'

// Synthetic PCM and books in a fresh test library. No installed voice or user data.
const project = fileURLToPath(new URL('../', import.meta.url))
const directory = await mkdtemp(join(project, 'build', 'chapter-compression-'))
const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
const silent = (n) => {
  const samples = new Float32Array(24000)
  samples[100 * n] = 0.85
  return Buffer.from(encodeWave({ sampleRate: 24000, channels: [samples] }))
}
const alerts = []
let approve = 1,
  encodes = 0
async function useLibrary(task) {
  const process = spawn(
    java,
    [
      '-XX:ActiveProcessorCount=2',
      '-Xmx256m',
      '-cp',
      join(project, 'build/studio/lib/*'),
      'cn.tingmo.desktop.StudioBridge',
      directory,
    ],
    { windowsHide: true, stdio: ['pipe', 'pipe', 'inherit'] },
  )
  const reader = createInterface({ input: process.stdout })[Symbol.asyncIterator]()
  let serial = 0
  const request = async (method, params = {}) => {
    const id = ++serial
    process.stdin.write(JSON.stringify({ method, params, id }) + '\n')
    const { value } = await reader.next()
    const response = JSON.parse(value)
    assert.equal(response.id, id)
    if (response.error) throw Error(response.error)
    return response.result
  }
  const records = new Recordings(directory, request, { render: async ({ n }) => silent(n) })
  const encode = records.compress.bind(records)
  records.compress = async (bytes) => {
    encodes++
    return encode(bytes)
  }
  const stats = new UsageStats(directory, request, Date.now, {
    recordings: records,
    window: () => null,
    busy: () => false,
    dialog: {
      showMessageBox: async (_, options) => {
        assert.equal(options.defaultId, 0)
        alerts.push(options)
        return { response: approve }
      },
    },
  })
  const call = (action, params = {}) => stats.call({ action, ...params })
  const render = (scope, n, mp3 = false, mode = 'play') =>
    stats.produce({ ...scope, speech: { n, voice: '溪水' }, mp3 }, (p) => records.run(p, mode))
  try {
    await task({ request, records, stats, call, render })
  } finally {
    process.stdin.end()
    if (process.exitCode == null) await once(process, 'exit')
  }
}
const absent = (path) => assert.rejects(stat(path), { code: 'ENOENT' })
const ids = []
let scope, other, source, next, old, second, copy
if (process.env.TINGMO_TEST_FFMPEG === '1') {
  await useLibrary(async ({ request, records, call, render }) => {
    for (const title of ['潮汐', '清晨', '飞鸟']) {
      const { id } = await request('importText', {
        title,
        text: '第一章 ' + title + '\n光落在窗前。\n风吹过草地。',
      })
      const opened = await request('open', { book: id })
      assert.equal(opened.cues.length, 2)
      ids.push({ book: id, chapter: 1 })
    }
    scope = ids[0]
    other = ids[1]
    const line = { ...scope, id: 1 }
    old = (await render(line, 4)).current
    source = (await render(line, 1, false, 'retake')).current
    await render({ ...other, id: 1 }, 1)
    assert.equal((await call('compressionPlan')).chapters.length, 0)
    second = (await render({ ...scope, id: 2 }, 2)).current
    await request('saveListening', { ...line, ms: 280, offset: 0, version: source, history: true })
    const input = { ...scope, selection: [scope] }
    const { chapters } = await call('compressionPlan')
    assert.equal(chapters.length, 1)
    assert.equal(compressionRows(chapters, null)[0].count, 2)
    approve = 0
    assert.ok((await call('compressChapters', input)).cancelled)
    assert.equal(encodes, 0)
    approve = 1
    const first = await call('compressChapters', input)
    assert.equal(first.changed, 0)
    assert.equal(first.written, 2)
    assert.match(alerts.at(-1).buttons[1], /保留原音/)
    assert.equal((await request('recording', line)).current, source)
    const info = await call('storage', { book: scope.book })
    assert.ok(info.copyBytes > 0)
    assert.equal(await call('maintenanceStatus'), null)
    assert.equal((await call('maintain', { mode: 'clean' })).removed, 0)
    const copies = (await request('manageAudio', { action: 'compression', operation: 'copies' }))
      .copies
    copy = copies.find(([wav]) => wav === source)[1]
    const path = records.file(copy, 'mp3')
    const backup = await request('snapshot', { path: join(directory, 'books.sqlite'), audio: true })
    assert.ok(
      backup.versions.includes(source) &&
        backup.versions.includes(old) &&
        !backup.versions.includes(copy),
    )
    const saved = await readFile(path)
    const damaged = Buffer.from(saved)
    damaged[damaged.length - 1] ^= 1
    await writeFile(path, damaged)
    await assert.rejects(call('compressChapters', { ...input, release: true }), /校验/)
    assert.equal((await request('recording', line)).current, source)
    assert.equal((await request('recording', { ...scope, id: 2 })).current, second)
    await writeFile(path, saved)
    await call('playbackChapter', scope)
    const deferred = await call('compressChapters', { ...input, release: true })
    assert.equal(deferred.deferred, 1)
    assert.equal(deferred.reused, 2)
    assert.equal(encodes, 2)
    assert.equal((await call('compressionSync', { enabled: false })).changed.length, 0)
    assert.equal((await request('recording', line)).current, source)
    await records.read(second)
  })
  await useLibrary(async ({ request, records, call, render, stats }) => {
    const resumed = await call('compressionSync', { enabled: false })
    assert.deepEqual(resumed.changed, [scope])
    assert.equal(encodes, 2)
    const state = await request('open', scope)
    assert.equal(state.cues[0].current, copy)
    assert.equal(state.cues[0].previous, old)
    assert.equal(state.cues[0].route.voice, '溪水')
    assert.equal(state.listening.ms, 280)
    assert.equal(state.listening.version, copy)
    await records.read(old)
    await records.read(source)
    await absent(records.file(second))
    assert.equal((await request('recording', { ...other, id: 1 })).current, source)
    await call('playbackChapter', other)
    next = await render({ ...other, id: 2 }, 3, true)
    assert.ok(stats.compression.background)
    await stats.compression.background
    assert.ok(!next.fallback)
    assert.equal(encodes, 3)
    assert.equal((await request('recording', { ...other, id: 2 })).current, next.current)
    await records.read(next.current)
  })
  await useLibrary(async ({ request, records, call, render, stats }) => {
    assert.deepEqual((await call('compressionSync', { enabled: true })).changed, [other])
    assert.equal(encodes, 3)
    await absent(records.file(source))
    await absent(records.file(next.current))
    assert.equal((await request('recording', { ...other, id: 1 })).current, copy)
    const third = ids[2]
    await call('playbackChapter', third)
    const a = await render({ ...third, id: 1 }, 7, true)
    assert.equal(encodes, 3)
    const b = await render({ ...third, id: 2 }, 8, true)
    await stats.compression.background
    assert.equal(encodes, 5)
    await call('compressionSync', { enabled: false })
    await call('playbackChapter')
    assert.deepEqual((await call('compressionSync', { enabled: true })).changed, [])
    await records.read(a.current)
    await records.read(b.current)
    const clearing = await call('maintain', { mode: 'clear', book: third.book })
    assert.equal(clearing.removed, 4)
    await records.read(copy)
  })
  console.log(
    'PASS chapter MP3 copy, persisted verification, no duplicate encoding, scoped cleanup, deferred playback, restore and cancellation',
  )
} else console.log('SKIP chapter MP3 test without TINGMO_TEST_FFMPEG')
