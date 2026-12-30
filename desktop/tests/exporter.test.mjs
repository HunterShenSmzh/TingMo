import assert from 'node:assert/strict'
import test from 'node:test'
import { crc32 } from 'node:zlib'
import { mkdtemp, readFile, readdir, rmdir, unlink, lstat } from 'node:fs/promises'
import { join, delimiter, dirname } from 'node:path'
import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import { findEncoder } from '../shell/export-codecs.cjs'
import { tmpdir } from 'node:os'
import { audiobookParts } from '../shell/export-volumes.cjs'
import { encodeMp3, encodedFrames } from '../shell/recording-codec.cjs'
import { createExporter } from '../shell/exporter.cjs'
import { decodeReply } from '../shell/services-audio.cjs'
import { waveInfo } from '../shell/recordings.cjs'
import { encodeWave } from '../ui/pcm.mjs'
import { exportChoices, exportEstimate } from '../ui/export-picker.mjs'

function samples(rate, frames, value, extra = false) {
  const wav = Buffer.from(
    encodeWave({ sampleRate: rate, channels: [new Float32Array(frames).fill(value)] }),
  )
  if (!extra) return wav
  const note = Buffer.from([74, 85, 78, 75, 3, 0, 0, 0, 1, 2, 3, 0])
  const result = Buffer.concat([wav.subarray(0, 36), note, wav.subarray(36)])
  result.writeUInt32LE(result.length - 8, 4)
  return result
}

const content = {
  low: samples(8000, 800, 0.25, true),
  high: samples(48000, 9600, -0.5),
  last: samples(24000, 12000, 0.2),
}
const cues = [
  [
    {
      id: 1,
      role: '=1+2',
      text: '月\n色。',
      speech: '明朗。',
      start: 1,
      end: 5,
      current: 'low',
      pause: 0.125,
    },
    { id: 2, role: '林', text: '晚安。', start: 6, end: 9, current: 'high', pause: 0 },
  ],
  [{ id: 1, role: '林', text: '尚未配音。', current: null, pause: 0.2 }],
  [{ id: 1, role: '林', text: '结束。', start: 0, end: 3, current: 'last', pause: 0.2 }],
]
const options = { book: 7, first: 1, last: 3, subtitles: true, timeline: true }

async function fixture(t, read = async (name) => content[name], chapters = cues, stored) {
  const root = await mkdtemp(join(tmpdir(), 'tingmo-export-'))
  // Only track files created inside this test's private output folder.
  const paths = []
  t.after(async () => {
    for (const { folder, names } of paths) {
      for (const name of names) await unlink(join(folder, name))
      await rmdir(folder)
    }
    await rmdir(root)
  })
  const opened = []
  const request = async (method, p) => {
    assert.equal(p.book, 7)
    if (method === 'readyChapters')
      return {
        chapters: chapters.flatMap((rows, i) =>
          rows.length && rows.every((c) => c.current) ? [i + 1] : [],
        ),
      }
    assert.equal(method, 'open')
    assert.equal(p.mode, 'peek')
    assert.equal(p.readOnly, true)
    opened.push(p.chapter)
    return {
      book: { title: '海风:过岸' },
      chapters: [{ title: '晨/风' }, { title: '午后' }, { title: '落日' }],
      cues: chapters[p.chapter - 1],
    }
  }
  const dialog = { showOpenDialog: async () => ({ filePaths: [root], canceled: false }) }
  const exporter = createExporter({
    request,
    dialog,
    window: () => null,
    recordings: { read, stored },
  })
  async function output(p) {
    const result = await exporter.run(p)
    const files = new Map()
    if (result?.folder) {
      const folder = join(root, result.folder),
        names = await readdir(folder)
      paths.push({ folder, names })
      for (const name of names) files.set(name, await readFile(join(folder, name)))
    }
    assert.equal(exporter.busy, false)
    return { result, files }
  }
  return { root, output, dialog, exporter, opened }
}

