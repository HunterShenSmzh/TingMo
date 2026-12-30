import { encodeWave } from './pcm.mjs'

// Downmix and resample locally. Only the PCM samples are sent to the main
// process on explicit submission, never the original file, its tags or path.
export function referenceWave(decoded) {
  if (
    !decoded.length ||
    decoded.sampleRate !== 24000 ||
    decoded.length > 30 * 24000 ||
    ![1, 2].includes(decoded.numberOfChannels)
  )
    throw new Error('需使用 30 秒内的单声道或双声道录音。')
  const left = decoded.getChannelData(0)
  const right = decoded.numberOfChannels === 2 ? decoded.getChannelData(1) : left
  const mono = Float32Array.from(left, (l, i) => (l + right[i]) / 2)
  return encodeWave({ sampleRate: 24000, channels: [mono] })
}

async function readRecording(file, decoder) {
  const audio = new Audio()
  const url = URL.createObjectURL(file)
  const bad = () => new Error('无法识别所选录音，请检查文件格式。')
  let timer
  try {
    await new Promise((resolve, reject) => {
      audio.preload = 'metadata'
      audio.onloadedmetadata = resolve
      audio.onerror = () => reject(bad())
      timer = setTimeout(() => reject(bad()), 10000)
      audio.src = url
    })
    if (!Number.isFinite(audio.duration) || audio.duration <= 0 || audio.duration > 30.1)
      throw new Error('录音每段最多 30 秒，请先剪辑。')
    const raw = await file.arrayBuffer()
    const bytes = new Uint8Array(raw)
    const prefix = String.fromCharCode(...bytes.subarray(0, 12))
    const supported = /\.wav$/i.test(file.name)
      ? prefix.startsWith('RIFF') && prefix.endsWith('WAVE')
      : /\.mp3$/i.test(file.name)
        ? prefix.startsWith('ID3') || (bytes[0] === 255 && (bytes[1] & 0xe6) === 0xe2)
        : /\.flac$/i.test(file.name)
          ? prefix.startsWith('fLaC')
          : /\.m4a$/i.test(file.name) && prefix.slice(4, 8) === 'ftyp'
    if (!supported) throw bad()
    return referenceWave(
      await decoder.decodeAudioData(raw).catch(() => {
        throw bad()
      }),
    )
  } finally {
    clearTimeout(timer)
    audio.removeAttribute('src')
    URL.revokeObjectURL(url)
  }
}

export { readRecording }
