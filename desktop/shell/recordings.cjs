'use strict'

const { createHash, randomUUID } = require('node:crypto')
const { mkdir, open, rename, unlink } = require('node:fs/promises')
const { join } = require('node:path')

const maxBytes = 80_000_044
const hash = (bytes) => createHash('sha256').update(bytes).digest('hex')

// Accept PCM WAV from System.Speech, including additional RIFF chunks. Never activate an invalid
// or incomplete recording. The provider boundary can normalize other encodings in a later stage.
function waveInfo(value) {
  const bytes = Buffer.from(value)
  const bad = () => {
    throw new Error('语音未返回完整的 PCM WAV 录音。')
  }
  if (
    bytes.length < 44 ||
    bytes.length > maxBytes ||
    bytes.toString('ascii', 0, 4) !== 'RIFF' ||
    bytes.toString('ascii', 8, 12) !== 'WAVE' ||
    bytes.readUInt32LE(4) + 8 !== bytes.length
  )
    bad()
  let format,
    data,
    at = 12
  for (; at + 8 <= bytes.length;) {
    const kind = bytes.toString('ascii', at, at + 4)
    const size = bytes.readUInt32LE(at + 4)
    const begin = at + 8,
      end = begin + size
    if (end > bytes.length) bad()
    if (kind === 'fmt ') {
      if (format || size < 16 || bytes.readUInt16LE(begin) !== 1) bad()
      const channels = bytes.readUInt16LE(begin + 2),
        rate = bytes.readUInt32LE(begin + 4)
      const align = bytes.readUInt16LE(begin + 12),
        bits = bytes.readUInt16LE(begin + 14)
      if (
        channels !== 1 ||
        rate < 8000 ||
        rate > 192000 ||
        bits !== 16 ||
        align !== 2 ||
        bytes.readUInt32LE(begin + 8) !== rate * align
      )
        bad()
      format = { rate, align }
    } else if (kind === 'data') {
      if (data !== undefined || !size) bad()
      data = size
    }
    at = end + (size % 2)
  }
  if (at !== bytes.length || !format || !data || data % format.align) bad()
  return { sampleRate: format.rate, frames: data / format.align }
}

class Recordings {
  constructor(directory, request, narrator) {
    this.directory = join(directory, 'recordings')
    this.request = request
    this.narrator = narrator
    this.jobs = new Map()
  }

  file(version) {
    if (typeof version !== 'string' || !/^[a-f0-9]{64}$/.test(version))
      throw new Error('录音版本无效。')
    return join(this.directory, version + '.wav')
  }

  async read(version) {
    const file = await open(this.file(version), 'r')
    let bytes
    try {
      const info = await file.stat()
      if (!info.isFile() || info.size < 44 || info.size > maxBytes)
        throw new Error('录音无效，请重配本句或恢复上一版。')
      bytes = await file.readFile()
    } finally {
      await file.close()
    }
    waveInfo(bytes)
    if (hash(bytes) !== version) throw new Error('录音损坏，请重配本句或恢复上一版。')
    return bytes
  }

  async store(value) {
    waveInfo(value)
    const bytes = Buffer.from(value),
      version = hash(bytes),
      file = this.file(version)
    try {
      await this.read(version)
      return version
    } catch (e) {
      if (e.code !== 'ENOENT') throw e
    }
    await mkdir(this.directory, { recursive: true })
    const tmp = file + '.' + randomUUID() + '.tmp'
    try {
      const handle = await open(tmp, 'wx')
      try {
        await handle.writeFile(bytes)
        await handle.sync()
      } finally {
        await handle.close()
      }
      await rename(tmp, file)
    } finally {
      await unlink(tmp).catch(() => {})
    }
    return version
  }

  run(params, operation) {
    const { book, chapter, id } = params
    if (![book, chapter, id].every((x) => Number.isSafeInteger(x) && x > 0))
      throw new Error('请选择有效的书内台词。')
    const scope = { book, chapter, id },
      key = `${book}/${chapter}/${id}`
    const pending = this.jobs.get(key) || Promise.resolve()
    const task = pending
      .catch(() => {})
      .then(async () => {
        const before = await this.request('recording', scope)
        if (operation === 'restore') {
          if (!before.previous) throw new Error('本句还没有可恢复的上一版。')
          const bytes = await this.read(before.previous)
          const state = await this.request('setRecording', {
            ...scope,
            expected: before.current,
            version: before.previous,
          })
          return { bytes, ...state }
        }
        if (before.current && operation !== 'retake')
          return { bytes: await this.read(before.current), ...before }
        const bytes = await this.narrator.render(params.speech, operation === 'retake')
        const version = await this.store(bytes)
        const state = await this.request('setRecording', {
          ...scope,
          expected: before.current,
          version,
        })
        return { bytes, ...state }
      })
    this.jobs.set(key, task)
    task
      .finally(() => {
        if (this.jobs.get(key) === task) this.jobs.delete(key)
      })
      .catch(() => {})
    return task
  }
}
module.exports = { Recordings, waveInfo }
