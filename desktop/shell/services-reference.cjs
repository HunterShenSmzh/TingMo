'use strict'

const { waveInfo } = require('./recordings.cjs')
const cap = 32 * 1024 * 1024

function recordings(clips) {
  if (!Array.isArray(clips) || !clips.length || clips.length > 20)
    throw new Error('请选择 1 到 20 段已获授权的录音。')
  let length = 0
  return clips.map((raw) => {
    if (!(raw instanceof Uint8Array) || (length += raw.length) > cap || raw.length > 1440044)
      throw new Error('录音每段最多 30 秒，合计最多 32 MB。')
    const bytes = Buffer.from(raw)
    const { sampleRate, frames } = waveInfo(bytes)
    // Only canonical mono PCM from the local transcoder. Never forward source
    // file tags, arbitrary RIFF chunks, paths or original file names.
    if (
      sampleRate !== 24000 ||
      bytes.length !== 44 + frames * 2 ||
      bytes.toString('latin1', 12, 16) !== 'fmt ' ||
      bytes.toString('latin1', 36, 40) !== 'data'
    )
      throw new Error('请重新选择录音，无法确认本机转换后的格式。')
    return { bytes }
  })
}

module.exports = { recordings }