test('picker keeps checks across pages and filters in book order, with complete takes only', () => {
  const chapters = Array.from({ length: 100 }, (_, i) => ({
    number: i + 1,
    title: i % 2 === 0 ? '晚霞' : '晨光',
    total: 2,
    recorded: 2,
    durationMs: 1000,
  }))
  chapters[1].recorded = 1
  chapters[2].total = chapters[2].recorded = 0
  chapters[77].title = '曙光 · ＳＵＮ'
  chapters[98].unknown = 1
  const choices = exportChoices(chapters, [1, 2, 3])
  assert.equal(choices.total, 98)
  assert.deepEqual(choices.selection().chapters, [1])
  const [match] = choices.search('  Sun ', false)
  assert.equal(match.number, 78)
  choices.choose(match, true)
  assert.deepEqual(choices.search('７８', true), [match])
  assert.deepEqual(choices.search('霞', true), [chapters[0]])
  assert.equal(choices.search('1').length, 1)
  choices.choose(chapters[8], true)
  assert.deepEqual(choices.selection(), { chapters: [1, 9, 78], durationMs: 3000, unknown: 0 })
  assert.match(exportEstimate(choices.selection(), 'wav', 24000), /00:03.*141 KiB/)
  assert.match(exportEstimate(choices.selection(), 'mp3', 24000), /00:03.*36 KiB/)
  for (const row of choices.search('晚霞')) choices.choose(row, true)
  assert.equal(choices.selection().chapters.length, 50)
  assert.doesNotMatch(exportEstimate(choices.selection(), 'wav', 24000), /KiB|MiB/)
  for (const row of choices.search('晚霞')) choices.choose(row, false)
  assert.deepEqual(choices.selection().chapters, [78])
})

test('invalid or stale picks cannot widen to a range, reach the chooser or bypass bundle checks', async (t) => {
  const { exporter, dialog, opened, root } = await fixture(t)
  dialog.showOpenDialog = async () => assert.fail('invalid selections must not open the chooser')
  for (const chapters of [
    null,
    [],
    {},
    '1,3',
    [1, 1, 3],
    [1, 2.5, 3],
    [1, '2', 3],
    [1, undefined, 3],
    [3, 1],
    [1, 4, 3],
    [1, 2],
    [2, 3],
  ]) {
    await assert.rejects(exporter.run({ ...options, chapters }), /勾选的章节/)
  }
  for (const bundle of ['book', 'series'])
    await assert.rejects(exporter.run({ ...options, bundle, chapters: [1, 3] }), /勾选的章节/)
  await assert.rejects(exporter.run({ ...options, chapters: [1, 2, 3] }), /第 2 章尚未录齐/)
  await assert.rejects(exporter.run({ ...options, last: 4, chapters: [1, 4] }), /第 4 章尚未录齐/)
  assert.deepEqual(opened, [])
  assert.deepEqual(await readdir(root), [])
  assert.equal(exporter.busy, false)
})

test('missing FFmpeg reports a useful error, never searches the working directory and leaves WAV usable', async (t) => {
  const { output, exporter } = await fixture(t)
  const original = process.env.PATH
  try {
    process.env.PATH = ['.', process.cwd(), 'relative/path'].join(delimiter)
    await assert.rejects(exporter.run({ ...options, format: 'mp3' }), /FFmpeg.*WAV/)
    await assert.rejects(exporter.run({ ...options, format: 'mp4' }), /采样率/)
    const { result } = await output({ ...options, first: 3 })
    assert.equal(result.written, 1)
  } finally {
    process.env.PATH = original
  }
})

