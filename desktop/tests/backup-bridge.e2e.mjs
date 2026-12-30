import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { mkdtemp, readFile, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { fileURLToPath } from 'node:url'
import { createBackup } from '../shell/backup.cjs'
import { Recordings } from '../shell/recordings.cjs'
import { encodeWave } from '../ui/pcm.mjs'
import { defaultProfile } from '../ui/reader-theme.mjs'

const project = fileURLToPath(new URL('../', import.meta.url))
const root = await mkdtemp(join(project, 'build', 'backup-bridge-'))
const directory = join(root, 'active')
const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java'

async function withLibrary(path, task) {
  const jvm = spawn(
    java,
    [
      '-Dfile.encoding=UTF-8',
      '-XX:ActiveProcessorCount=2',
      '-Xmx256m',
      '-cp',
      join(project, 'build/studio/lib/*'),
      'cn.tingmo.desktop.StudioBridge',
      path,
    ],
    { windowsHide: true, stdio: ['pipe', 'pipe', 'inherit'] },
  )
  const responses = createInterface({ input: jvm.stdout })[Symbol.asyncIterator]()
  let id = 0
  try {
    await task(async (method, params = {}) => {
      jvm.stdin.write(JSON.stringify({ id: ++id, method, params }) + '\n')
      const reply = await responses.next()
      assert.equal(reply.done, false, 'StudioBridge closed unexpectedly')
      const result = JSON.parse(reply.value)
      assert.equal(result.id, id)
      assert.equal(result.error, undefined)
      return result.result
    })
  } finally {
    if (jvm.exitCode === null && jvm.signalCode === null) {
      jvm.stdin.end()
      await once(jvm, 'exit')
    }
  }
}

const copies = []
const marker = 'omit-private-fixture-value'
const firstScript = {
  role: '小船',
  mood: '疑问',
  pause: 0.8,
  checked: true,
  speech: '岸边的浪花呢？',
}
const theme = defaultProfile(3)
const delivery = {
  language: 'Chinese',
  text: '海浪卷起。',
  pauses: [{ offset: 2, ms: 200 }],
  readings: [{ word: '海浪', pinyin: 'hai3 lang4' }],
}
const filters = {
  enabled: true,
  global: [{ pattern: '白帆', replacement: '帆', flags: 1 }],
  local: [{ pattern: '浪花', replacement: '小浪花', flags: 4 }],
}
const local = {
  size: 25,
  theme: 'dark',
  speed: 1.25,
  readerStyle: { slots: { 3: theme }, common: {}, shared: true, quick: {} },
}
let book, scope, current, previous, casting, language
await withLibrary(directory, async (request) => {
  book = (
    await request('importText', {
      title: '潮水',
      text: '第一章 海\n浪花向岸边跑来。白帆驶向远处。',
    })
  ).id
  const opened = await request('open', { book })
  scope = { book, chapter: 1, id: opened.cues[0].id }
  const recordings = new Recordings(directory, request, {
    render: async (_, force) =>
      encodeWave({ sampleRate: 24000, channels: [new Float32Array(force ? 12000 : 24000)] }),
  })
  await request('updateCue', { ...scope, ...firstScript })
  previous = (
    await recordings.run({ ...scope, speech: { voice: '海风', profileId: 'voice-one' } }, 'play')
  ).current
  current = (
    await recordings.run(
      {
        ...scope,
        speech: { voice: '青石' },
        draft: { id: scope.id, ...firstScript, role: '帆船', speech: '海浪卷起。', delivery },
      },
      'retake',
    )
  ).current
  await request('saveReading', { book, chapter: 1, offset: 3 })
  await request('saveListening', { ...scope, ms: 175, version: current, history: true })
  const rules = [{ from: '行船', to: '航船' }]
  casting = {
    version: 1,
    bindings: [{ book, role: '小船', voice: '海风', profileId: 'voice-one', locked: true }],
    profiles: [{ series: '潮水', role: '小船', aliases: ['舟'], priority: '主角', voice: '海风' }],
    lexicon: { [book]: rules },
    seriesRules: [{ series: '潮水', rules }],
    global: rules,
  }
  language = { books: { [book]: { terms: rules, director: '说话慢一些' } } }
  await request('textTools', { book, chapter: 1, action: 'save', ...filters })
  await request('saveSettings', { settings: { ...local, temporaryVoice: marker, log: marker } })
  for (const [name, data] of Object.entries({
    casting: { ...casting, sessions: [marker] },
    language,
    themes: { themes: [theme] },
    listenQueue: { version: 1, books: { [book]: [1] } },
    shelf: { order: [book] },
    production: { tasks: [marker] },
    continuous: { entries: [marker] },
    folders: { paths: [marker] },
  }))
    await request('workState', { name, data })
  // Registers already downloaded chapter data with the local bridge. No network request.
  await request('sourceUpdate', {
    action: 'network',
    host: 'example.invalid',
    url: 'https://example.invalid/' + marker,
    title: '远岸',
    order: ['https://example.invalid/one/' + marker],
    entries: [{ index: 0, title: '日出', body: '太阳从海面升起。' }],
  })
  const choices = []
  const dialog = { showOpenDialog: async () => ({ filePaths: choices.splice(0, 1) }) }
  const backup = createBackup({
    directory,
    request,
    dialog,
    window: () => null,
    flushStats: async () =>
      writeFile(
        join(directory, 'usage.json'),
        JSON.stringify({ version: 1, days: { '2026-01-01': { [book]: [150, 75] } } }),
      ),
  })
  for (const options of [
    { scope: 'all', audio: true, stats: true },
    { scope: 'library', audio: false },
    { scope: 'settings', audio: false },
  ]) {
    choices.push(root)
    const saved = await backup.create(options)
    assert.equal(saved.recordings, options.audio ? 2 : 0)
    assert.equal(saved.books, options.scope === 'settings' ? 0 : 2)
    if (saved.books)
      assert.equal((await readFile(join(saved.path, 'books.sqlite'))).includes(marker), false)
    if (saved.settings)
      assert.equal((await readFile(join(saved.path, 'preferences.json'))).includes(marker), false)
    choices.push(saved.path, root)
    copies.push(await backup.restore())
  }
  // The audio-free option changes only the new snapshot.
  assert.equal((await request('recording', scope)).current, current)
  assert.equal((await request('open', { book })).listening.ms, 175)
})
for (const { path, audio, settings, books, stats } of copies) {
  await withLibrary(path, async (request) => {
    const state = await request('library')
    assert.equal(state.books.length, books)
    assert.deepEqual(state.settings, settings ? local : {})
    assert.equal((await readFile(join(path, 'library.sqlite'))).includes(marker), false)
    for (const name of ['production', 'folders', 'continuous'])
      assert.deepEqual(await request('workState', { name }), {})
    assert.deepEqual(
      await request('workState', { name: 'themes' }),
      settings ? { themes: [theme] } : {},
    )
    assert.deepEqual((await request('sourceUpdate', { action: 'subscriptions' })).books, [])
    if (!books) return
    if (stats)
      assert.deepEqual(
        JSON.parse(await readFile(join(path, 'usage.json'), 'utf8')).days['2026-01-01'][book],
        [150, 75],
      )
    assert.deepEqual(await request('workState', { name: 'casting' }), casting)
    assert.deepEqual(await request('workState', { name: 'language' }), language)
    assert.deepEqual(await request('textTools', { book, chapter: 1, action: 'list' }), filters)
    assert.deepEqual(await request('workState', { name: 'listenQueue' }), {
      version: 1,
      books: { [book]: [1] },
    })
    const restored = await request('open', { book, mode: 'listen' })
    assert.equal(restored.offset, 3)
    assert.equal(restored.listening.id, scope.id)
    assert.equal(restored.listening.ms, audio ? 175 : 0)
    assert.equal(restored.listening.version, audio ? current : null)
    assert.equal((await request('history', { book })).history[0].ms, audio ? 175 : 0)
    const cue = await request('recording', scope)
    assert.equal(cue.current, audio ? current : null)
    assert.equal(cue.previous, audio ? previous : null)
    assert.equal(cue.script.role, '帆船')
    assert.deepEqual(cue.script.delivery, delivery)
    if (audio) {
      const recordings = new Recordings(path, request)
      assert.equal((await recordings.run(scope, 'play')).current, current)
      const reverted = await recordings.run(scope, 'restore')
      assert.equal(reverted.current, previous)
      assert.deepEqual(reverted.script, { id: scope.id, ...firstScript, delivery: null })
      const restoredCue = (await request('open', { book })).cues[0]
      assert.equal(restoredCue.route.voice, '海风')
      assert.equal(restoredCue.route.profileId, 'voice-one')
      assert.equal(restoredCue.durationMs, 1000)
      assert.equal(restoredCue.previous, current)
    }
  })
}
console.log(
  'PASS SQLite snapshots, both audio revisions and scripts, privacy, casting, themes, usage and empty independent recovery',
)
