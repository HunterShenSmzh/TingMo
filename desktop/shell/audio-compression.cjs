'use strict'

const { unlink, statfs } = require('node:fs/promises')
const { waveInfo } = require('./recordings.cjs')
const { folder, stat, sameFile, requireSafe, size, versionId } = require('./audio-maintenance.cjs')

const { silentClip } = require('../ui/audio-level.mjs')
const id = (n) => Number.isSafeInteger(n) && n > 0
const scope = ({ book, chapter }) => ({ book, chapter })
const key = (row) => row.book + '/' + row.chapter
const safeTitle = (s) =>
  String(s)
    .replace(/[\p{Cc}\p{Cf}]/gu, ' ')
    .slice(0, 120)

function validate(row) {
  requireSafe(
    id(row.book) &&
      id(row.chapter) &&
      versionId.test(row.revision) &&
      Array.isArray(row.items) &&
      row.items.length > 0 &&
      row.items.every(
        ([src, ms, copy]) =>
          versionId.test(src) &&
          (ms === null || (Number.isSafeInteger(ms) && ms >= 0)) &&
          (copy == null || versionId.test(copy)),
      ),
    '章节录音索引异常。',
  )
  return row
}

function describe(row, files, counted = new Set()) {
  let bytes = 0,
    extra = 0,
    copies = 0,
    count = 0
  for (const [source, ms, copy] of validate(row).items) {
    if (silentClip(source)) continue
    const item = files.get(source)
    if (!item) return null
    if (item.format !== 'wav') continue
    count++
    const exists = copy && files.get(copy)?.format === 'mp3'
    if (exists) copies++
    if (counted.has(source)) continue
    counted.add(source)
    bytes += item.size
    if (!exists) extra += ms == null ? Math.ceil(item.size / 4) : Math.ceil(ms * 12 + 1100)
  }
  return count
    ? { ...scope(row), title: row.title, bookTitle: row.bookTitle, count, copies, bytes, extra }
    : null
}

function confirm(rows, files, release) {
  const seen = new Set()
  let bytes = 0,
    extra = 0
  const titles = new Map()
  for (const row of rows) {
    const p = describe(row, files, seen)
    bytes += p.bytes
    extra += p.extra
    const item = titles.get(p.book) || { title: safeTitle(p.bookTitle), chapters: [] }
    item.chapters.push(p.chapter)
    titles.set(p.book, item)
  }
  const detail = [...titles.values()]
    .slice(0, 8)
    .map(
      ({ title, chapters }) =>
        '《' +
        title +
        '》 第 ' +
        chapters.slice(0, 10).join('、') +
        (chapters.length > 10 ? ' 等 ' + chapters.length + ' 章' : ' 章'),
    )
  if (titles.size > 8) detail.push('另有 ' + (titles.size - 8) + ' 本书')
  detail.push('本机转为 96 kbps 单声道 MP3。已有副本将先重新校验，不重复编码。')
  detail.push(
    release
      ? '换用有损 MP3 后会永久删除没有其他引用的 WAV，无法撤销。保留共用文件和上一版。正在播放或暂停的章节将在切章或停止后切换。预计最多释放 ' +
          size(Math.max(0, bytes - extra)) +
          '，建议先备份。'
      : '保留 WAV 用于播放，预计额外占用 ' + size(extra) + '。副本不重复写入备份。',
  )
  return {
    title: '压缩录音',
    type: release ? 'warning' : 'question',
    message: '处理 ' + titles.size + ' 本书、' + rows.length + ' 个章节？',
    detail: detail.join('\n'),
    defaultId: 0,
    cancelId: 0,
    noLink: true,
    buttons: ['取消', release ? '换用 MP3 并删除独用原音' : '保留原音并生成副本'],
  }
}

function newJob(auto = false) {
  return {
    mode: 'compress',
    automatic: auto,
    phase: '正在核对章节…',
    total: 0,
    done: 0,
    changed: 0,
    written: 0,
    reused: 0,
    deferred: 0,
    removed: 0,
    saved: 0,
    skipped: 0,
    cancellable: true,
    cancelled: false,
  }
}