if (process.env.TINGMO_TEST_FFMPEG === '1') {
  test('optional FFmpeg writes MP3, AAC and a single chaptered M4B that ffprobe can read', async (t) => {
    const { output, root } = await fixture(t, undefined, [cues[0], cues[2]])
    const encoder = await findEncoder()
    const probe = join(dirname(encoder), process.platform === 'win32' ? 'ffprobe.exe' : 'ffprobe')
    assert.ok((await lstat(probe)).isFile())
    for (const [format, ext] of [
      ['mp3', '.mp3'],
      ['aac', '.m4a'],
      ['m4b', '.m4b'],
    ]) {
      const { result, files } = await output({
        ...options,
        format,
        last: format === 'm4b' ? 2 : 1,
        subtitles: false,
        timeline: false,
      })
      assert.equal(files.size, 1)
      const name = [...files.keys()][0]
      assert.ok(name.endsWith(ext))
      const { stdout } = await promisify(execFile)(
        probe,
        [
          '-loglevel',
          'error',
          '-threads',
          '1',
          '-show_entries',
          'stream=codec_name,sample_rate:chapter=start_time,end_time:chapter_tags=title:format_tags=title',
          '-of',
          'json',
          join(root, result.folder, name),
        ],
        { shell: false, windowsHide: true, cwd: dirname(encoder), timeout: 10000 },
      )
      const info = JSON.parse(stdout)
      if (format === 'mp3') {
        const wav = await decodeReply(
          { protocol: 'custom', format: 'mp3' },
          { bytes: files.get(name) },
        )
        const decoded = waveInfo(wav)
        assert.equal(decoded.sampleRate, 24000)
        assert.ok(decoded.frames >= 9000 && decoded.frames < 14000)
      }
      assert.equal(info.streams[0].codec_name, format === 'mp3' ? 'mp3' : 'aac')
      assert.equal(Number(info.streams[0].sample_rate), 24000)
      if (format === 'm4b') {
        assert.equal(info.format.tags.title, '海风:过岸')
        assert.deepEqual(
          info.chapters.map((c) => c.tags.title),
          ['晨/风', '午后'],
        )
        assert.equal(Number(info.chapters[1].start_time), 0.425)
        assert.equal(Number(info.chapters[1].end_time), 1.125)
      }
    }
  })
  test('M4B cannot silently omit missing chapters', async (t) => {
    const { output, root } = await fixture(t)
    const { result } = await output({ ...options, format: 'm4b' })
    assert.equal(result.written, 0)
    assert.equal(result.skipped, 1)
    assert.deepEqual(await readdir(root), [])
  })
  test('hand-picked M4B keeps original marker titles and joins selected chapters without gaps', async (t) => {
    const { output, root, opened } = await fixture(t)
    const { result, files } = await output({ ...options, chapters: [1, 3], format: 'm4b' })
    assert.deepEqual(opened, [1, 3])
    const name = [...files.keys()].find((file) => file.endsWith('.m4b'))
    const encoder = await findEncoder()
    const probe = join(dirname(encoder), process.platform === 'win32' ? 'ffprobe.exe' : 'ffprobe')
    const { stdout } = await promisify(execFile)(
      probe,
      [
        '-loglevel',
        'error',
        '-threads',
        '1',
        '-show_chapters',
        '-of',
        'json',
        join(root, result.folder, name),
      ],
      { shell: false, windowsHide: true, cwd: dirname(encoder), timeout: 10000 },
    )
    const info = JSON.parse(stdout)
    assert.deepEqual(
      info.chapters.map((c) => [c.tags.title, +c.start_time, +c.end_time]),
      [
        ['晨/风', 0, 0.425],
        ['落日', 0.425, 1.125],
      ],
    )
    assert.deepEqual([...files.keys()].filter((s) => s.endsWith('.srt')).sort(), [
      '1 晨_风.srt',
      '3 落日.srt',
    ])
  })
}

