'use strict'

const { lstat, opendir, unlink } = require('node:fs/promises')
const { join, parse, resolve, sep } = require('node:path')
const { waveInfo } = require('./recordings.cjs')
const { silentClip } = require('../ui/audio-level.mjs')

const versionId = /^[a-f0-9]{64}$/
const validCount = (n) => Number.isSafeInteger(n) && n >= 0
const labels = {
  compress: '压缩录音',
  clean: '清理无引用文件',
  clear: '清空本书音频',
  range: '清理所选录音',
}

function requireSafe(ok, message = '录音目录已变化，已停止管理。') {
  if (!ok) throw new Error(message)
}
function size(n) {
  if (!n) return '0 B'
  if (n < 1024) return n + ' B'
  if (n < 1024 ** 2) return (n / 1024).toFixed(1) + ' KiB'
  if (n < 1024 ** 3) return (n / 1024 ** 2).toFixed(1) + ' MiB'
  return (n / 1024 ** 3).toFixed(2) + ' GiB'
}

async function stat(path) {
  try {
    return await lstat(path, { bigint: true })
  } catch (error) {
    if (error.code === 'ENOENT') return null
    throw error
  }
}

// Stop at the first link. Never walk a subtree, and do not follow a replaced or
// redirected recordings directory during a long batch.
async function folder(path) {
  let next = parse(path).root,
    part
  for (const name of path.slice(next.length).split(sep)) {
    next = join(next, name)
    part = await stat(next)
    if (!part) return null
    requireSafe(
      part.isDirectory() && !part.isSymbolicLink(),
      '录音路径包含链接或不是目录，无法管理。',
    )
  }
  return part
}

function sameFile(before, after) {
  return (
    after?.isFile() &&
    after.nlink === 1n &&
    ['dev', 'ino', 'size', 'mtimeNs', 'ctimeNs'].every((key) => before[key] === after[key])
  )
}

function references(rows) {
  const index = new Map()
  const invalid = '录音索引异常，未执行清理。'
  requireSafe(Array.isArray(rows), invalid)
  for (const row of rows) {
    requireSafe(Array.isArray(row) && row.length === 5, invalid)
    const [version, current, previous, outside, ms] = row
    requireSafe(
      typeof version === 'string' &&
        versionId.test(version) &&
        !index.has(version) &&
        [current, previous, outside].every(validCount) &&
        current + previous + outside > 0 &&
        (ms === null || validCount(ms)),
      invalid,
    )
    index.set(version, { current, previous, outside, ms })
  }
  return index
}

// Optional MP3 copies are live as long as any chapter or previous take references
// their original WAV. A shared MP3 can also be the active take elsewhere.
function retainedCopies(index, pairs = []) {
  const protectedVersions = new Set()
  requireSafe(Array.isArray(pairs))
  for (const pair of pairs) {
    requireSafe(
      Array.isArray(pair) &&
        pair.length === 2 &&
        pair.every((v) => typeof v === 'string' && versionId.test(v)),
    )
    const [source, target] = pair
    const ref = index.get(source)
    if (!ref) continue
    const active = index.get(target)
    // For a clear operation selected-only copies can be removed alongside their WAV.
    // No copy increases the number of recorded cues shown in a confirmation.
    if (!active) index.set(target, { outside: ref.outside, current: 0, previous: 0, ms: null })
    else if (ref.outside) active.outside += ref.outside
    protectedVersions.add(target)
  }
  return protectedVersions
}

function confirmOptions(job, title, estimate) {
  const scope = title
    ? '《' + title.replace(/[\p{Cc}\p{Cf}]/gu, ' ').slice(0, 160) + '》'
    : '全库（含已移出的书籍）'
  const lines = [scope]
  if (job.mode === 'range') lines.push('第 ' + job.first + ' 至 ' + job.last + ' 章')
  if (job.mode === 'compress') {
    lines.push(
      '将 ' + job.total + ' 个当前 WAV 转为 96 kbps 单声道 MP3。播放和编辑 MP3 需本机 FFmpeg。',
    )
    lines.push(
      '有损压缩。每个文件转码及回读校验成功后永久删除对应原音。上一版和范围之外共用的录音会保留。取消后保留已完成的更改。',
    )
  } else if (job.older) {
    lines.push(
      '移除 ' +
        job.cues +
        ' 句重配前的上一版音频及其台本快照。保留当前录音、当前台本和其他地方仍在使用的文件。此操作无法撤销。',
    )
  } else if (job.mode === 'clear' || job.mode === 'range') {
    lines.push(
      '清空 ' +
        job.cues +
        ' 句的当前及上一版录音。仅删除所选范围独用的文件，其他章节和书籍共用的文件会保留。',
    )
    lines.push(
      '原文、台本、角色和读听位置保留，收听从所在句开头恢复。再次合成可能产生费用。确认后无法撤销。',
    )
  } else {
    lines.push(
      '永久删除 ' + job.total + ' 个全库均未引用的录音文件。所有书的当前录音和上一版均保留。',
    )
  }
  lines.push('预计释放约 ' + size(estimate) + '，以实际结果为准。建议先备份。')
  return {
    type: 'warning',
    title: '录音管理',
    message: (job.older ? '仅清理上一版录音' : labels[job.mode]) + '？',
    detail: lines.join('\n\n'),
    defaultId: 0,
    cancelId: 0,
    noLink: true,
    buttons: [
      '取消',
      job.older ? '清理上一版' : job.mode === 'compress' ? '压缩并删除原音' : labels[job.mode],
    ],
  }
}

