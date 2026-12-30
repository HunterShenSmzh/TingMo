'use strict'

const { randomUUID } = require('node:crypto')
const { lstat, opendir, readFile, rename, statfs, writeFile } = require('node:fs/promises')
const { join } = require('node:path')
const { AudioMaintenance } = require('./audio-maintenance.cjs')
const { AudioCompression } = require('./audio-compression.cjs')
const { validUndatedRead } = require('./stats-history.cjs')

const dayKey = (date) =>
  [date.getFullYear(), date.getMonth() + 1, date.getDate()]
    .map((v) => String(v).padStart(2, '0'))
    .join('-')
const validId = (id) => Number.isSafeInteger(id) && id > 0
const isDay = (day) =>
  /^\d{4}-\d{2}-\d{2}$/.test(day) && dayKey(new Date(day + 'T12:00:00')) === day

function accumulate(days, activity, from, until) {
  // Drop time while the computer was asleep or no renderer heartbeat was received.
  if (!activity || until <= from || until - from > 30000) return false
  const date = new Date(from)
  const key = dayKey(date)
  date.setHours(24, 0, 0, 0)
  const boundary = Math.min(until, date.getTime())
  const byBook = (days[key] ??= {})
  const times = (byBook[activity.book] ??= [0, 0])
  times[activity.kind === 'read' ? 0 : 1] += boundary - from
  if (until > boundary) accumulate(days, activity, boundary, until)
  return true
}

function report(days, date, book) {
  const end = new Date(date + 'T12:00:00')
  return Array.from({ length: 7 }, (_, index) => {
    const day = new Date(end)
    day.setDate(day.getDate() + index - 6)
    const key = dayKey(day)
    const entry = days[key] || {}
    let read = 0,
      listen = 0
    const selected = book ? [entry[book] || [0, 0]] : Object.values(entry)
    for (const [a, b] of selected) {
      read += a
      listen += b
    }
    return { date: key, read, listen }
  })
}

async function stat(path) {
  try {
    return await lstat(path)
  } catch (error) {
    if (error.code !== 'ENOENT') throw error
    return null
  }
}
async function bytes(path) {
  const s = await stat(path)
  return s?.isFile() ? s.size : 0
}

async function inventory(directory) {
  const folder = join(directory, 'recordings')
  const files = new Map()
  let total = 0
  if ((await stat(folder))?.isDirectory()) {
    for await (const item of await opendir(folder)) {
      if (!item.isFile() || !/^[a-f0-9]{64}\.(wav|mp3)$/.test(item.name)) continue
      const size = await bytes(join(folder, item.name))
      if (size) files.set(item.name.slice(0, -4), size)
      total += size
    }
  }
  return { files, total }
}

async function loadDays(path) {
  const info = await stat(path)
  if (!info) return { days: {} }
  const invalid = new Error('无法读取本机使用统计，原记录已保留。')
  if (!info.isFile()) throw invalid
  let data
  try {
    data = JSON.parse(await readFile(path, 'utf8'))
  } catch {
    throw invalid
  }
  if (
    data?.version !== 1 ||
    !data.days ||
    typeof data.days !== 'object' ||
    Array.isArray(data.days) ||
    !validUndatedRead(data.undatedRead)
  )
    throw invalid
  for (const [day, records] of Object.entries(data.days)) {
    if (!isDay(day) || !records || typeof records !== 'object' || Array.isArray(records))
      throw invalid
    for (const [book, times] of Object.entries(records)) {
      if (
        !validId(Number(book)) ||
        !Array.isArray(times) ||
        times.length !== 2 ||
        !times.every((n) => Number.isSafeInteger(n) && n >= 0)
      )
        throw invalid
    }
  }
  return { days: data.days, undatedRead: data.undatedRead }
}

// Only local calendar days, numeric book IDs and elapsed milliseconds are persisted.
// No app-wide tracking, titles, text, service requests or credentials are recorded.
class UsageStats {
  constructor(directory, request, now = Date.now, audio) {
    this.directory = directory
    this.path = join(directory, 'usage.json')
    this.request = request
    this.now = now
    this.pending = Promise.resolve()
    this.saved = 0
    if (audio) {
      this.audio = new AudioMaintenance(request, audio)
      this.compression = this.audio.compression = new AudioCompression(this.audio)
    }
  }

  get busy() {
    return !!(this.audio?.job || this.compression?.job)
  }

  async produce(p, run) {
    if (!this.compression) return run(p)
    return this.compression.produced(p, run)
  }

  async update(now, activity, force) {
    if (!this.days) {
      const data = await loadDays(this.path)
      this.days = data.days
      this.undatedRead = data.undatedRead
    }
    if (accumulate(this.days, this.activity, this.since, now)) this.dirty = true
    this.since = now
    this.activity = activity
    if (this.dirty && (force || now - this.saved >= 30000)) {
      const tmp = this.path + '.' + randomUUID() + '.tmp'
      await writeFile(
        tmp,
        JSON.stringify({ version: 1, days: this.days, undatedRead: this.undatedRead }),
        {
          flag: 'wx',
          mode: 0o600,
          flush: true,
        },
      )
      await rename(tmp, this.path)
      this.saved = now
      this.dirty = false
    }
  }