test('chapter export uses frozen versions, mixed rates, exact gaps, subtitles and cumulative CSV times', async (t) => {
  const { output } = await fixture(t)
  const { result, files } = await output(options)
  assert.equal(result.written, 2)
  assert.equal(result.skipped, 1)
  assert.equal(result.durationMs, 1125)
  assert.match(result.issues[0], /第 2 章.*缺少/)
  assert.equal(files.size, 5)
  const wav = files.get('1 晨_风.wav')
  assert.deepEqual(waveInfo(wav), { sampleRate: 24000, frames: 10200 })
  assert.equal(wav.readInt16LE(44), 8192)
  assert.equal(wav.readInt16LE(44 + 2400 * 2), 0)
  assert.equal(wav.readInt16LE(44 + 5400 * 2), -16384)
  const srt = files.get('1 晨_风.srt').toString()
  assert.match(srt, /00:00:00,000 --> 00:00:00,100\r\n月 色。/)
  assert.match(srt, /00:00:00,225 --> 00:00:00,425/)
  const sheet = files.get('时间表.csv').toString()
  assert.match(sheet, /"'=1\+2",0,100,0,100,1,5,"月 色。","明朗。"/)
  assert.match(sheet, /3,"落日","3 落日.wav",1,"林",0,500,425,925/)
  const second = await output(options)
  assert.notEqual(second.result.folder, result.folder)
  assert.deepEqual(second.files.get('1 晨_风.wav'), wav)
})

function unzipStored(bytes) {
  const files = new Map()
  const end = bytes.length - 22
  assert.equal(bytes.readUInt32LE(end), 0x06054b50)
  const count = bytes.readUInt16LE(end + 10)
  let at = bytes.readUInt32LE(end + 16)
  for (let i = 0; i < count; i++) {
    assert.equal(bytes.readUInt32LE(at), 0x02014b50)
    const n = bytes.readUInt16LE(at + 28),
      name = bytes.toString('utf8', at + 46, at + 46 + n)
    const size = bytes.readUInt32LE(at + 24),
      offset = bytes.readUInt32LE(at + 42)
    assert.equal(bytes.readUInt32LE(offset), 0x04034b50)
    assert.equal(bytes.readUInt16LE(offset + 6), 0x800)
    const data = bytes.subarray(offset + 30 + n, offset + 30 + n + size)
    assert.equal(crc32(data), bytes.readUInt32LE(at + 16))
    assert.equal(crc32(data), bytes.readUInt32LE(offset + 14))
    assert.ok(!files.has(name))
    files.set(name, data)
    at += 46 + n + bytes.readUInt16LE(at + 30) + bytes.readUInt16LE(at + 32)
  }
  assert.equal(at, end)
  return files
}

test('ZIP stores only completed files with UTF-8 names and valid checksums', async (t) => {
  const { output } = await fixture(t)
  const { result, files } = await output({ ...options, zip: true, sampleRate: 44100 })
  assert.equal(result.zip, true)
  assert.equal(files.size, 1)
  const members = unzipStored([...files.values()][0])
  assert.equal(members.size, 5)
  assert.deepEqual(waveInfo(members.get('3 落日.wav')), { sampleRate: 44100, frames: 30870 })
  assert.ok(members.has('3 落日.srt'))
  assert.ok(members.has('时间表.csv'))
})

test('hand-picked chapters skip even complete gaps and keep source numbering in ZIP, SRT and CSV', async (t) => {
  const states = []
  const { output, opened, exporter } = await fixture(
    t,
    async (name) => {
      const { chapter, count } = exporter.status()
      states.push([chapter, count])
      return content[name]
    },
    [cues[0], cues[0], cues[2]],
  )
  const chapters = [1, 3]
  const job = output({ ...options, chapters, spoken: true, zip: true })
  chapters.splice(1, 0, 2)
  const { files, result } = await job
  assert.deepEqual(opened, [1, 3])
  assert.deepEqual(states, [
    [1, 2],
    [1, 2],
    [3, 2],
  ])
  assert.equal(result.written, 2)
  assert.equal(result.skipped, 0)
  assert.equal(result.durationMs, 1125)
  const members = unzipStored([...files.values()][0])
  assert.deepEqual([...members.keys()].sort(), [
    '1 晨_风.srt',
    '1 晨_风.wav',
    '3 落日.srt',
    '3 落日.wav',
    '时间表.csv',
  ])
  assert.match(members.get('1 晨_风.srt').toString(), /明朗。/)
  const sheet = members.get('时间表.csv').toString()
  assert.doesNotMatch(sheet, /午后/)
  assert.match(sheet, /3,"落日","3 落日.wav",1,"林",0,500,425,925/)
})