class AudioMaintenance {
  constructor(request, { recordings, window, dialog, busy }) {
    this.directory = resolve(recordings.directory)
    this.recordings = recordings
    this.request = request
    this.window = window
    this.dialog = dialog
    this.inUse = busy
  }

  status(cancel = false) {
    const job = this.job
    if (!job) return null
    if (cancel && job.cancellable) job.cancelled = true
    return { ...job }
  }

  async run(mode, book, first, last, older) {
    requireSafe(typeof mode === 'string' && Object.hasOwn(labels, mode), '不支持的录音管理操作。')
    requireSafe(book == null || (Number.isSafeInteger(book) && book > 0), '请选择有效的书籍。')
    const clearing = mode === 'clear' || mode === 'range'
    requireSafe(!clearing || book, '请先选择要清空录音的单本书籍。')
    const range = mode === 'range' ? { first, last, older } : {}
    if (mode === 'range')
      requireSafe(
        validCount(first) &&
          first > 0 &&
          validCount(last) &&
          last >= first &&
          last <= 2147483647 &&
          typeof older === 'boolean',
        '请选择有效的章节范围及清理方式。',
      )
    requireSafe(mode !== 'clean' || book == null, '无引用文件需要按全库检查。')
    const records = this.recordings
    requireSafe(
      !this.job &&
        !this.compression?.job &&
        !records.maintenance &&
        !records.jobs.size &&
        !this.inUse(),
      '请等播放、制作、备份和导出任务结束后再管理录音。',
    )
    records.maintenance = true
    const job = (this.job = {
      mode,
      ...range,
      phase: '正在核对全库引用…',
      total: 0,
      done: 0,
      changed: 0,
      saved: 0,
      removed: 0,
      skipped: 0,
      cancellable: true,
      cancelled: false,
      cues: 0,
    })
    try {
      const scan = await this.request('manageAudio', { action: 'scan', book, ...range })
      const refs = references(scan.entries)
      const copies = retainedCopies(refs, scan.copies)
      if (book)
        requireSafe(typeof scan.title === 'string' && scan.title.trim(), '没有找到所选书籍。')
      if (clearing) requireSafe(typeof scan.revision === 'string' && versionId.test(scan.revision))
      for (const ref of refs.values()) job.cues += job.older ? ref.previous : ref.current
      const tree = await folder(this.directory)
      const files = tree ? await this.collect(job) : new Map()
      if (job.cancelled) return job
      const selected = []
      let estimate = 0
      for (const item of files.values()) {
        if (job.cancelled) return job
        const ref = refs.get(item.version)
        if (mode === 'clean' ? !!ref : !ref || ref.outside) continue
        if (
          mode === 'compress' &&
          (item.format !== 'wav' || !ref.current || ref.previous || silentClip(item.version))
        )
          continue
        let saving = item.size
        if (mode === 'compress') {
          let ms = ref.ms
          if (ms == null) {
            // Legacy libraries may not have a recording length yet.
            try {
              const info = waveInfo((await records.stored(item.version, 'wav')).bytes)
              ms = Math.round((1000 * info.frames) / info.sampleRate)
            } catch {
              job.skipped++
              continue
            }
          }
          saving -= Math.ceil(ms * 12 + 1100)
        }
        selected.push(item)
        estimate += Math.max(0, saving)
      }
      job.total = selected.length
      if (job.cancelled || (clearing ? !job.cues : !job.total)) return job
      job.phase = '等待确认…'
      const answer = await this.dialog.showMessageBox(
        this.window(),
        confirmOptions(job, scan.title, estimate),
      )
      if (answer.response !== 1 || job.cancelled) {
        job.cancelled = true
        return job
      }
      requireSafe(!records.jobs.size && !this.inUse(), '录音正在使用，已停止管理。')
      if (clearing) {
        job.cancellable = false
        job.phase = '正在更新录音索引…'
        const state = await this.request('manageAudio', {
          action: 'clear',
          book,
          ...range,
          revision: scan.revision,
        })
        requireSafe(state.changed === job.cues, '录音索引已变化，未删除文件。')
        job.changed = state.changed
      }
      let live
      if (mode !== 'compress') {
        // Re-read ALL references after the confirmation and any database change.
        const state = await this.request('recordingStats', {})
        requireSafe(
          Array.isArray(state.versions) &&
            state.versions.every((v) => typeof v === 'string' && versionId.test(v)),
        )
        live = new Set(state.versions)
        if (copies.size) {
          const next = await this.request('manageAudio', {
            action: 'compression',
            operation: 'copies',
          })
          for (const [, mp3] of next.copies) live.add(mp3)
        }
      }
      job.phase = mode === 'compress' ? '正在压缩并校验…' : '正在核对并清理文件…'
      for (const item of selected) {
        if (job.cancelled) break
        if (live?.has(item.version)) job.skipped++
        else await this.process(job, item, refs.get(item.version), book, files, tree)
        job.done++
      }
      return job
    } finally {
      records.maintenance = false
      this.job = null
    }
  }

