'use strict'

const { createHash, randomUUID } = require('node:crypto')
const { isDeepStrictEqual } = require('node:util')
const { lstat, mkdir, open, rename, unlink } = require('node:fs/promises')
const { join } = require('node:path')

const maxBytes = 80_000_044
const hash = (bytes) => createHash('sha256').update(bytes).digest('hex')
class InvalidRecording extends Error {}

// A filtered-out cue still needs a short, seekable timeline position. Every silent
// cue shares the same tiny file, even when the normal speech provider is offline.
function silentCue(fish = false) {
  const bytes = Buffer.alloc(44 + (fish ? 1920 : 3600) * 2)
  bytes.write('RIFF')
  bytes.writeUInt32LE(bytes.length - 8, 4)
  bytes.write('WAVEfmt ', 8)
  bytes.writeUInt32LE(16, 16)
  bytes.writeUInt16LE(1, 20)
  bytes.writeUInt16LE(1, 22)
  bytes.writeUInt32LE(24000, 24)
  bytes.writeUInt32LE(48000, 28)
  bytes.writeUInt16LE(2, 32)
  bytes.writeUInt16LE(16, 34)
  bytes.write('data', 36)
  bytes.writeUInt32LE(bytes.length - 44, 40)
  return bytes
}

// Accept PCM WAV from System.Speech, including additional RIFF chunks. Never activate an invalid
// or incomplete recording. The provider boundary can normalize other encodings in a later stage.
function waveInfo(value) {
  const bytes = Buffer.from(value)
  const bad = () => {
    throw new InvalidRecording('语音未返回完整的 PCM WAV 录音。')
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

  file(version, format = 'wav') {
    if (typeof version !== 'string' || !/^[a-f0-9]{64}$/.test(version))
      throw new Error('录音版本无效。')
    if (format !== 'wav' && format !== 'mp3') throw new Error('录音格式无效。')
    return join(this.directory, version + '.' + format)
  }

  async stored(version, format) {
    if (!format) {
      try {
        return await this.stored(version, 'wav')
      } catch (error) {
        if (error.code !== 'ENOENT') throw error
        return this.stored(version, 'mp3')
      }
    }
    const path = this.file(version, format)
    if (!(await lstat(path)).isFile()) throw new Error('录音文件不可用。')
    const file = await open(path, 'r')
    let bytes
    try {
      const info = await file.stat()
      if (!info.isFile()) throw new Error('录音文件不可用。')
      if (info.size < 44 || info.size > maxBytes)
        throw new InvalidRecording('录音无效，请重配本句或恢复上一版。')
      bytes = await file.readFile()
    } finally {
      await file.close()
    }
    if (format === 'wav') waveInfo(bytes)
    if (hash(bytes) !== version) throw new InvalidRecording('录音损坏，请重配本句或恢复上一版。')
    return { bytes, format }
  }

  async read(version) {
    const { bytes, format } = await this.stored(version)
    if (format === 'wav') return bytes
    const wav = await require('./recording-codec.cjs').decodeMp3(bytes)
    waveInfo(wav)
    return wav
  }

  async store(value) {
    waveInfo(value)
    return this.persist(value, 'wav')
  }

  async persist(value, format) {
    const bytes = Buffer.from(value),
      version = hash(bytes),
      file = this.file(version, format)
    try {
      await this.stored(version, format)
      return version
    } catch (e) {
      // Valid identical content can repair a corrupt file shared by multiple cues.
      // Never treat permission errors as corruption.
      if (e.code !== 'ENOENT' && (this.maintenance || !(e instanceof InvalidRecording))) throw e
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

  async compress(wav) {
    const before = waveInfo(wav)
    const { encodeMp3, decodeMp3 } = require('./recording-codec.cjs')
    const encoded = await encodeMp3(Buffer.isBuffer(wav) ? wav : Buffer.from(wav))
    if (encoded.length >= wav.length) return null
    const bytes = await decodeMp3(encoded)
    const after = waveInfo(bytes)
    if (Math.abs(after.frames / after.sampleRate - before.frames / before.sampleRate) > 0.002)
      throw new Error('压缩时长校验未通过。')
    return { bytes, version: await this.persist(encoded, 'mp3') }
  }

  run(params, operation) {
    // A background MP3 switch may briefly hold the write lock while retiring
    // unreferenced WAVs. A player in another chapter can wait for that commit.
    if (this.switching) return this.switching.then(() => this.run(params, operation))
    if (this.maintenance) throw new Error('录音管理进行中，请完成后再播放或制作。')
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
        if (
          ['retake', 'restore'].includes(operation) &&
          params.expected !== undefined &&
          before.current !== params.expected
        )
          throw new Error('待重配的录音已更新，请重新核对。')
        if (
          params.expectedScript &&
          ['id', 'role', 'mood', 'speech', 'pause', 'checked', 'delivery'].some(
            (k) => !isDeepStrictEqual(params.expectedScript[k] ?? null, before.script?.[k] ?? null),
          )
        )
          throw new Error('这句台本已更改，请重新打开。')
        if (params.expectedRole && before.script?.role !== params.expectedRole)
          throw new Error('角色已更改，请重新核对。')
        // This object never crosses IPC. Only the trusted service adapter can
        // attach verified MP3 frames or confirm it rendered a scripted pause.
        const take = {}
        const activate = (version, bytes) => {
          const { frames, sampleRate } = waveInfo(bytes)
          const durationMs = Math.round((1000 * frames) / sampleRate)
          return this.request('setRecording', {
            ...scope,
            expected: before.current,
            expectedScript: before.script,
            draft: operation === 'retake' ? params.draft : undefined,
            localRetake:
              operation === 'retake' &&
              params.localRetake === true &&
              !!params.draft &&
              !!before.current &&
              params.expected === before.current &&
              !before.previous,
            restore: operation === 'restore',
            editAudio: operation === 'apply',
            route:
              !take.silent &&
              params.speech?.voice &&
              (operation === 'play' || operation === 'retake')
                ? require('./recording-route.cjs').takeRoute({
                    ...params.speech,
                    renderedPauseMs: take.renderedPauseMs,
                  })
                : undefined,
            version,
            durationMs,
          }).then((state) => ({ ...state, durationMs }))
        }
        // Private foundation for resumable rendered drafts. No renderer IPC yet.
        // Reuse the per-cue lock and the recording maintenance barrier. Store and check
        // immutable audio before committing a reference; failed saves leave only an orphan.
        if (['draftRead', 'draftSave', 'draftDiscard', 'draftApply'].includes(operation)) {
          const request = (action, details = {}) =>
            this.request('editAudioDraft', { ...scope, action, ...details })
          if (operation === 'draftRead') {
            const { draft } = await request('read')
            return draft
              ? {
                  ...draft,
                  originalBytes: await this.read(draft.source),
                  bytes: await this.read(draft.rendered),
                }
              : null
          }
          const expected = {
            expectedSource: params.expectedSource,
            expectedRendered: params.expectedRendered,
          }
          if (operation === 'draftDiscard') return request('discard', expected)
          if (operation === 'draftSave') {
            if (!before.current || before.current !== params.source || before.pending)
              throw Error('这句录音已更改，请重新打开后再编辑。')
            await this.read(params.source)
            const rendered = await this.store(params.bytes)
            return request('save', { ...expected, source: params.source, rendered })
          }
          const { draft } = await request('read')
          if (
            !draft ||
            draft.stale ||
            draft.source !== params.expectedSource ||
            draft.rendered !== params.expectedRendered
          )
            throw Error('剪辑草稿或录音已更改，请重新打开。')
          const bytes = await this.read(draft.rendered)
          const info = waveInfo(bytes)
          const durationMs = Math.round((1000 * info.frames) / info.sampleRate)
          return { ...(await request('apply', { ...expected, durationMs })), bytes, durationMs }
        }
        if (operation === 'apply') {
          if (!before.current || before.current !== params.version)
            throw new Error('这句录音已更改，请重新打开后再编辑。')
          const version = await this.store(params.bytes)
          return activate(version, params.bytes)
        }
        if (operation === 'read') {
          return before.current
            ? {
                current: before.current,
                previous: before.previous,
                route: before.route,
                bytes: await this.read(before.current),
              }
            : null
        }
        if (operation === 'previous') {
          if (!before.previous) throw new Error('本句还没有上一版录音。')
          return { current: before.previous, bytes: await this.read(before.previous) }
        }
        if (operation === 'restore') {
          if (!before.previous) throw new Error('本句还没有可恢复的上一版。')
          const bytes = await this.read(before.previous)
          const state = await activate(before.previous, bytes)
          return { bytes, ...state }
        }
        if (
          before.pending &&
          operation === 'play' &&
          params.speech?.pendingVersion !== before.current
        )
          throw Error('本句已有待重配的修订，请刷新台本再试。')
        if (before.current && !before.pending && operation !== 'retake')
          return {
            bytes: await this.read(before.current),
            current: before.current,
            previous: before.previous,
            route: before.route,
          }
        if (params.speech?.silent === true && params.speech.text === '') {
          const bytes = silentCue(params.speech.fishSilent === true)
          return { bytes, ...(await activate(await this.store(bytes), bytes)) }
        }
        const compress = params.mp3 === true
        let bytes = await this.narrator.render(
          { ...params.speech, skipCache: compress || params.mp3Deferred === true },
          operation === 'retake',
          false,
          take,
        )
        let version,
          fallback = false
        const original = bytes
        // Keep the rendered WAV until the compressed file can be decoded, checked and saved.
        // Never repeat a paid synthesis if the optional codec is unavailable.
        if (take.mp3) {
          try {
            const { frames, sampleRate } = waveInfo(bytes)
            if (sampleRate !== 24000) throw new Error('语音采样率无效。')
            const { packServiceMp3 } = require('./recording-codec.cjs')
            version = await this.persist(packServiceMp3(take.mp3, frames), 'mp3')
          } catch {
            fallback = true
          }
        } else if (compress && !take.silent) {
          try {
            const result = await this.compress(bytes)
            if (result) {
              bytes = result.bytes
              version = result.version
            }
          } catch {
            fallback = true
          }
        }
        version ??= await this.store(bytes)
        const state = await activate(version, bytes)
        if (this.narrator.moss?.previews)
          await require('./services-moss-local.cjs').rememberTake(
            this.narrator,
            original,
            scope,
            version,
            state.script?.role ?? before.script?.role,
          )
        return { bytes, ...state, fallback }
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
module.exports = { Recordings, waveInfo, silentCue }