test('255 chapters and 12 hours are inclusive, and a new book resets both counters', async () => {
  const writes = [],
    released = []
  const parts = audiobookParts(
    24000,
    async (name, clips) => writes.push([name, clips.length]),
    async (clip) => released.push(clip.chapter),
  )
  const add = (chapter, n, stem = '山') =>
    parts.add({ chapter, size: 44 + n * 48000 }, { title: stem }, stem)
  for (let i = 1; i <= 255; i++) await add(i, 1)
  assert.equal((await add(256, 43199)).start, 0)
  assert.equal((await add(257, 1)).start, 43199 * 24000)
  assert.equal((await add(258, 1)).part, 3)
  assert.equal((await add(1, 1, '水')).part, 1)
  await parts.finish()
  assert.deepEqual(writes, [
    ['山.m4b', 255],
    ['山 · 002.m4b', 2],
    ['山 · 003.m4b', 1],
    ['水.m4b', 1],
  ])
  assert.equal(released.length, 259)
})
if (process.env.TINGMO_TEST_FFMPEG === '1')
  test('compatible MP3 chapter copies exact MPEG frames and reports speech positions after encoder delay', async (t) => {
    const bytes = await encodeMp3(content.last)
    const unit = encodedFrames(bytes)
    const { output } = await fixture(
      t,
      async () => assert.fail('must not decode'),
      cues,
      async () => ({ bytes, format: 'mp3' }),
    )
    const { result, files } = await output({ ...options, last: 1, pace: 'raw', format: 'mp3' })
    assert.deepEqual(files.get('1 晨_风.mp3'), Buffer.concat([unit.audio, unit.audio]))
    assert.equal(result.durationMs, Math.round((unit.decoded * 2) / 24))
    assert.match(files.get('1 晨_风.srt').toString(), /00:00:00,046 --> 00:00:00,546/)
    const picked = await output({
      ...options,
      chapters: [1, 3],
      pace: 'raw',
      format: 'mp3',
      zip: true,
    })
    const members = unzipStored([...picked.files.values()][0])
    assert.deepEqual(members.get('1 晨_风.mp3'), files.get('1 晨_风.mp3'))
    assert.deepEqual(members.get('3 落日.mp3'), unit.audio)
    assert.equal(picked.result.skipped, 0)
  })