  async planRemoval(scan) {
    const refs = references(scan.entries)
    retainedCopies(refs, scan.copies)
    const candidates = new Set()
    for (const [id, ref] of refs) if (!ref.outside) candidates.add(id)
    const tree = candidates.size && (await folder(this.directory))
    const files = tree ? await this.collect({}, candidates) : new Map()
    const estimate = [...files.values()].reduce((sum, file) => sum + file.size, 0)
    return { files, tree, estimate }
  }

  // Only the intersection of the confirmed files and the selection at commit
  // may be deleted. Recheck the surviving library as well, including MP3 copies.
  async finishRemoval(plan, committed) {
    const job = { mode: 'clean', saved: 0, removed: 0, skipped: 0 }
    if (!plan?.files.size) return job
    const selected = references(committed.entries)
    retainedCopies(selected, committed.copies)
    const after = await this.request('manageAudio', { action: 'scan' })
    const live = references(after.entries)
    retainedCopies(live, after.copies)
    for (const [id, file] of plan.files) {
      if (live.has(id) || selected.get(id)?.outside !== 0) {
        job.skipped++
        continue
      }
      await this.process(job, file, null, null, plan.files, plan.tree)
    }
    return job
  }

  async collect(job, wanted) {
    const files = new Map()
    const conflicts = new Set()
    for await (const entry of await opendir(this.directory)) {
      if (job.cancelled) break
      const parts = /^([a-f0-9]{64})\.(wav|mp3)$/.exec(entry.name)
      if (!parts || !entry.isFile()) continue
      const [, version, format] = parts
      if (wanted && !wanted.has(version)) continue
      if (files.has(version)) {
        files.delete(version)
        conflicts.add(version)
        continue
      }
      if (conflicts.has(version)) continue
      const path = this.recordings.file(version, format)
      const info = await stat(path)
      if (!info?.isFile() || info.nlink !== 1n || info.size < 44n || info.size > 80_000_044n)
        continue
      files.set(version, { version, format, path, info, size: Number(info.size) })
      if (!(files.size % 100)) job.phase = '正在核对文件…已扫描 ' + files.size + ' 个'
    }
    return files
  }

  async process(job, item, ref, book, files, tree) {
    const records = this.recordings
    const unchanged = async () => {
      const parent = await stat(this.directory)
      requireSafe(parent?.isDirectory() && parent.dev === tree.dev && parent.ino === tree.ino)
      return sameFile(item.info, await stat(item.path))
    }
    if (!(await unchanged())) {
      job.skipped++
      return
    }
    let original
    try {
      // Validate both contents and SHA-256 identity, not just the filename pattern.
      original = (await records.stored(item.version, item.format)).bytes
      // A matching hash alone does not prove this MP3 belongs to our recording store.
      if (item.format === 'mp3') require('./recording-codec.cjs').validateStoredMp3(original)
    } catch {
      job.skipped++
      return
    }
    if (job.mode === 'compress') {
      const result = await records.compress(original)
      if (!result) {
        job.skipped++
        return
      }
      const encoded = await records.stored(result.version, 'mp3')
      const pcm = waveInfo(result.bytes)
      const durationMs = Math.round((1000 * pcm.frames) / pcm.sampleRate)
      requireSafe(await unchanged())
      const state = await this.request('manageAudio', {
        action: 'swap',
        book,
        old: item.version,
        next: result.version,
        count: ref.current,
        durationMs,
      })
      if (!files.has(result.version)) {
        files.set(result.version, { size: encoded.bytes.length })
        job.saved -= encoded.bytes.length
      }
      if (!state.changed) {
        job.skipped++
        return
      }
      requireSafe(state.changed === ref.current)
      job.changed += state.changed
    }
    // Only a committed swap (or a fresh all-books reference check) can reach here.
    // Failure to unlink leaves an orphan, never a missing active recording.
    if (!(await unchanged())) {
      job.skipped++
      return
    }
    try {
      await unlink(item.path)
      job.saved += item.size
      job.removed++
    } catch {
      job.skipped++
    }
  }
}

module.exports = { AudioMaintenance, folder, stat, sameFile, requireSafe, size, versionId }
