'use strict'

const { spawn } = require('node:child_process')
const { access, lstat, open, constants } = require('node:fs/promises')
const { delimiter, dirname, isAbsolute, join, resolve, parse, sep } = require('node:path')
const { pipeline } = require('node:stream/promises')
const { Readable } = require('node:stream')

// Search PATH explicitly. Never let Windows search the working directory, execute a script,
// expand a relative path, or resolve a junction as the encoder.
async function findEncoder() {
  const win = process.platform === 'win32'
  const exe = win ? 'ffmpeg.exe' : 'ffmpeg'
  for (const raw of (process.env.PATH || '').split(delimiter)) {
    const dir = raw.trim().replace(/^"(.+)"$/, '$1')
    if (!isAbsolute(dir) || (win && !/^[a-z]:[\\/]/i.test(dir))) continue
    const base = resolve(dir)
    if (base === parse(base).root || base.toLowerCase() === process.cwd().toLowerCase()) continue
    try {
      const path = join(base, exe)
      let next = parse(base).root,
        linked = false
      for (const component of base.slice(next.length).split(sep)) {
        next = join(next, component)
        const part = await lstat(next)
        if (!part.isDirectory() || part.isSymbolicLink()) {
          linked = true
          break
        }
      }
      if (linked) continue
      const info = await lstat(path)
      if (!info.isFile() || info.isSymbolicLink()) continue
      await access(path, constants.X_OK)
      return path
    } catch {
      // A stale or unreadable PATH entry is not an encoder.
    }
  }
  throw new Error(
    '未找到可用的 FFmpeg。请将本机 FFmpeg 所在目录加入 PATH 后重启听墨，或直接导出 WAV。',
  )
}

const escape = (value) =>
  String(value ?? '')
    .replace(/[\x00-\x1f\u2028\u2029]+/g, ' ')
    .replace(/([\\;#=])/g, '\\$1')
    .trim()

function metadata(book, clips, format, rate) {
  const lines = [
    ';FFMETADATA1',
    'title=' + escape(format === 'm4b' ? book.title : clips[0].title),
    'album=' + escape(book.title),
  ]
  if (book.author) lines.push('artist=' + escape(book.author))
  if (format === 'm4b') {
    let frame = 0
    for (const clip of clips) {
      const end = frame + (clip.size - 44) / 2
      lines.push(
        '[CHAPTER]',
        'TIMEBASE=1/' + rate,
        'START=' + frame,
        'END=' + end,
        'title=' + escape(clip.title),
      )
      frame = end
    }
  } else lines.push('track=' + clips[0].chapter)
  return lines.join('\n') + '\n'
}

async function* samples(clips, check) {
  for (const clip of clips) {
    check()
    const source = await open(clip.path, 'r')
    try {
      // The exported WAV files have our own canonical 44-byte PCM16 mono header.
      const stat = await source.stat()
      if (
        stat.size !== clip.size ||
        !stat.isFile() ||
        stat.ino !== clip.ino ||
        stat.dev !== clip.dev
      )
        throw new Error('临时音频已变化，无法继续导出。')
      for await (const part of source.createReadStream({
        start: 44,
        end: clip.size - 1,
        autoClose: false,
      })) {
        check()
        yield part
      }
    } finally {
      await source.close()
    }
  }
}

// PCM, escaped metadata and the exclusive output handle use separate descriptors. Neither
// a book title nor an output path can turn into command-line switches, URLs or filter syntax.
async function transcode({ exe, format, rate, clips, book, file, check, job }) {
  check()
  const mp3 = format === 'mp3'
  const args = [
    '-hide_banner',
    '-loglevel',
    'error',
    '-nostdin',
    '-filter_threads',
    '1',
    '-threads',
    '1',
    '-f',
    'ffmetadata',
    '-i',
    'pipe:3',
    '-threads',
    '1',
    '-f',
    's16le',
    '-ar',
    String(rate),
    '-ac',
    '1',
    '-i',
    'pipe:0',
    '-map',
    '1:a:0',
    '-map_chapters',
    format === 'm4b' ? '0' : '-1',
    '-threads',
    '1',
    '-c:a',
    mp3 ? 'libmp3lame' : 'aac',
    '-b:a',
    '96k',
    '-f',
    mp3 ? 'mp3' : 'ipod',
    '-fd',
    '4',
    'fd:',
  ]
  const env = { PATH: dirname(exe) }
  for (const name of ['SYSTEMROOT', 'WINDIR', 'TEMP', 'TMP', 'LANG'])
    if (process.env[name]) env[name] = process.env[name]
  const child = spawn(exe, args, {
    env,
    shell: false,
    windowsHide: true,
    cwd: dirname(exe),
    stdio: ['pipe', 'ignore', 'ignore', 'pipe', file.fd],
  })
  const closed = new Promise((resolve) => {
    child.once('error', () => resolve(-1))
    child.once('close', (code) => resolve(code))
  })
  // Only signal the child owned by this job. Stop immediately even during an encoder flush.
  const stop = () => {
    if (child.pid && child.exitCode === null && child.signalCode === null) child.kill()
  }
  job.stopEncoder = stop
  const timer = setTimeout(
    stop,
    Math.min(
      2_147_483_647,
      Math.max(120000, Math.ceil(clips.reduce((n, c) => n + c.size - 44, 0) / rate) * 1000),
    ),
  )
  try {
    const input = pipeline(Readable.from(samples(clips, check)), child.stdin)
    const tags = pipeline(
      Readable.from([Buffer.from(metadata(book, clips, format, rate))]),
      child.stdio[3],
    )
    const [code, raw, meta] = await Promise.all([
      closed,
      input.catch(() => false),
      tags.catch(() => false),
    ])
    check()
    if (code !== 0 || raw === false || meta === false || (await file.stat()).size < 16)
      throw new Error(
        'FFmpeg 转码失败。请确认空间充足，且 FFmpeg 支持 fd 输出和 ' +
          (mp3 ? 'libmp3lame' : 'AAC') +
          ' 编码，或改用 WAV。',
      )
  } finally {
    delete job.stopEncoder
    clearTimeout(timer)
    stop()
    await closed
  }
}

module.exports = { findEncoder, transcode }