class AudioCompression {
  constructor(audio) {
    this.audio = audio
    this.records = audio.recordings
    this.changed = new Map()
  }
  request(operation, p = {}) {
    return this.audio.request('manageAudio', { action: 'compression', operation, ...p })
  }
  get busy() {
    return !!this.job || !!this.audio.job || !!this.records.maintenance || this.audio.inUse()
  }
  hold(p) {
    this.active = id(p.book) && id(p.chapter) ? key(p) : null
  }
  async preview(book) {
    const { chapters } = await this.request('plan', { book })
    const tree = await folder(this.audio.directory)
    const files = tree ? await this.audio.collect({}) : new Map()
    const available = tree
      ? await statfs(this.audio.directory)
          .then((s) => s.bavail * s.bsize)
          .catch(() => null)
      : null
    return { chapters: chapters.map((row) => describe(row, files)).filter(Boolean), available }
  }
  async run(book, selection, release) {
    requireSafe(!this.busy, '请先等待录音整理、备份或导出完成。')
    requireSafe(
      Array.isArray(selection) &&
        selection.length > 0 &&
        selection.length <= 100000 &&
        selection.every((r) => id(r?.book) && id(r.chapter) && (!book || book === r.book)),
      '请选择要压缩的章节。',
    )
    const wanted = new Set(selection.map(key))
    const job = (this.job = newJob())
    try {
      const { chapters } = await this.request('plan', { book })
      const tree = await folder(this.audio.directory)
      const files = tree ? await this.audio.collect(job) : new Map()
      const selected = chapters.filter((r) => wanted.has(key(r)) && describe(r, files))
      if (job.cancelled) return job
      requireSafe(selected.length === wanted.size, '章节或录音已变动，请重新选择。')
      job.total = selected.length
      job.phase = '等待确认…'
      const answer = await this.audio.dialog.showMessageBox(
        this.audio.window(),
        confirm(selected, files, release === true),
      )
      if (answer.response !== 1 || job.cancelled) {
        job.cancelled = true
        return job
      }
      const cache = new Map()
      for (const row of selected) {
        if (job.cancelled) break
        job.phase = '第 ' + row.chapter + ' 章 · 校验与压缩'
        await this.chapter(row, release === true, false, job, cache)
        if (!job.cancelled) job.done++
      }
      return job
    } finally {
      this.job = null
    }
  }
  async chapter(row, release, automatic, job, cache = new Map()) {
    validate(row)
    const records = this.records
    const tree = await folder(this.audio.directory)
    requireSafe(tree, '找不到录音目录，原音未更改。')
    const unchanged = async () => {
      const current = await folder(this.audio.directory)
      requireSafe(current && current.dev === tree.dev && current.ino === tree.ino)
    }
    const files = new Map(),
      changes = []
    const mark = async (version, format) => {
      const path = records.file(version, format)
      const info = await stat(path)
      requireSafe(info?.isFile() && info.nlink === 1n, '录音文件缺失或不支持，请检查本章原音。')
      files.set(version, { path, info })
    }
    for (const [source, , known] of row.items) {
      if (job.cancelled) return
      if (silentClip(source)) continue
      const original = await records.stored(source)
      if (original.format === 'mp3') continue
      await mark(source, 'wav')
      const before = waveInfo(original.bytes)
      let copy = cache.get(source) || known
      if (copy) {
        try {
          await records.stored(copy, 'mp3')
        } catch (e) {
          if (e.code !== 'ENOENT') throw new Error('已有副本未通过校验，已保留本章原音。')
          copy = null
        }
      }
      if (copy) job.reused++
      else {
        await unchanged()
        const result = await records.compress(original.bytes)
        if (!result) {
          job.skipped++
          continue
        }
        copy = result.version
        requireSafe(versionId.test(copy) && copy !== source)
        job.written++
      }
      // Reopen by its content hash, then decode the actual persisted data. Verify
      // a reused copy exactly like a new one, including the duration after padding.
      await mark(copy, 'mp3')
      const after = waveInfo(await records.read(copy))
      requireSafe(
        Math.abs(after.frames / after.sampleRate - before.frames / before.sampleRate) <= 0.002,
        'MP3 时长校验失败，已保留本章原音。',
      )
      if (!cache.has(source) && !known) job.saved -= Number(files.get(copy).info.size)
      cache.set(source, copy)
      changes.push([source, copy, Math.round((after.frames * 1000) / after.sampleRate)])
    }
    if (job.cancelled) return
    await unchanged()
    for (const { path, info } of files.values()) requireSafe(sameFile(info, await stat(path)))
    if (job.cancelled) return
    const defer = this.active === key(row) || records.jobs.size > 0 || this.audio.inUse()
    const mode = !release ? 'keep' : defer ? 'defer' : 'switch'
    // A chapter being listened to can keep reading its WAVs during encoding.
    // Hold the global write lock only for the short commit and reference cleanup.
    const switching = mode === 'switch' && changes.length > 0
    let unlock
    if (switching) {
      records.maintenance = true
      records.switching = new Promise((resolve) => {
        unlock = resolve
      })
    }
    try {
      const state = await this.request('commit', {
        ...scope(row),
        revision: row.revision,
        changes,
        mode,
        automatic,
      })
      const replaced = new Map()
      if (mode === 'defer' && changes.length) job.deferred++
      if (!switching) return replaced
      requireSafe(
        Number.isSafeInteger(state.changed) && state.changed > 0 && Array.isArray(state.remove),
      )
      job.changed += state.changed
      this.changed.set(key(row), scope(row))
      for (const [source, target] of changes) replaced.set(source, target)
      for (const source of new Set(state.remove)) {
        requireSafe(replaced.has(source))
        const { path, info } = files.get(source)
        await unchanged()
        if (!sameFile(info, await stat(path))) {
          job.skipped++
          continue
        }
        try {
          await unlink(path)
          job.removed++
          job.saved += Number(info.size)
        } catch {
          job.skipped++
        }
      }
      return replaced
    } finally {
      if (switching) {
        records.maintenance = false
        records.switching = null
        unlock()
      }
    }
  }
  async produced(p, run) {
    if (this.records.switching) await this.records.switching
    if (p.mp3 !== true) return run(p)
    const generation = this.generation || 0
    const result = await run({ ...p, mp3: false, mp3Deferred: true })
    // A cache hit from playback must never convert an old chapter by surprise.
    if (
      !result ||
      (!result.items && result.durationMs == null) ||
      generation !== (this.generation || 0)
    )
      return result
    try {
      const { plan } = await this.request('enqueue', scope(p))
      if (!plan || this.busy) return result
      const job = (this.job = newJob(true))
      if (this.active === key(plan)) {
        // Serving the final missing line must not wait for a full chapter of
        // encodes. The durable pending row already exists if this process exits.
        this.background = this.chapter(plan, true, true, job)
          .catch(() => {})
          .finally(() => {
            this.job = null
            this.background = null
          })
        return result
      }
      try {
        const replaced = await this.chapter(plan, true, true, job)
        for (const take of result.items || [result]) {
          if (replaced?.has(take.current)) take.current = replaced.get(take.current)
        }
      } finally {
        this.job = null
      }
    } catch {
      // The paid take is already committed. Never turn a codec failure into
      // another synthesis attempt or lose a usable recording.
      for (const take of result.items || [result]) take.fallback = true
    }
    return result
  }
  async cancelAutomatic() {
    this.generation = (this.generation || 0) + 1
    if (this.job?.automatic && !this.job.manual) this.job.cancelled = true
    await this.request('pending', { enabled: false })
    return null
  }
  async resume(enabled) {
    if (this.busy) return { busy: true }
    const job = (this.job = newJob(true))
    let failed = 0
    try {
      const { pending } = await this.request('pending', { enabled: enabled === true })
      for (const entry of pending) {
        if (job.cancelled || this.audio.inUse() || this.records.jobs.size)
          return { busy: true, failed }
        if (this.active === key(entry)) continue
        try {
          job.manual = !entry.automatic
          const { plan } = await this.request('resume', entry)
          if (plan) await this.chapter(plan, true, entry.automatic, job)
        } catch {
          failed++
        }
      }
      return { failed, deferred: job.deferred, remaining: pending.length }
    } finally {
      this.job = null
    }
  }
}
module.exports = { AudioCompression }
