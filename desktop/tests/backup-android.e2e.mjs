import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createHash, randomUUID } from 'node:crypto'
import { mkdir, mkdtemp, readFile, readdir, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { crc32, deflateRawSync, deflateSync } from 'node:zlib'
import { createBackup } from '../shell/backup.cjs'
import { Recordings, waveInfo } from '../shell/recordings.cjs'
import { encodeMp3, encodedFrames, validateStoredMp3 } from '../shell/recording-codec.cjs'
import { encodeWave } from '../ui/pcm.mjs'
import { defaultProfile } from '../ui/reader-theme.mjs'

// All inputs are made here. No Android device, network account or user library.
const project = fileURLToPath(new URL('../', import.meta.url))
const root = await mkdtemp(join(project, 'build', 'android-bridge-'))
const directory = join(root, 'untouched')
await mkdir(directory)
await writeFile(join(directory, 'library.sqlite'), 'active')
const choices = []
const backup = createBackup({
  directory,
  request: async (method, params) => {
    assert.equal(method, 'applyBackupSettings')
    return bridge(join(root, 'settings-helper'), [[method, params]])[0]
  },
  dialog: { showOpenDialog: async () => ({ filePaths: choices.splice(0, 1) }) },
  window: () => null,
})
const integer = (n, length = 4) => {
  const b = Buffer.alloc(length)
  if (length === 8) b.writeBigInt64BE(BigInt(n))
  else b.writeUIntBE(n, 0, length)
  return b
}
const digest = (raw) => createHash('sha256').update(raw).digest('hex')
const wav = Buffer.from(
  encodeWave({ sampleRate: 48000, channels: [new Float32Array(24000).fill(0.02)] }),
)
const audio = { a: wav }
if (process.env.TINGMO_TEST_FFMPEG === '1') {
  const encoded = await encodeMp3(wav)
  // Android stores raw, independently seekable MPEG-1 layer III frames.
  audio.b = encoded.subarray(10 + encoded[9])
}
const chunk = (name, data) => {
  const wire = Buffer.concat([Buffer.from(name), data])
  return Buffer.concat([integer(data.length), wire, integer(crc32(wire))])
}
const picture = Buffer.concat([
  Buffer.from('89504e470d0a1a0a', 'hex'),
  chunk('IHDR', Buffer.concat([integer(1), integer(1), Buffer.from([8, 2, 0, 0, 0])])),
  chunk('IDAT', deflateSync(Buffer.from([0, 55, 132, 140]))),
  chunk('IEND', Buffer.alloc(0)),
])
const key = digest(picture)
const excluded = 'unmigrated-synthetic-value'

// Android writes Java DataOutputStream UTF names followed by typed, bounded rows.
function tables(schema) {
  const b = []
  const utf = (value) => b.push(integer(value.length, 2), Buffer.from(value))
  function table(name, rows = [{ dummy: 0 }], empty = false) {
    const keys = Object.keys(rows[0])
    utf(name)
    b.push(integer(keys.length))
    for (const key of keys) {
      utf(key)
      utf(
        ['minimum', 'maximum'].includes(key)
          ? 'REAL'
          : typeof rows[0][key] === 'number'
            ? 'INTEGER'
            : 'TEXT',
      )
    }
    if (!empty)
      for (const row of rows) {
        b.push(Buffer.of(1))
        for (const key of keys) {
          const v = row[key]
          if (['minimum', 'maximum'].includes(key)) {
            const bytes = Buffer.alloc(8)
            bytes.writeDoubleBE(v)
            b.push(bytes)
          } else if (typeof v === 'number') b.push(integer(v, 8))
          else {
            const text = Buffer.from(v)
            b.push(integer(text.length), text)
          }
        }
      }
    b.push(Buffer.of(0))
  }
  table('books', [
    {
      id: 8,
      name: '天光',
      author: '云',
      format: 'EPUB',
      identity: 'source',
      recent: 100,
      chapter: 103,
      line: 2,
      offset: 120,
    },
  ])
  table('chapters', [
    {
      id: 101,
      book: 8,
      num: 1,
      title: '一',
      body: '🌤雨后。',
      ...(schema >= 15 ? { marked: 0, total: 0 } : {}),
    },
    { id: 103, book: 8, num: 2, title: '二', body: '高云。海风。', marked: 2, total: 2 },
    { id: 115, book: 8, num: 3, title: '三', body: '最初。未分析的尾声。', marked: 1, total: 2 },
  ])
  const role = {
    name: '船长',
    gender: 'female',
    age: 'adult',
    style: '清澈',
    aliases: '["阿澜"]',
    voice: 'voice_8',
    locked: 1,
    priority: 1,
    brief: '掌舵',
  }
  table('roles', [{ book: 8, ...role, leadRole: 1, breeze: excluded }])
  const a = {
    ch: 103,
    num: 1,
    source: '高云。',
    role: '船长',
    mood: 1,
    pause: 4,
    lang: 'zh',
    clip: 'a'.repeat(64),
    duration: 500,
    size: wav.length,
    speech: '云很高。',
  }
  table('lines', [
    a,
    {
      ...a,
      num: 2,
      source: '海风。',
      speech: '',
      clip: audio.b ? 'b'.repeat(64) : a.clip,
      size: audio.b?.length || wav.length,
    },
    { ...a, ch: 115, source: '最初。', speech: '', clip: '', size: 0 },
  ])
  if (schema >= 17) table('cue_flags', [{ ch: 103, num: 2, created: 110 }])
  table('reading', [{ book: 8, ch: 101, anchor: 2, opened: 85 }])
  table('bookmarks', [{ id: 1, ch: 101, anchor: 2, quote: '雨后。', note: '彩虹。' }])
  table('cue_meta', [
    { ch: 103, num: 1, start_at: 0, hints: JSON.stringify({ rate: 95, p: [[1, 3]] }) },
    {
      ch: 103,
      num: 2,
      start_at: 3,
      hints: JSON.stringify({ rate: 105, p: [[1, 3]], d: [['海风', 'hai3 feng1']] }),
    },
  ])
  if (schema >= 15)
    table('chapter_notes', [
      { ch: 103, summary: '雨后，船长出海。', plan: excluded },
      { ch: 115, summary: excluded, plan: excluded },
    ])
  else table('chapter_notes')
  table('ledger', [
    {
      book: 8,
      day: '2026-01-01',
      kind: 'LLM',
      provider: 'DeepSeek',
      model: 'test',
      unit: 'Token',
      quantity: 11,
      minimum: 0.15,
      maximum: 0.2,
      hit: 3,
      miss: 2,
      output: 6,
      ...(schema >= 23 ? { origin: 'OLD', band: 'OFF_PEAK' } : {}),
    },
  ])
  table('shelf_groups', [
    { id: 1, name: '海上' },
    { id: 2, name: '晨读' },
    { id: 3, name: '空组' },
  ])
  table('shelf_members', [
    { book: 8, grp: 2 },
    { book: 8, grp: 1 },
  ])
  table('shelf_details', [
    { book: 8, pinned: 1, ...(schema >= 23 ? { description: '晴空与潮水。' } : {}) },
  ])
  table('book_art', [{ book: 8, cover: key }])
  table('chapter_art', [
    { ch: 101, seq: 0, anchor: 0, width: 0, kind: 'image', target: key, label: '晴天', plate: 0 },
    { ch: 101, seq: 1, anchor: 2, width: 1, kind: 'note', target: '注释', label: '注', plate: 0 },
  ])
  table('text_sources', [{ book: 8, part: 0, raw: '' }], true)
  table('text_rules', [{ id: 1, book: 8, pattern: '高云', replacement: '浮云', flags: 1 }])
  table('production_solo', [
    { ch: 103, plain: 1, voice: excluded },
    { ch: 115, plain: 0, voice: excluded },
  ])
  table('playlist', [{ ch: 103, ord: 0 }])
  table('journal_day', [{ book: 8, day: '2026-01-01', reading: 1300, listening: 5000 }])
  table('source_books', [{ book: 8, host: 'books.example', link: 'https://books.example/sky' }])
  table('source_entries', [
    { ch: 101, link: 'https://books.example/sky/1' },
    { ch: 103, link: 'https://books.example/sky/2' },
    { ch: 115, link: 'https://books.example/sky/3' + (schema === 12 ? '?token=' + excluded : '') },
  ])
  if (schema >= 15) {
    table('dub_books', [{ book: 8, mode: '|French' }])
    table('dub_chapters', [
      { ch: 103, mode: '|English' },
      { ch: 115, mode: '|Japanese' },
    ])
    table('dub_lines', [
      { ch: 103, num: 1, target: 'English', words: 'Clouds.', fingerprint: excluded },
      { ch: 103, num: 2, target: 'French', words: 'Le vent.', fingerprint: excluded },
      { ch: 115, num: 1, target: 'Japanese', words: '最初に。', fingerprint: excluded },
    ])
  }
  if (schema >= 18) {
    table('series', [{ id: 5, title: '日记', dict: '银行=yin2 hang2' }])
    table('series_books', [{ book: 8, sid: 5, ord: 1 }])
    table('series_people', [
      { sid: 5, ...role, lead: 1, traits: '水手', relations: '船员', habits: '慢声' },
    ])
    table('series_local', [{ book: 8, name: '船长' }], true)
    table('volume_dict', [{ book: 8, dict: '行船=xing2 chuan2' }])
  }
  if (schema >= 19) for (const name of ['proofs', 'render_keys']) table(name)
  if (schema >= 20)
    table('voice_labels', [
      { owner: excluded, id: 'voice_8', label: '海风', hidden: 1 },
      { owner: excluded, id: 'sk-secret', label: excluded, hidden: 0 },
    ])
  if (schema >= 21) {
    table('chapter_extras')
    table('book_unfiltered', [{ book: 8 }])
    table('series_unfiltered', [{ sid: 5 }])
    table('shelf_detached', [{ book: 8 }])
  }
  if (schema >= 23) for (const name of ['role_readers', 'role_origins']) table(name)
  return Buffer.concat(b)
}

function archive(entries) {
  const files = [],
    records = []
  let pos = 0
  for (const [name, v] of entries) {
    const label = Buffer.from(name)
    const raw = Buffer.isBuffer(v) ? v : Buffer.from(JSON.stringify(v))
    const compressed = deflateRawSync(raw)
    const h = Buffer.alloc(30)
    h.writeUInt32LE(0x04034b50)
    h.writeUInt16LE(20, 4)
    h.writeUInt16LE(8, 8)
    h.writeUInt32LE(crc32(raw), 14)
    h.writeUInt32LE(compressed.length, 18)
    h.writeUInt32LE(raw.length, 22)
    h.writeUInt16LE(label.length, 26)
    files.push(h, label, compressed)
    const c = Buffer.alloc(46)
    c.writeUInt32LE(0x02014b50)
    c.writeUInt16LE(20, 4)
    h.copy(c, 6, 4)
    c.writeUInt32LE(pos, 42)
    records.push(c, label)
    pos += h.length + label.length + compressed.length
  }
  const end = Buffer.alloc(22)
  end.writeUInt32LE(0x06054b50)
  end.writeUInt16LE(entries.length, 8)
  end.writeUInt16LE(entries.length, 10)
  end.writeUInt32LE(Buffer.concat(records).length, 12)
  end.writeUInt32LE(pos, 16)
  return Buffer.concat([...files, ...records, end])
}
async function fixture(schema, mutate = () => {}) {
  const id = randomUUID()
  const files = [
    [
      'manifest.json',
      {
        id,
        schema,
        format: 'tingmo/1',
        created: 100,
        books: 1,
        settings: true,
        keys: true,
        library: true,
        audio: true,
        font: true,
        paper: true,
      },
    ],
    [
      'preferences.json',
      {
        options: {
          dict: '重庆=chong2 qing4',
          freeDialogue: true,
          key: excluded,
          model: 'deepseek-v4-flash',
          parallelism: 4,
          streaming: false,
          mergeShortV2: true,
          prices: JSON.stringify({
            speech: 0.4,
            design: 0.6,
            flash: {
              peak: { input: 2.5, cached: 0.05, output: 10 },
              off: { input: 1.25, cached: 0.02, output: 5, [excluded]: excluded },
            },
            [excluded]: excluded,
          }),
        },
        listen: {
          minimumGap: 320,
          speed: 1.25,
          expression: true,
          skipLongSilence: true,
          backSeconds: 10,
          forwardSeconds: 30,
          playerTheme: 2,
        },
        'shelf-ui': { grid: true, sort: 2, desc: false, columns: 4 },
        'reading-v1': {
          shared: true,
          size: 24,
          day: 2,
          night: 6,
          appearanceMode: 1,
          turn: 3,
          tap: true,
          zone2: 6,
          autoTime: 19,
          speakerMode: 1,
          spread: true,
          continuous: true,
          'ink.0': -16777216,
          'paper.0': -1,
          font: 4,
          'image.2': true,
          fontPath: excluded,
        },
        'reader-themes': {
          profiles: JSON.stringify({ format: 'tingmo-reader/1', themes: [defaultProfile(2)] }),
        },
        services: { credential: excluded },
        excluded,
      },
    ],
    ['tables.bin', tables(schema)],
    ['reading-font', Buffer.from('OTTO' + excluded)],
    ['reading-background', picture],
    ['art/' + key, picture],
    ...Object.entries(audio).map(([id, v]) => [
      'audio/' + id.repeat(64) + (id === 'a' ? '.wav' : '.mp3'),
      v,
    ]),
    [
      'services.json',
      schema === 12
        ? Buffer.from('not-json')
        : {
            ds: excluded,
            moss: excluded,
            speech: 'moss',
            text: 'DEEPSEEK',
            custom: {
              key: excluded,
              url: excluded,
              model: excluded,
              template: excluded,
              price: '0.45',
              speed: 1.2,
              pitch: -1,
              language: excluded,
            },
            fish: { model: excluded, key: excluded, voice: excluded },
            [excluded]: excluded,
          },
    ],
    ['complete.json', { id, files: 3 + Object.keys(audio).length }],
  ]
  mutate(files)
  const path = join(root, id + '.zip')
  await writeFile(path, archive(files))
  choices.push(path, root)
}
const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
function reopen(path) {
  return bridge(path, [
    ['library', {}],
    ['open', { book: 8, mode: 'listen' }],
    ['open', { book: 8, chapter: 1, mode: 'peek' }],
    ['open', { book: 8, chapter: 3, mode: 'peek' }],
    ['workState', { name: 'listenQueue' }],
    ['readyChapters', { book: 8 }],
    ['workState', { name: 'casting' }],
    ['workState', { name: 'themes' }],
    ['textTools', { action: 'list', book: 8, chapter: 1 }],
    ['textTools', { action: 'display', book: 8, chapter: 2 }],
    ['sourceUpdate', { action: 'subscriptions' }],
    ['bookOverview', { book: 8 }],
    ['workState', { name: 'language' }],
  ])
}
function bridge(path, calls) {
  const input = calls
    .map(([method, params], id) => JSON.stringify({ id, method, params }) + '\n')
    .join('')
  const response = execFileSync(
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
    { windowsHide: true, timeout: 20000, input, encoding: 'utf8', stdio: ['pipe', 'pipe', 'pipe'] },
  )
  return response
    .trim()
    .split('\n')
    .map((line) => {
      const { error, result } = JSON.parse(line)
      assert.equal(error, undefined)
      return result
    })
}
for (const [schema, include] of [
  [23, true],
  [12, false],
]) {
  await fixture(schema)
  const result = await backup.restore({
    android: true,
    audio: include,
    mobileSettings: include,
    mobileStats: include,
    ...(include ? { mobileServices: true } : {}),
  })
  assert.equal(JSON.stringify(result).includes(excluded), false)
  assert.equal(result.serviceDrafts, include ? 4 : undefined)
  assert.ok(!Object.hasOwn(result, 'mobileServiceHints'))
  assert.equal(result.books, 1)
  assert.equal(result.scripts, 3)
  assert.equal(result.recordings, include ? Object.keys(audio).length : 0)
  assert.equal(result.mp3, include && audio.b ? 1 : 0)
  assert.equal(result.images, 1)
  assert.ok(!(await readFile(join(result.path, 'library.sqlite'))).includes(excluded))
  const [
    library,
    listen,
    first,
    last,
    queue,
    ready,
    casting,
    themes,
    filters,
    filtered,
    sources,
    overview,
    language,
  ] = reopen(result.path)
  assert.equal(overview.mobileSoloChapters, Number(include))
  assert.deepEqual(
    overview.chapters.map((c) => c.mobileSolo),
    [false, include, false],
  )
  assert.equal(listen.cues[0].route?.mobileSolo, include ? true : undefined)
  assert.equal(listen.cues[0].route?.mobilePlain, include ? true : undefined)
  for (const key of ['voice', 'direct', 'solo', 'input', 'routeScope', 'profileId'])
    assert.equal(listen.cues[0].route?.[key], undefined)
  assert.equal(last.cues[0].route?.mobileSolo, undefined)
  assert.deepEqual(
    sources.books,
    schema === 23 ? [{ id: 8, title: '天光', host: 'books.example', count: 3 }] : [],
  )
  const book = library.books[0]
  assert.equal(book.title, '天光')
  assert.equal(book.hidden, false)
  assert.equal(book.group, '海上')
  assert.deepEqual(library.groups, ['海上', '晨读', '空组'])
  assert.deepEqual(book.groups, ['海上', '晨读'])
  assert.equal(book.description, schema >= 23 ? '晴空与潮水。' : '')
  assert.equal(book.volume, schema === 23 ? 2 : 0)
  assert.ok(book.pinned && book.original)
  assert.equal(book.chapter, 1)
  assert.equal(book.offset, 2)
  assert.equal(listen.chapter, 2)
  assert.equal(listen.listening.ms, include ? 120 : 0)
  assert.equal(listen.listening.id, 2)
  assert.equal(listen.cues[0].speech, '云很高。')
  assert.equal(listen.cues[0].role, '船长')
  assert.equal(listen.cues[0].mood, '喜悦')
  assert.equal(listen.cues[0].delivery.language, 'Chinese')
  assert.deepEqual(
    listen.cues[0].delivery.translation,
    include
      ? { target: 'English', words: 'Clouds.', sourceLanguage: 'Chinese', use: 'manual' }
      : undefined,
  )
  assert.equal(listen.cues[0].delivery.lineRate, 95)
  assert.ok(!listen.cues[0].delivery.pauses?.length)
  assert.equal(listen.cues[1].pause, 0.4)
  assert.equal(listen.cues[1].delivery.lineRate, 105)
  assert.deepEqual(listen.cues[1].delivery.pauses, [{ offset: 1, ms: 300 }])
  assert.deepEqual(listen.cues[1].delivery.readings, [{ word: '海风', pinyin: 'hai3 feng1' }])
  assert.equal(casting.profiles[0].priority, '主角')
  assert.deepEqual(casting.profiles[0].aliases, ['阿澜'])
  assert.equal(casting.bindings[0].voice, '在线 · voice_8')
  assert.equal(casting.bindings[0].locked, true)
  assert.deepEqual(filters, {
    enabled: true,
    global: [],
    local: [{ pattern: '高云', replacement: '浮云', flags: 1 }],
  })
  assert.equal(filtered.text, '浮云。海风。')
  assert.equal(listen.cues[0].text, '高云。')
  assert.equal(listen.flags.length, schema === 23 ? 1 : 0)
  assert.equal(first.bookmarks[0].note, '彩虹。')
  assert.equal(first.art.length, 2)
  assert.equal(last.cues[1].text, '未分析的尾声。')
  assert.equal(last.cues[0].text, '最初。')
  assert.equal(last.cues[0].speech, include ? '最初に。' : '')
  assert.equal(last.cues[0].delivery.language, include ? 'Japanese' : 'Chinese')
  assert.deepEqual(
    last.cues[0].delivery.translation,
    include
      ? { target: 'Japanese', words: '最初に。', sourceLanguage: 'Chinese', use: 'auto' }
      : undefined,
  )
  assert.equal(listen.cues[1].delivery.translation, undefined)
  assert.equal(last.cues[0].checked, false)
  assert.equal(listen.cues[1].speech, '')
  assert.deepEqual(ready.chapters, include ? [2] : [])
  if (include) {
    assert.equal(result.settings, true)
    assert.equal(result.labels, 1)
    assert.equal(result.stats, true)
    assert.deepEqual(language.books[8].scenes, [{ chapter: 2, event: '雨后，船长出海。' }])
    assert.equal(result.readerAssets, 1)
    assert.equal(result.skippedReaderAssets, 1)
    assert.equal(library.settings.font, 'system')
    assert.equal(library.settings.readerAssetFont, undefined)
    assert.equal(library.settings.readerStyle.slots[2].display.image, true)
    const paper = library.settings.readerAssetPaper
    const image = await readFile(join(result.path, 'reader-assets', paper + '.jpg'))
    assert.equal(image.readUInt16BE(), 0xffd8)
    assert.equal(digest(image), paper)
    assert.equal(casting.profiles[0].identity, '水手')
    assert.equal(casting.profiles[0].series, '日记')
    assert.deepEqual(casting.global, [{ from: '重庆', to: 'chong2 qing4' }])
    assert.deepEqual(casting.seriesRules[0].rules, [{ from: '银行', to: 'yin2 hang2' }])
    assert.deepEqual(casting.lexicon['8'], [{ from: '行船', to: 'xing2 chuan2' }])
    assert.equal(library.settings.theme, 'dark')
    assert.equal(library.settings.speed, 1.25)
    assert.equal(library.settings.gapMs, 320)
    assert.equal(library.settings.size, 24)
    assert.deepEqual(library.settings.languages, { 8: { narrator: '', dialogue: 'French' } })
    assert.equal(library.settings.readerControls.interval, 19)
    assert.equal(library.settings.readerControls.zones[2], 6)
    assert.deepEqual(library.settings.unfilteredBooks, ['book:8', 'series:日记'])
    assert.equal(themes.themes[0].name, defaultProfile(2).name)
    const services = await readFile(join(result.path, 'services.json'), 'utf8')
    assert.ok(!services.includes(excluded))
    assert.deepEqual(JSON.parse(services).mobileServiceHints, {
      deepseek: {
        active: true,
        model: 'deepseek-v4-flash',
        price: 2.5,
        cachedPrice: 0.05,
        outputPrice: 10,
        offPeak: { price: 1.25, cachedPrice: 0.02, outputPrice: 5 },
      },
      moss: {
        active: true,
        streaming: false,
        merge: true,
        concurrency: 4,
        price: 0.4,
        designPrice: 0.6,
      },
      custom: { active: false, price: 0.45, speed: 1.2 },
      fish: { active: false, merge: true },
    })
    const [charge] = JSON.parse(services).history
    assert.equal(charge.book, 8)
    assert.equal(charge.input, 5)
    assert.equal(charge.cached, 3)
    assert.equal(charge.output, 6)
    assert.equal(charge.minimum, 150000)
    assert.equal(charge.spend, 200000)
    assert.equal(charge.protocol, 'deepseek')
    assert.equal(charge.band, 'off')
    assert.equal(JSON.parse(services).usage.spend, 0)
    assert.deepEqual(JSON.parse(services).importedMossLabels, [
      { id: 'voice_8', label: '海风', hidden: true },
    ])
    assert.deepEqual(
      JSON.parse(await readFile(join(result.path, 'usage.json'))).days['2026-01-01']['8'],
      [1300, 5000],
    )
    assert.deepEqual(queue.books['8'], [2])
    const records = new Recordings(result.path)
    assert.equal(listen.cues[0].current, digest(wav))
    assert.deepEqual(await records.read(listen.cues[0].current), wav)
    const decoded = waveInfo(await records.read(listen.cues[1].current))
    assert.equal(decoded.sampleRate, 48000)
    assert.ok(Math.abs(decoded.frames - 24000) < 2304)
  } else {
    const files = await readdir(result.path)
    assert.ok(!files.includes('services.json') && !files.includes('usage.json'))
    assert.ok(!files.includes('reader-assets'))
    assert.equal(language.books, undefined)
    assert.equal(casting.profiles[0].book, 8)
    assert.deepEqual(casting.global, [])
    assert.ok(!library.settings?.unfilteredBooks)
    assert.ok(!library.settings?.languages)
    assert.equal(listen.cues[0].current, null)
    assert.equal(listen.listening.version, null)
  }
}
// Mobile single-take TTS can be a tagged, 24 kHz MPEG-2 file rather than a
// locally compressed 48 kHz chapter fragment. Exercise both with the same
// archive rows. A malformed clip must not hide other valid audio or prose.
{
  const previous = audio.b
  const frame = Buffer.alloc(288)
  frame.set([0xff, 0xf3, 0xa4, 0xc0])
  const frames = previous
    ? encodedFrames(
        await encodeMp3(
          Buffer.from(
            encodeWave({ sampleRate: 24000, channels: [new Float32Array(12000).fill(0.1)] }),
          ),
        ),
      ).audio
    : Buffer.concat(Array(22).fill(frame))
  const tag = Buffer.concat([
    Buffer.from([73, 68, 51, 4, 0, 0, 0, 0, 0, excluded.length]),
    Buffer.from(excluded),
  ])
  for (const truncated of [false, true]) {
    audio.b = truncated
      ? Buffer.concat([tag, frames.subarray(0, -1)])
      : Buffer.concat([tag, frames, Buffer.from('TAG'), Buffer.alloc(125)])
    await fixture(23)
    const result = await backup.restore({ android: true, audio: true })
    assert.equal(result.nativeMp3, truncated ? 0 : 1)
    assert.equal(result.skippedAudio, truncated ? 1 : 0)
    assert.equal(result.recordings, truncated ? 1 : 2)
    const [current] = bridge(result.path, [['open', { book: 8, mode: 'listen' }]])
    assert.equal(current.cues[0].current, digest(wav))
    const version = current.cues[1].current
    if (truncated) {
      assert.equal(version, null)
      assert.equal(current.listening.version, null)
      assert.equal(current.listening.ms, 0)
      continue
    }
    assert.equal(current.listening.version, version)
    assert.equal(current.listening.ms, 120)
    const records = new Recordings(result.path)
    const packed = (await records.stored(version, 'mp3')).bytes
    assert(!packed.includes(excluded))
    assert.deepEqual(validateStoredMp3(packed).audio, frames)
    if (previous) {
      const decoded = waveInfo(await records.read(version))
      assert.equal(decoded.sampleRate, 24000)
      assert.equal(Math.round(decoded.frames / 24), current.cues[1].durationMs)
    }
  }
  if (previous) audio.b = previous
  else delete audio.b
}
// The mobile app omits tables.bin and book assets from settings-only files.
const preferencesOnly = (files) => {
  Object.assign(files[0][1], { books: 0, library: false, audio: false })
  const keep = new Set([
    'manifest.json',
    'preferences.json',
    'reading-font',
    'reading-background',
    'services.json',
    'complete.json',
  ])
  for (let n = files.length - 1; n >= 0; n--) if (!keep.has(files[n][0])) files.splice(n, 1)
  files.at(-1)[1].files = 2
}
await fixture(23, preferencesOnly)
const standalone = await backup.restore({ android: true, mobileSettings: true, mobileStats: true })
assert.ok(standalone.settingsOnly && standalone.settings)
assert.equal(standalone.books, 0)
assert.equal(standalone.audio, false)
const [empty] = bridge(standalone.path, [['library', {}]])
assert.deepEqual(empty.books, [])
assert.equal(empty.settings.theme, 'dark')
assert.equal(empty.settings.readerControls.interval, 19)
assert.equal(empty.settings.languages, undefined)
assert.ok(!(await readFile(join(standalone.path, 'library.sqlite'))).includes(excluded))
assert.equal((await readdir(standalone.path)).includes('services.json'), !!standalone.labels)
for (const mutate of [
  (files) => {
    files[0][1].books = 0
  },
  (files) => {
    files[0][1].library = false
  },
  (files) => {
    files.at(-1)[1].files++
  },
  (files) => {
    files[3][0] = '../outside'
  },
  (files) => {
    files[0][1].schema = 24
  },
  (files) => {
    files[2][1].writeUInt32BE(1000, 7)
  },
]) {
  await fixture(23, mutate)
  await assert.rejects(backup.restore({ android: true }))
}
assert.equal(await readFile(join(directory, 'library.sqlite'), 'utf8'), 'active')
assert.ok(!(await readdir(root)).includes('outside'))
let published = 0
for (const name of await readdir(root)) {
  if (
    name.startsWith('听墨手机迁移-') &&
    (await readdir(join(root, name))).includes('library.sqlite')
  )
    published++
}
assert.equal(published, 5)
console.log(
  'PASS Android schemas 12 and 23, settings-only and library migration, script alignment, audio, credentials exclusion and invalid inputs',
)
