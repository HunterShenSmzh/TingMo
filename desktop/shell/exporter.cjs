'use strict'
const { open, mkdir, unlink, rmdir, lstat } = require('node:fs/promises')
const { join, basename } = require('node:path')
const { crc32 } = require('node:zlib')
const { waveInfo } = require('./recordings.cjs')
const { findEncoder, transcode } = require('./export-codecs.cjs')
const { audiobookParts } = require('./export-volumes.cjs')
const { mixOptions, prepareMix } = require('./export-mix.cjs')

const max32 = 0xffffffff
const supportedRates = new Set([24000, 44100, 48000])
const silence = Buffer.alloc(64 * 1024)
const clean = (name) =>
  Array.from(String(name).replace(/[<>:"/\\|?*\x00-\x1f\u202a-\u202e\u2066-\u2069]/g, '_'))
    .slice(0, 48)
    .join('')
    .replace(/[ .]+$/, '') || '未命名'
const clock = (ms) =>
  [Math.floor(ms / 3600000), Math.floor(ms / 60000) % 60, Math.floor(ms / 1000) % 60]
    .map((n) => String(n).padStart(2, '0'))
    .join(':') +
  ',' +
  String(ms % 1000).padStart(3, '0')

class Skip extends Error {}
class Stop extends Error {}

async function newFolder(root, title) {
  for (let n = 1; n <= 1000; n++) {
    const path = join(root, n === 1 ? title : title + ' (' + n + ')')
    try {
      await mkdir(path)
      return path
    } catch (e) {
      if (e.code !== 'EEXIST') throw e
    }
  }
  throw new Error('同名导出目录过多，请选择其他位置。')
}

async function writeAt(file, bytes, at) {
  let n = 0
  while (n < bytes.length) {
    const { bytesWritten } = await file.write(bytes, n, bytes.length - n, at + n)
    if (!bytesWritten) throw new Error('写入失败，请检查可用空间。')
    n += bytesWritten
  }
}

class Sink {
  constructor(file) {
    this.file = file
    this.size = 0
  }
  async append(bytes) {
    if (typeof bytes === 'string') bytes = Buffer.from(bytes)
    await writeAt(this.file, bytes, this.size)
    this.size += bytes.length
  }
}

// All outputs live under a fresh, exclusive folder. Delete only an unfinished file we created.
async function create(path, write) {
  const file = await open(path, 'wx+')
  const sink = new Sink(file)
  let output
  try {
    try {
      await write(sink)
      await file.sync()
    } finally {
      output = await identify(file, path).catch(() => null)
      await file.close()
    }
    if (!output) throw new Error('无法核对导出文件。')
    return output
  } catch (e) {
    if (output) await release(output).catch(() => {})
    throw e
  }
}

async function identify(file, path) {
  const { size, ino, dev, mtimeMs } = await file.stat()
  return { path, size, ino, dev, mtimeMs }
}

function sameFile(stat, item) {
  return (
    stat.isFile() &&
    stat.ino === item.ino &&
    stat.dev === item.dev &&
    stat.size === item.size &&
    stat.mtimeMs === item.mtimeMs
  )
}

async function release(item) {
  if (sameFile(await lstat(item.path), item)) await unlink(item.path)
}

function header(rate, bytes) {
  const h = Buffer.alloc(44)
  h.write('RIFF')
  h.writeUInt32LE(36 + bytes, 4)
  h.write('WAVEfmt ', 8)
  h.writeUInt32LE(16, 16)
  h.writeUInt16LE(1, 20)
  h.writeUInt16LE(1, 22)
  h.writeUInt32LE(rate, 24)
  h.writeUInt32LE(rate * 2, 28)
  h.writeUInt16LE(2, 32)
  h.writeUInt16LE(16, 34)
  h.write('data', 36)
  h.writeUInt32LE(bytes, 40)
  return h
}

function parseWave(bytes) {
  const { sampleRate, frames } = waveInfo(bytes)
  for (let n = 12; n + 8 <= bytes.length;) {
    const size = bytes.readUInt32LE(n + 4)
    if (bytes.toString('ascii', n, n + 4) === 'data')
      return { rate: sampleRate, frames, samples: bytes.subarray(n + 8, n + 8 + size) }
    n += 8 + size + (size % 2)
  }
  throw new Error('没有找到音频数据')
}

// A short polyphase windowed-sinc filter keeps downsampling from folding treble into speech.
// Reuse only the most recent rate pair. A chapter with many different rates stays bounded.
function makeFilter(input, output) {
  const cutoff = Math.min(1, output / input),
    radius = Math.ceil(8 / cutoff)
  const taps = Array.from({ length: 257 }, (_, phase) => {
    const values = new Float64Array(2 * radius)
    let sum = 0
    for (let i = 0; i < values.length; i++) {
      const x = i - radius + 1 - phase / 256
      const t = Math.PI * cutoff * x
      values[i] = ((t ? Math.sin(t) / t : 1) * (1 + Math.cos((Math.PI * x) / radius))) / 2
      sum += values[i]
    }
    for (let i = 0; i < values.length; i++) values[i] /= sum
    return values
  })
  return { input, radius, taps }
}

async function appendPcm(dst, pcm, context, check) {
  const { rate: input, frames, samples } = pcm
  const output = context.rate
  const length = Math.max(1, Math.round((frames * output) / input))
  if (dst.size + length * 2 >= max32) throw new Error('单章超出 WAV 容量，请调低导出采样率。')
  if (input === output) {
    await dst.append(samples)
    return length
  }
  if (context.filter?.input !== input) context.filter = makeFilter(input, output)
  const { radius, taps } = context.filter
  const buffer = Buffer.allocUnsafe(Math.min(length, 16384) * 2)
  for (let base = 0; base < length;) {
    check()
    const count = Math.min(buffer.length / 2, length - base)
    for (let j = 0; j < count; j++) {
      const position = ((base + j) * input) / output,
        center = Math.floor(position)
      const row = taps[Math.round(256 * (position - center))]
      let sum = 0
      for (let k = 0; k < row.length; k++) {
        const index = Math.max(0, Math.min(frames - 1, center - radius + 1 + k))
        sum += row[k] * samples.readInt16LE(index * 2)
      }
      buffer.writeInt16LE(Math.max(-32768, Math.min(32767, Math.round(sum))), 2 * j)
    }
    await dst.append(buffer.subarray(0, count * 2))
    base += count
  }
  return length
}

async function chapterWave(dst, section, recordings, context, job, check, book, chapter) {
  const rows = []
  const { rate, pace = 'script', level } = context
  const { applyLevel, measureEdges, exportGap } = await import('../ui/audio-level.mjs')
  const pad = async (ms) => {
    let gap = Math.round((ms * rate) / 1000) * 2
    if (dst.size + gap >= max32) throw new Error('单章超出 WAV 容量，请调低导出采样率。')
    while (gap > 0) {
      const n = Math.min(gap, silence.length)
      await dst.append(silence.subarray(0, n))
      gap -= n
    }
  }
  await dst.append(header(rate, 0))
  let last,
    tail = 0
  for (const cue of section.cues) {
    check()
    job.cue = cue.id
    let pcm
    try {
      pcm = parseWave(await recordings.read(cue.current))
    } catch (e) {
      if (e.message?.includes('FFmpeg')) throw new Skip(e.message)
      throw new Skip('第 ' + cue.id + ' 句录音缺失或损坏，请重配。')
    }
    if (!Number.isFinite(cue.pause ?? 0) || (cue.pause ?? 0) < 0 || cue.pause > 10)
      throw new Skip('第 ' + cue.id + ' 句停顿无效。')
    let edges = { head: 0, tail: 0 }
    if (level || !['script', 'raw'].includes(pace)) {
      const copy = Buffer.from(pcm.samples)
      const samples = new Int16Array(copy.buffer, copy.byteOffset, copy.byteLength / 2)
      edges = measureEdges(samples, pcm.rate)
      if (level) {
        applyLevel(samples, pcm.rate)
        pcm.samples = copy
      }
    }
    check()
    if (last) await pad(exportGap(last, cue, tail, edges.head, pace))
    const start = (dst.size - 44) / 2
    const frames = await appendPcm(dst, pcm, context, check)
    rows.push({ cue, start, end: start + frames })
    last = cue
    tail = edges.tail
  }
  if (last) await pad(exportGap(last, null, tail, 0, pace))
  check()
  await writeAt(dst.file, header(rate, dst.size - 44), 0)
  if (context.mix) {
    job.phase = 'mix'
    await context.mix.render(book, chapter, rows, dst, check)
    job.phase = 'write'
  }
  return rows
}
const oneLine = (value) =>
  String(value ?? '')
    .replace(/[\r\n\t\u2028\u2029]+/g, ' ')
    .trim()
const csv = (value) => {
  let s = oneLine(value).replaceAll('"', '""')
  if (/^[=+@-]/.test(s)) s = "'" + s
  return '"' + s + '"'
}

async function writeRows(dst, rows, line) {
  let block = ''
  for (let i = 0; i < rows.length; i++) {
    block += line(rows[i], i)
    if (block.length >= 32768) {
      await dst.append(block)
      block = ''
    }
  }
  if (block) await dst.append(block)
}

// Stored ZIP entries need no codecs. A whole M4B or a chapter offset can cross 4 GiB.
// Each chapter is already on disk, so CRC and archive writes need only one bounded buffer.
async function makeZip(zip, files, check) {
  const central = []
  const buffer = Buffer.allocUnsafe(256 * 1024)
  const now = new Date()
  const time = now.getHours() * 2048 + now.getMinutes() * 32 + Math.floor(now.getSeconds() / 2)
  const date =
    (Math.max(1980, Math.min(now.getFullYear(), 2107)) - 1980) * 512 +
    (now.getMonth() + 1) * 32 +
    now.getDate()
  for (const item of files) {
    const { name, path, size } = item
    check()
    const large = size >= max32
    const title = Buffer.from(name)
    const offset = zip.size
    const wide = offset >= max32
    const local = Buffer.alloc(30)
    local.writeUInt32LE(0x04034b50)
    local.writeUInt16LE(large || wide ? 45 : 20, 4)
    local.writeUInt16LE(0x800, 6)
    local.writeUInt16LE(time, 10)
    local.writeUInt16LE(date, 12)
    local.writeUInt32LE(Math.min(size, max32), 18)
    local.writeUInt32LE(Math.min(size, max32), 22)
    local.writeUInt16LE(title.length, 26)
    if (large) local.writeUInt16LE(20, 28)
    await zip.append(local)
    await zip.append(title)
    const extra = Buffer.alloc(large || wide ? 4 + (large ? 16 : 0) + (wide ? 8 : 0) : 0)
    if (extra.length) {
      extra.writeUInt16LE(1)
      if (large) {
        extra.writeUInt16LE(16, 2)
        extra.writeBigUInt64LE(BigInt(size), 4)
        extra.writeBigUInt64LE(BigInt(size), 12)
        await zip.append(extra.subarray(0, 20))
      }
      if (wide) extra.writeBigUInt64LE(BigInt(offset), extra.length - 8)
      extra.writeUInt16LE(extra.length - 4, 2)
    }
    let hash = 0,
      at = 0
    const source = await open(path, 'r')
    try {
      if (!sameFile(await source.stat(), item)) throw new Error('文件在打包前已更改，请重新导出。')
      while (at < size) {
        check()
        const { bytesRead } = await source.read(buffer, 0, Math.min(buffer.length, size - at), at)
        if (!bytesRead) throw new Error('导出文件不完整。')
        const part = buffer.subarray(0, bytesRead)
        hash = crc32(part, hash)
        await zip.append(part)
        at += bytesRead
      }
    } finally {
      await source.close()
    }
    local.writeUInt32LE(hash, 14)
    await writeAt(zip.file, local, offset)
    const record = Buffer.alloc(46 + title.length + extra.length)
    record.writeUInt32LE(0x02014b50)
    record.writeUInt16LE(45, 4)
    local.copy(record, 6, 4, 28)
    record.writeUInt16LE(extra.length, 30)
    record.writeUInt32LE(Math.min(max32, offset), 42)
    title.copy(record, 46)
    extra.copy(record, 46 + title.length)
    central.push(record)
  }
  const start = zip.size
  await zip.append(Buffer.concat(central))
  const length = zip.size - start
  if (start >= max32) {
    const end = Buffer.alloc(76)
    end.writeUInt32LE(0x06064b50)
    end.writeBigUInt64LE(44n, 4)
    end.writeUInt16LE(45, 12)
    end.writeUInt16LE(45, 14)
    end.writeBigUInt64LE(BigInt(files.length), 24)
    end.writeBigUInt64LE(BigInt(files.length), 32)
    end.writeBigUInt64LE(BigInt(length), 40)
    end.writeBigUInt64LE(BigInt(start), 48)
    end.writeUInt32LE(0x07064b50, 56)
    end.writeBigUInt64LE(BigInt(zip.size), 64)
    end.writeUInt32LE(1, 72)
    await zip.append(end)
  }
  // At most 30,000 chapters, 2 files per chapter, and one time sheet.
  const end = Buffer.alloc(22)
  end.writeUInt32LE(0x06054b50)
  end.writeUInt16LE(files.length, 8)
  end.writeUInt16LE(files.length, 10)
  end.writeUInt32LE(length, 12)
  end.writeUInt32LE(Math.min(start, max32), 16)
  await zip.append(end)
}

// A complete edition is published only after all selected volumes have passed
// the recording check. No sampling, remote requests or synthesis during export.
// Reusing frames avoids a lossy encode. Require a complete, uniform chapter
// and keep encoder delay/padding on the export clock and out of subtitle speech.
async function compatibleMp3(section, recordings, context, check) {
  if (
    context.mix ||
    context.pace !== 'raw' ||
    context.level ||
    typeof recordings.stored !== 'function'
  )
    return false
  const { encodedFrames } = require('./recording-codec.cjs')
  for (const cue of section.cues) {
    check()
    try {
      const stored = await recordings.stored(cue.current)
      if (stored.format !== 'mp3' || encodedFrames(stored.bytes).rate !== context.rate) return false
    } catch {
      return false
    }
  }
  return true
}

async function copyMp3(dst, section, recordings, context, job, check) {
  const { encodedFrames } = require('./recording-codec.cjs')
  const rows = []
  let frames = 0
  for (const cue of section.cues) {
    check()
    job.cue = cue.id
    const stored = await recordings.stored(cue.current, 'mp3')
    const block = encodedFrames(stored.bytes)
    if (block.rate !== context.rate) throw Error('原录音已变化，请重新检查后导出。')
    const start = frames + block.delay
    rows.push({ cue, start, end: start + block.frames })
    await dst.append(block.audio)
    frames += block.decoded
  }
  return { rows, frames }
}

function releaseStaged(staged) {
  return async (clip) => {
    await release(clip)
    const index = staged.indexOf(clip)
    if (index !== -1) staged.splice(index, 1)
  }
}

async function bundleExport({
  completed,
  book,
  bundle,
  format,
  context,
  job,
  check,
  exe,
  request,
  recordings,
  window,
  dialog,
  skipExtras,
  spoken,
}) {
  const { books } = await request('library', {})
  const current = books.find((b) => b.id === book)
  if (!current || (bundle === 'series' && !current.series)) throw Error('未找到当前书籍或系列。')
  const group =
    bundle === 'book'
      ? [current]
      : books
          .filter((b) => b.series === current.series && !b.hidden)
          .sort((a, b) => a.volume - b.volume || a.id - b.id)
  const title = '听墨 · ' + clean(bundle === 'book' ? current.title : current.series)
  const sections = [],
    files = [],
    folders = [],
    waves = [],
    metadata = []
  const ms = (frames) => Math.round((frames * 1000) / context.rate)
  const safe = (value) => oneLine(value).replace(/^[=+@-]/, "'$&")
  let folder,
    elapsed = 0,
    success = false
  const result = () => ({
    folder: success ? basename(folder) : null,
    written: success ? job.written : 0,
    skipped: 0,
    issues: [],
    zip: success,
    format,
    durationMs: success ? ms(elapsed) : 0,
    canceled: job.canceled,
    ...(context.mix ? { mixed: context.mix.used } : {}),
  })
  const file = async (name, write, target = files) => {
    const entry = { name, ...(await create(join(folder, name), write)) }
    target.push(entry)
    return entry
  }
  const encode = async (name, clips, b) => {
    job.phase = 'encode'
    exe ??= await findEncoder()
    await file(name, (dst) =>
      transcode({ exe, format, rate: context.rate, clips, book: b, file: dst.file, check, job }),
    )
    job.phase = 'write'
  }
  const parts = audiobookParts(context.rate, encode, releaseStaged(waves))
  try {
    job.phase = 'check'
    for (const [i, b] of group.entries()) {
      check()
      const { chapters } = await request('open', {
        book: b.id,
        chapter: 1,
        mode: 'peek',
        readOnly: true,
      })
      const ready = new Set((await request('readyChapters', { book: b.id })).chapters)
      const selected = chapters.filter((c) => !skipExtras || !c.extraReason)
      const missing = selected.filter((c) => !ready.has(c.number))
      if (missing.length)
        throw Error(
          '「' +
            b.title +
            '」第 ' +
            missing[0].number +
            ' 章等 ' +
            missing.length +
            ' 章尚未录齐，请先补齐再打包。',
        )
      if (!selected.length) continue
      const key = String(i + 1).padStart(3, '0') + ' ' + clean(b.title)
      const entry = {
        title: b.title,
        author: b.author || '',
        volume: b.volume || i + 1,
        folder: key,
        chapters: [],
      }
      metadata.push(entry)
      for (const c of selected) sections.push({ b, c, key, entry })
    }
    if (!sections.length) throw Error('当前范围没有可导出的章节。')
    job.first = 1
    job.last = job.count = sections.length
    const choice = await dialog.showOpenDialog(window(), {
      title: '选择有声书与字幕导出位置',
      properties: ['openDirectory', 'createDirectory'],
    })
    if (!choice.filePaths?.length || choice.canceled) return null
    check()
    folder = await newFolder(choice.filePaths[0], title)
    let tsv = '\ufeff卷序\t书名\t章节序号\t章节标题\t起点毫秒\t时长毫秒\t文件\r\n'
    for (const [i, { b, c, key, entry }] of sections.entries()) {
      check()
      job.phase = 'write'
      job.chapter = i + 1
      job.cue = 0
      const data = await request('open', {
        book: b.id,
        chapter: c.number,
        mode: 'peek',
        compact: true,
        readOnly: true,
      })
      if (!data.cues.length || data.cues.some((line) => !line.current))
        throw Error('本书录音已变化，请重新检查后导出。')
      job.total = data.cues.length
      if (!entry.chapters.length) {
        const sub = join(folder, key)
        await mkdir(sub)
        folders.push(sub)
        if (b.cover || b.original) {
          const { image } = await request('image', {
            book: b.id,
            slot: b.cover ? 'cover' : 'original',
          })
          if (image) {
            entry.cover = key + '/封面.jpg'
            await file(entry.cover, (dst) => dst.append(Buffer.from(image, 'base64')))
          }
        }
      }
      const stem = key + '/' + String(c.number).padStart(5, '0') + ' ' + clean(c.title)
      let name = stem + '.' + (format === 'aac' ? 'm4a' : format)
      let lines, frames, volume
      if (format === 'mp3' && (await compatibleMp3(data, recordings, context, check))) {
        await file(name, async (dst) => {
          const result = await copyMp3(dst, data, recordings, context, job, check)
          lines = result.rows
          frames = result.frames
        })
      } else {
        const clip = await file(
          stem + '.wav',
          async (dst) => {
            lines = await chapterWave(dst, data, recordings, context, job, check, b.id, c.number)
          },
          format === 'wav' ? files : waves,
        )
        clip.title = c.title
        clip.chapter = c.number
        frames = (clip.size - 44) / 2
        if (format === 'm4b') {
          volume = await parts.add(clip, b, key + '/有声书')
          name = volume.name
        } else if (format !== 'wav') {
          await encode(name, [clip], b)
          await release(waves.pop())
        }
      }
      const captions = stem + '.srt'
      await file(captions, async (dst) => {
        await dst.append('\ufeff')
        await writeRows(
          dst,
          lines,
          ({ cue, start, end }, index) =>
            String(index + 1) +
            '\r\n' +
            clock(ms(start)) +
            ' --> ' +
            clock(Math.max(ms(start) + 1, ms(end))) +
            '\r\n' +
            oneLine((spoken && cue.speech) || cue.text) +
            '\r\n\r\n',
        )
      })
      const duration = ms(elapsed + frames) - ms(elapsed)
      tsv +=
        [entry.volume, safe(b.title), c.number, safe(c.title), ms(elapsed), duration, name].join(
          '\t',
        ) + '\r\n'
      entry.chapters.push({
        number: c.number,
        title: c.title,
        startMs: ms(elapsed),
        durationMs: duration,
        audio: name,
        ...(volume ? { part: volume.part, audioStartMs: ms(volume.start) } : {}),
        captions,
      })
      elapsed += frames
      job.written++
    }
    check()
    await parts.finish()
    check()
    await file('章节.tsv', (dst) => dst.append(tsv))
    await file('书籍.json', (dst) =>
      dst.append(
        JSON.stringify(
          { series: current.series || '', books: metadata, durationMs: ms(elapsed) },
          null,
          2,
        ),
      ),
    )
    job.phase = 'zip'
    const packed = await create(join(folder, title + '.zip'), (dst) => makeZip(dst, files, check))
    success = true
    return { ...result(), ...(await completed?.(folder, [packed])) }
  } catch (e) {
    if (e instanceof Stop) return result()
    throw e
  } finally {
    for (const item of [...files, ...waves]) await release(item).catch(() => {})
    for (const path of folders) await rmdir(path).catch(() => {})
    if (!success && folder) await rmdir(folder).catch(() => {})
  }
}

// A hand-picked list never widens to its bounding range. Validate before
// opening the chooser, and copy the exact chapter numbers before any await.
function selectedChapters(chapters, first, last, bundle) {
  if (chapters === undefined) return null
  const reason = '勾选的章节已失效，请按目录顺序重新选择。'
  if (bundle || !Array.isArray(chapters) || !chapters.length || chapters.length > last - first + 1)
    throw new Error(reason)
  const numbers = Array.from(chapters)
  if (
    numbers[0] !== first ||
    numbers.at(-1) !== last ||
    numbers.some((n, i) => !Number.isSafeInteger(n) || (i > 0 && n <= numbers[i - 1]))
  )
    throw new Error(reason)
  return numbers
}

function createExporter({ request, recordings, dialog, window, completed, soundMix, soundState }) {
  let active = null
  async function run(p) {
    if (active) throw new Error('已有导出任务正在进行。')
    const {
      book,
      first,
      last,
      sampleRate = 24000,
      format = 'wav',
      subtitles = false,
      timeline = false,
      zip = false,
      pace = 'script',
      level = false,
      bundle = '',
    } = p
    if (
      ![book, first, last].every((v) => Number.isSafeInteger(v) && v > 0) ||
      first > last ||
      last > 30000 ||
      !supportedRates.has(sampleRate) ||
      !['wav', 'mp3', 'aac', 'm4b'].includes(format) ||
      !['script', 'compact', 'natural', 'relaxed', 'raw'].includes(pace) ||
      !['', 'book', 'series'].includes(bundle)
    )
      throw new Error('请选择有效的章节范围和采样率。')
    const numbers = selectedChapters(p.chapters, first, last, bundle)
    const job = (active = {
      phase: 'choose',
      chapter: first,
      first,
      last,
      count: numbers?.length ?? last - first + 1,
      cue: 0,
      total: 0,
      written: 0,
      skipped: 0,
      canceled: false,
    })
    const issues = [],
      files = []
    const staged = []
    const bookFile = format === 'm4b'
    let bookReady = false
    let folder,
      elapsed = 0,
      csvFile
    const check = () => {
      if (job.canceled) throw new Stop()
    }
    const context = { rate: sampleRate, pace, level: level === true }
    const ms = (frames) => Math.round((frames * 1000) / sampleRate)
    const file = async (name, write, to = files) => {
      const path = join(folder, name)
      const entry = { name, ...(await create(path, write)) }
      to.push(entry)
      return entry
    }
    try {
      context.mix = await prepareMix(p.mix, sampleRate, soundState, soundMix)
      let exe = ['wav', 'mp3'].includes(format) && !context.mix ? null : await findEncoder()
      if (bundle)
        return await bundleExport({
          completed,
          book,
          bundle,
          format,
          context,
          job,
          check,
          exe,
          request,
          recordings,
          window,
          dialog,
          skipExtras: p.skipExtras !== false,
          spoken: p.spoken === true,
        })
      if (numbers) {
        job.phase = 'check'
        const ready = new Set((await request('readyChapters', { book })).chapters)
        const missing = numbers.find((n) => !ready.has(n))
        if (missing) throw new Error('第 ' + missing + ' 章尚未录齐或已更改，请重新勾选。')
        if (job.canceled) return null
        job.phase = 'choose'
      }
      const firstSection = await request('open', {
        book,
        chapter: first,
        mode: 'peek',
        readOnly: true,
      })
      if (last > firstSection.chapters.length) throw new Error('结束章超出本书目录。')
      if (job.canceled) return null
      const encode = async (audio, clips, metadata = firstSection.book) => {
        exe ??= await findEncoder()
        job.phase = 'encode'
        await file(audio, (dst) =>
          transcode({
            exe,
            format,
            rate: sampleRate,
            clips,
            book: metadata,
            file: dst.file,
            check,
            job,
          }),
        )
        job.phase = 'write'
      }
      const parts = audiobookParts(sampleRate, encode, releaseStaged(staged))
      const selected = await dialog.showOpenDialog(window(), {
        title: '选择有声书导出位置',
        buttonLabel: '导出到此处',
        properties: ['openDirectory', 'createDirectory'],
      })
      if (selected.canceled || !selected.filePaths?.length) return null
      const root = selected.filePaths[0]
      const title =
        '听墨 · ' +
        clean(firstSection.book.title) +
        ' · ' +
        (numbers && numbers.length !== last - first + 1
          ? '自选 ' + numbers.length + ' 章'
          : first + (first === last ? '' : '-' + last))
      const pad = String(firstSection.chapters.length).length
      job.phase = 'write'
      for (let index = 0; index < job.count; index++) {
        const n = numbers ? numbers[index] : first + index
        job.chapter = n
        job.cue = job.total = 0
        if (job.canceled) break
        const data =
          n === first
            ? firstSection
            : await request('open', {
                book,
                chapter: n,
                mode: 'peek',
                compact: true,
                readOnly: true,
              })
        const label = firstSection.chapters[n - 1].title
        const stem = String(n).padStart(pad, '0') + ' ' + clean(label)
        const wave = stem + '.wav'
        let audio = stem + '.' + (format === 'aac' ? 'm4a' : format)
        job.total = data.cues.length
        try {
          const missing = data.cues.filter((c) => !c.current).length
          if (!job.total || missing)
            throw new Skip(missing ? '缺少 ' + missing + ' 句录音。' : '没有可用台词。')
          check()
          if (!folder) folder = await newFolder(root, title)
          let rows, frames
          if (format === 'mp3' && (await compatibleMp3(data, recordings, context, check))) {
            await file(audio, async (dst) => {
              const result = await copyMp3(dst, data, recordings, context, job, check)
              rows = result.rows
              frames = result.frames
            })
          } else {
            const clip = await file(
              wave,
              async (dst) => {
                rows = await chapterWave(dst, data, recordings, context, job, check, book, n)
              },
              format === 'wav' ? files : staged,
            )
            clip.title = label
            clip.chapter = n
            frames = (clip.size - 44) / 2
            if (bookFile) audio = (await parts.add(clip, firstSection.book, title)).name
            else if (format !== 'wav') {
              await encode(audio, [clip])
              await release(staged.pop())
            }
          }
          if (subtitles)
            await file(stem + '.srt', async (dst) => {
              await dst.append('\ufeff')
              await writeRows(
                dst,
                rows,
                ({ cue, start, end }, i) =>
                  i +
                  1 +
                  '\r\n' +
                  clock(ms(start)) +
                  ' --> ' +
                  clock(Math.max(ms(start) + 1, ms(end))) +
                  '\r\n' +
                  oneLine((p.spoken && cue.speech) || cue.text) +
                  '\r\n\r\n',
              )
            })
          if (timeline) {
            if (!csvFile) {
              const path = join(folder, '时间表.csv')
              csvFile = new Sink(await open(path, 'wx'))
              await csvFile.append(
                '\ufeff章节,章名,音频文件,句序,角色,章内起始毫秒,章内结束毫秒,累计起始毫秒,累计结束毫秒,原文起点,原文终点,原文,配音稿\r\n',
              )
            }
            await writeRows(
              csvFile,
              rows,
              ({ cue, start, end }) =>
                [
                  n,
                  csv(label),
                  csv(audio),
                  cue.id,
                  csv(cue.role),
                  ms(start),
                  ms(end),
                  ms(elapsed + start),
                  ms(elapsed + end),
                  cue.start,
                  cue.end,
                  csv(cue.text),
                  csv(cue.speech || cue.text),
                ].join(',') + '\r\n',
            )
          }
          elapsed += frames
          job.written++
        } catch (e) {
          if (e instanceof Stop) break
          if (!(e instanceof Skip)) throw e
          job.skipped++
          if (issues.length < 30) issues.push('第 ' + n + ' 章 · ' + e.message)
          if (bookFile) break
        }
      }
      if (csvFile) {
        await csvFile.file.sync()
        files.push({
          name: '时间表.csv',
          ...(await identify(csvFile.file, join(folder, '时间表.csv'))),
        })
        await csvFile.file.close()
        csvFile = null
      }
      if (bookFile) {
        if (!job.skipped && !job.canceled) {
          try {
            await parts.finish()
            bookReady = true
          } catch (e) {
            if (!(e instanceof Stop)) throw e
          }
        }
        if (!bookReady) {
          for (const item of files) await release(item)
          files.length = 0
          job.written = 0
          elapsed = 0
        }
      }
      while (staged.length) await release(staged.pop())
      if (!files.length && folder) {
        await rmdir(folder)
        folder = null
      }
      let packed = false,
        archive
      if (zip && files.length && !job.canceled) {
        job.phase = 'zip'
        try {
          archive = await create(join(folder, title + '.zip'), (dst) => makeZip(dst, files, check))
          packed = true
          for (const item of files) await release(item)
        } catch (e) {
          if (!(e instanceof Stop)) throw e
        }
      }
      return {
        ...(folder && job.written
          ? await completed?.(
              folder,
              packed ? [archive] : files.filter((f) => /\.(wav|m4a|m4b|mp3)$/i.test(f.path)),
            )
          : {}),
        folder: folder ? basename(folder) : null,
        written: job.written,
        skipped: job.skipped,
        canceled: job.canceled,
        zip: packed,
        format,
        issues,
        durationMs: ms(elapsed),
        ...(context.mix ? { mixed: context.mix.used } : {}),
      }
    } finally {
      if (csvFile) await csvFile.file.close().catch(() => {})
      while (staged.length) await release(staged.pop()).catch(() => {})
      if (bookFile && !bookReady) {
        for (const item of files) await release(item).catch(() => {})
      }
      if (folder && (!job.written || (bookFile && !bookReady))) await rmdir(folder).catch(() => {})
      active = null
    }
  }
  return {
    run,
    mixOptions: async () => mixOptions(await soundState?.()),
    get busy() {
      return !!active
    },
    status() {
      if (!active) return null
      const copy = { ...active }
      delete copy.stopEncoder
      return copy
    },
    cancel() {
      if (active) {
        active.canceled = true
        active.stopEncoder?.()
      }
      return !!active
    },
  }
}

module.exports = { createExporter }