  async storage(book, refresh, capacity) {
    const { versions, cues } = await this.request('recordingStats', { book })
    const now = this.now()
    // A take can appear between two visits to Settings. Refresh immediately on directory
    // changes, including the first recording made after a visit to an empty library.
    const modified = (await stat(join(this.directory, 'recordings')))?.mtimeMs
    const cached =
      this.files && !refresh && now - this.scanned < 60000 && modified === this.modified
    if (cached) {
      const previous = await this.files
      refresh = versions.some((v) => !previous.files.has(v))
    }
    if (!cached || refresh) {
      this.scanned = now
      this.modified = modified
      const pending = inventory(this.directory)
      this.files = pending
      pending.catch(() => {
        if (this.files === pending) this.files = null
      })
    }
    const { files, total } = await this.files
    let recordingBytes = 0,
      missing = 0
    for (const version of new Set(versions)) {
      if (files.has(version)) recordingBytes += files.get(version)
      else missing++
    }
    let database = 0
    for (const suffix of ['', '-wal', '-shm', '-journal'])
      database += await bytes(join(this.directory, 'library.sqlite' + suffix))
    const result = { database, total, recordingBytes, cues, missing }
    if (this.compression) {
      // Older runtimes return only copies. Keep the existing totals available
      // when the optional duration and series projection is not yet installed.
      const { copies, storage } = await this.compression.request('copies', {
        book,
        storage: !!book && capacity === true,
      })
      const held = new Set(versions)
      result.copyBytes = 0
      for (const [, mp3] of copies) {
        if (!held.has(mp3)) {
          result.copyBytes += files.get(mp3) || 0
          held.add(mp3)
        }
      }
      if (storage) {
        result.durationMs = result.remainingMs = result.unmeasured = 0
        for (const [version, duration, remaining, unknown] of storage.durations) {
          if (!files.has(version)) continue
          result.durationMs += duration
          result.remainingMs += remaining
          result.unmeasured += unknown
        }
        if (storage.siblings) {
          result.seriesBytes = recordingBytes + result.copyBytes
          for (const version of storage.siblings) {
            if (!held.has(version)) result.seriesBytes += files.get(version) || 0
            held.add(version)
          }
        }
      }
    }
    return result
  }

  async call({
    action,
    kind,
    book,
    date,
    refresh,
    history,
    capacity,
    mode,
    first,
    last,
    older,
    flags,
    seq,
    all,
    chapter,
    selection,
    release,
    enabled,
  }) {
    if (this.closing) return null
    if (book != null && !validId(book)) throw new Error('请选择有效的书籍。')
    if (this.compression) {
      const encoder = this.compression
      if (action === 'playbackChapter') {
        encoder.hold({ book, chapter })
        return null
      }
      if (action === 'compressionPlan') return encoder.preview(book)
      if (action === 'cancelAutomaticCompression') return encoder.cancelAutomatic()
      if (action === 'compressionSync') {
        const result = await encoder.resume(enabled)
        const changed = [...encoder.changed.values()]
        encoder.changed.clear()
        if (changed.length) this.files = null
        return { ...result, changed }
      }
      if (action === 'compressChapters') {
        try {
          return await encoder.run(book, selection, release)
        } finally {
          this.files = null
        }
      }
      if (encoder.job && (action === 'maintenanceStatus' || action === 'cancelMaintenance')) {
        if (action === 'cancelMaintenance') encoder.job.cancelled = true
        return { ...encoder.job }
      }
    }
    if (action === 'maintenanceStatus' || action === 'cancelMaintenance')
      return this.audio?.status(action === 'cancelMaintenance') || null
    if (action === 'maintain' && this.audio) {
      try {
        return await this.audio.run(mode, book, first, last, older)
      } finally {
        this.files = null
      }
    }
    if (action === 'listeningPoints' && book)
      return this.request('manageAudio', { action: 'points', book, flags: flags === true })
    if (action === 'removePoint' && book && validId(seq))
      return this.request('manageAudio', { action: 'removePoint', book, seq, all: all === true })
    if (action === 'storage') {
      const result = await this.storage(book, refresh === true, capacity)
      if (capacity === true)
        result.available = await statfs(this.directory)
          .then(({ bavail, bsize }) => bavail * bsize)
          .catch(() => null)
      return result
    }
    const now = this.now()
    const run = async () => {
      if (action === 'activity') {
        if (kind != null && (!book || !['read', 'listen'].includes(kind)))
          throw new Error('无效的统计状态。')
        await this.update(now, kind ? { book, kind } : null, false)
        return null
      }
      if (action !== 'summary') throw new Error('不支持的统计操作。')
      const today = dayKey(new Date(now))
      if (date != null && (typeof date !== 'string' || !isDay(date))) throw new Error('日期无效。')
      await this.update(now, this.activity, true)
      const undatedRead = book
        ? this.undatedRead?.[book] || 0
        : Object.values(this.undatedRead || {}).reduce((sum, ms) => sum + ms, 0)
      let readMs = undatedRead,
        listenMs = 0
      const rows = []
      for (const [date, entry] of Object.entries(this.days)) {
        let read = 0,
          listen = 0
        for (const [r, l] of book ? [entry[book] || [0, 0]] : Object.values(entry)) {
          read += r
          listen += l
        }
        readMs += read
        listenMs += listen
        if (history === true && (read || listen)) rows.push({ date, read, listen })
      }
      return {
        today,
        days: report(this.days, date || today, book),
        readMs,
        listenMs,
        ...(history === true ? { history: rows } : {}),
        ...(history === true && undatedRead ? { undatedRead } : {}),
      }
    }
    const task = this.pending.then(run, run)
    this.pending = task.catch(() => {})
    return task
  }

  async close() {
    // A damaged statistics file should neither be replaced nor prevent exit.
    if (this.busy) throw new Error('录音管理进行中，请先停止或等操作完成。')
    this.closing = true
    const now = this.now()
    await this.pending
    if (this.days) await this.update(now, null, true).catch(() => {})
  }
}

module.exports = { UsageStats }