test('series export checks every volume before writing, orders by volume, and indexes translated captions', async (t) => {
  const root = await mkdtemp(join(tmpdir(), 'tingmo-series-'))
  const paths = []
  t.after(async () => {
    for (const [file, folder] of paths) {
      await unlink(file)
      await rmdir(folder)
    }
    await rmdir(root)
  })
  const books = [
    { id: 7, series: '星', volume: 2, title: '二', cover: true },
    { id: 8, series: '星', volume: 1, title: '一' },
    { id: 9, hidden: true, series: '星', volume: 3, title: '三' },
  ]
  const chapters = [
    { number: 1, title: '晨' },
    { number: 2, title: '封面', extraReason: '封面' },
  ]
  let picks = 0,
    finished = false
  const request = async (op, p) => {
    if (op === 'library') return { books }
    assert.notEqual(p.book, 9)
    if (op === 'readyChapters') return { chapters: finished || p.book === 8 ? [1] : [] }
    if (op === 'image') return { image: Buffer.from('cover').toString('base64') }
    assert.equal(op, 'open')
    assert.equal(p.readOnly, true)
    return { book: books.find((b) => b.id === p.book), chapters, cues: cues[0] }
  }
  const exporter = createExporter({
    request,
    dialog: {
      showOpenDialog: async () => {
        picks++
        return { filePaths: [root] }
      },
    },
    window: () => null,
    recordings: { read: async (name) => content[name] },
  })
  const params = {
    ...options,
    last: 1,
    bundle: 'series',
    pace: 'natural',
    level: true,
    spoken: true,
  }
  await assert.rejects(exporter.run(params), /二.*尚未录齐/)
  assert.equal(picks, 0)
  finished = true
  await assert.rejects(exporter.run({ ...params, skipExtras: false }), /尚未录齐/)
  const saved = Buffer.from(content.low)
  const result = await exporter.run(params)
  assert.deepEqual(content.low, saved)
  const folder = join(root, result.folder),
    names = await readdir(folder)
  assert.equal(names.length, 1)
  const file = join(folder, names[0])
  paths.push([file, folder])
  const members = unzipStored(await readFile(file))
  const info = JSON.parse(members.get('书籍.json').toString())
  assert.deepEqual(
    info.books.map((b) => b.title),
    ['一', '二'],
  )
  assert.equal(info.durationMs, 850)
  assert.equal(info.books[1].chapters[0].startMs, 425)
  assert.equal(members.get('002 二/封面.jpg').toString(), 'cover')
  assert.match(members.get('章节.tsv').toString(), /二\t1\t晨\t425\t425/)
  assert.match(members.get('001 一/00001 晨.srt').toString(), /明朗。/)
  assert.deepEqual(waveInfo(members.get(info.books[0].chapters[0].audio)), {
    sampleRate: 24000,
    frames: 10200,
  })
  assert.equal(result.written, 2)
  if (process.env.TINGMO_TEST_FFMPEG === '1') {
    const volumes = await exporter.run({ ...params, format: 'm4b' })
    const path = join(root, volumes.folder)
    const packed = join(path, (await readdir(path))[0])
    paths.push([packed, path])
    const all = unzipStored(await readFile(packed))
    const books = JSON.parse(all.get('书籍.json')).books
    assert.equal(books.length, 2)
    assert.notEqual(books[0].chapters[0].audio, books[1].chapters[0].audio)
    for (const entry of books) {
      const ch = entry.chapters[0]
      assert.equal(ch.audioStartMs, 0)
      assert.equal(ch.part, 1)
      assert.match(ch.audio, /\.m4b$/)
      assert.equal(all.get(ch.audio).toString('ascii', 4, 8), 'ftyp')
    }
  }
})

test('missing and damaged recordings never trigger synthesis or leave a partial file', async (t) => {
  const { output, root, dialog, exporter } = await fixture(t, async (name) =>
    name === 'high' ? Buffer.from('bad') : content[name],
  )
  const { result } = await output({ ...options, last: 2, zip: true })
  assert.equal(result.written, 0)
  assert.equal(result.skipped, 2)
  assert.equal(result.folder, null)
  assert.match(result.issues[0], /损坏/)
  assert.deepEqual(await readdir(root), [])
  await assert.rejects(exporter.run({ ...options, first: 0 }), /章节范围/)
  dialog.showOpenDialog = async () => ({ canceled: true })
  assert.equal(await exporter.run(options), null)
})

test('cancel removes only unfinished output and leaves previously finished chapters readable', async (t) => {
  const { output, exporter } = await fixture(t, async (name) => {
    if (name === 'last') {
      assert.equal(exporter.busy, true)
      assert.equal(exporter.status().chapter, 3)
      await assert.rejects(exporter.run(options), /已有导出任务/)
      exporter.cancel()
    }
    return content[name]
  })
  const { files, result } = await output({ ...options, zip: true })
  assert.equal(result.canceled, true)
  assert.equal(result.zip, false)
  assert.equal(result.written, 1)
  assert.deepEqual([...files.keys()].sort(), ['1 晨_风.srt', '1 晨_风.wav', '时间表.csv'])
  assert.ok(!files.get('时间表.csv').toString().includes('落日'))
  assert.equal(exporter.status(), null)
})
