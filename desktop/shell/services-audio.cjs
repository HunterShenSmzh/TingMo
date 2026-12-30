'use strict'

// Match Android's SpeechStream.kt, MiMoSpeech.kt and FishSpeech.kt.
// Playback and editing always receive complete, mono PCM16 WAV files.
const { waveInfo } = require('./recordings.cjs')
const { customBody, responseData, mossBody } = require('./services-template.cjs')
const { hubBody } = require('./services-hub.cjs')
const reading = require('./services-reading.cjs')
const { serviceText } = require('../ui/services-prosody.mjs')
const online = '在线 · '
const fishModels = ['s3-pro-free', 's2.1-pro-free', 's3-pro', 'drama-3', 's2.1-pro', 's2-pro']
const mimoVoices = ['冰糖', '苏打', '茉莉', '白桦', 'Mia', 'Milo', 'Chloe', 'Dean']

function validateVoices({ protocol, model, voices, fishInline }, syncPending = false) {
  const maximum = protocol === 'moss' ? 18000 : 150
  if (
    !Array.isArray(voices) ||
    (!voices.length &&
      !(syncPending && (protocol === 'moss' || (protocol === 'fish' && !fishInline)))) ||
    voices.length > maximum ||
    voices.some(
      (id) =>
        typeof id !== 'string' ||
        id !== id.trim() ||
        !id ||
        id.length > 128 ||
        /[\u0000-\u001f]|sk-|:\/\//i.test(id),
    )
  )
    throw new Error('请填写音色 ID，每项最长 128 个字符，最多 ' + maximum + ' 项。')
  if (
    protocol === 'fish' &&
    (!fishModels.includes(model) ||
      (fishInline !== true && !voices.every((id) => /^[0-9a-f]{32}$/i.test(id))))
  )
    throw new Error('请核对 Fish 模型和 32 位十六进制音色 ID。')
  if (
    protocol === 'mimo' &&
    (![reading.preset, reading.design, reading.clone].includes(model) ||
      (model === reading.preset && voices.some((v) => !mimoVoices.includes(v))))
  )
    throw new Error('请检查 MiMo 模式和可用预置音色。')
  if (protocol === 'mimo' || (protocol === 'fish' && fishInline === true))
    voices.forEach((v) => reading.direction(v, 128))
  if (
    protocol === 'moss' &&
    !['moss-tts-2.0-pro-preview', 'moss-tts-2.0-pro-preview-2026-12-15'].includes(model)
  )
    throw new Error('请从候选项中选择 MOSS 2.0 Pro Preview 或对应快照。')
  return [...new Set(voices)]
}

function speechRequest(profile, speech, reference) {
  const { protocol, model, format, voices } = profile
  const { voice: name, rate = 0 } = speech
  const { text, pauses } = serviceText(protocol, speech)
  const voice = name.slice(online.length)
  if (!voices.includes(voice)) throw new Error('当前在线服务没有这个音色，请在设置中重新选择。')
  if (
    typeof text !== 'string' ||
    !text.trim() ||
    text.length > 8500 ||
    !Number.isFinite(rate) ||
    Math.abs(rate) > 10
  )
    throw new Error('语音参数或配音文本无效。')
  const characters = Array.from(text).length
  const units = protocol === 'fish' ? Buffer.byteLength(text) : characters
  const speed = Number((2 ** (rate / 10)).toFixed(2))
  switch (protocol) {
    case 'hub':
      return {
        characters,
        units,
        pauses,
        length: text.length,
        body: hubBody(model, voice, text, speed, profile, speech),
      }
    case 'custom':
      return { characters, units, body: customBody(profile, speech, voice, speed, reference) }
    case 'fish': {
      const mp3 = format === 'mp3'
      const headers = { model, Accept: mp3 ? 'audio/mpeg' : 'audio/pcm' }
      if (profile.fishInline)
        return {
          characters,
          units,
          headers: { ...headers, 'Content-Type': 'application/msgpack' },
          body: reading.fishReference(text, reference, mp3 ? 'mp3' : 'pcm'),
        }
      return {
        characters,
        units,
        headers,
        body: mp3
          ? { text, reference_id: voice, format: 'mp3' }
          : { text, reference_id: voice, format: 'pcm', sample_rate: 24000 },
      }
    }
    case 'mimo':
      return {
        characters,
        units,
        body: reading.mimoBody(profile, voice, text, speech.mood, reference),
      }
    case 'moss':
      return { characters, units, body: mossBody(profile, speech, text, voice) }
    default:
      return {
        characters,
        units,
        body: {
          model,
          voice,
          input: text,
          response_format: format,
          speed,
        },
      }
  }
}

function invalid() {
  throw new Error('服务返回的音频格式无效或不完整，已保留原录音。')
}

function pcm16(raw, sampleRate) {
  if (
    !Number.isInteger(sampleRate) ||
    sampleRate < 8000 ||
    sampleRate > 96000 ||
    raw.length < 480 ||
    raw.length % 2 ||
    raw.length > 16 * 1024 * 1024
  )
    invalid()
  const header = Buffer.alloc(44)
  header.write('RIFF')
  header.writeUInt32LE(raw.length + 36, 4)
  header.write('WAVEfmt ', 8)
  header.writeUInt32LE(16, 16)
  header.writeUInt16LE(1, 20)
  header.writeUInt16LE(1, 22)
  header.writeUInt32LE(sampleRate, 24)
  header.writeUInt32LE(sampleRate * 2, 28)
  header.writeUInt16LE(2, 32)
  header.writeUInt16LE(16, 34)
  header.write('data', 36)
  header.writeUInt32LE(raw.length, 40)
  return Buffer.concat([header, raw])
}

function base64(value) {
  if (typeof value !== 'string' || !value || /[^A-Za-z0-9+/=]/.test(value)) invalid()
  const bytes = Buffer.from(value, 'base64')
  if (bytes.toString('base64').replace(/=+$/, '') !== value.replace(/=+$/, '')) invalid()
  return bytes
}

function mossStream(measured, notify) {
  const chunks = []
  const decoder = new TextDecoder('utf-8', { fatal: true })
  let sampleRate,
    channels,
    length = 0,
    count = 0,
    pending = '',
    complete = false,
    reported = 0,
    last = -Infinity
  const progress = (final) => {
    if (!notify || reported === length) return
    const now = performance.now()
    if (!final && now - last < 120) return
    last = now
    reported = length
    // A closed renderer must never turn successful paid work into a failure.
    try {
      Promise.resolve(notify(length / 2, sampleRate)).catch(() => {})
    } catch {}
  }
  function eventLine(line) {
    if (++count > 24000 || line.length > 2 * 1024 * 1024) invalid()
    if (!line.startsWith('data:')) return
    const data = line.slice(5).trim()
    if (data === '[DONE]') invalid()
    const event = JSON.parse(data)
    switch (event.type) {
      case 'speech.created':
        if (
          sampleRate ||
          event.format !== 'pcm' ||
          event.bit_depth !== 16 ||
          ![1, 2].includes(event.channels) ||
          !Number.isInteger(event.sample_rate) ||
          event.sample_rate < 8000 ||
          event.sample_rate > 96000
        )
          invalid()
        sampleRate = event.sample_rate
        channels = event.channels
        break
      case 'speech.audio.delta': {
        const raw = base64(event.audio)
        if (!sampleRate || !raw.length || raw.length % (channels * 2)) invalid()
        if (channels === 2) {
          for (let i = 0; i < raw.length; i += 4) {
            raw.writeInt16LE(Math.trunc((raw.readInt16LE(i) + raw.readInt16LE(i + 2)) / 2), i / 2)
          }
        }
        length += raw.length / channels
        if (length > 16 * 1024 * 1024) invalid()
        chunks.push(raw.subarray(0, raw.length / channels))
        progress(false)
        break
      }
      case 'speech.audio.done':
        if (!sampleRate || length < sampleRate / 20) invalid()
        if (measured) {
          const chars = event.usage?.input_characters
          if (Number.isSafeInteger(chars) && chars >= 0 && chars <= 10_000_000)
            measured.characters = chars
        }
        complete = true
        progress(true)
        break
      default:
        if (/error|failed/.test(event.type)) invalid()
    }
  }
  return {
    push(chunk) {
      const value = decoder.decode(chunk, { stream: true })
      let start = 0,
        end
      while ((end = value.indexOf('\n', start)) !== -1) {
        eventLine(pending + value.slice(start, end))
        pending = ''
        if (complete) return true
        start = end + 1
      }
      pending += value.slice(start)
      if (pending.length > 2 * 1024 * 1024) invalid()
      return false
    },
    finish() {
      if (!complete) eventLine(pending + decoder.decode())
      if (!complete) invalid()
      return pcm16(Buffer.concat(chunks, length), sampleRate)
    },
  }
}
function mossAudio(bytes, measured) {
  const stream = mossStream(measured)
  stream.push(bytes)
  return stream.finish()
}

// Hub models may return stereo or floating-point WAV. Keep the original
// sample rate; the Web Audio decoder handles resampling during playback.
function inspectWave(bytes) {
  const tag = (at) => bytes.toString('latin1', at, at + 4)
  if (
    bytes.length < 44 ||
    tag(0) !== 'RIFF' ||
    tag(8) !== 'WAVE' ||
    bytes.readUInt32LE(4) + 8 !== bytes.length
  )
    invalid()
  let cursor = 12,
    fmt,
    data
  while (cursor + 8 <= bytes.length) {
    const size = bytes.readUInt32LE(cursor + 4)
    const end = cursor + 8 + size
    if (end > bytes.length) invalid()
    if (tag(cursor) === 'fmt ') {
      if (fmt || size < 16) invalid()
      fmt = bytes.subarray(cursor + 8, end)
    } else if (tag(cursor) === 'data') {
      if (data || !size) invalid()
      data = bytes.subarray(cursor + 8, end)
    }
    cursor = end + (size % 2)
  }
  if (cursor !== bytes.length || !fmt || !data) invalid()
  const format = fmt.readUInt16LE(0),
    channels = fmt.readUInt16LE(2),
    rate = fmt.readUInt32LE(4),
    bits = fmt.readUInt16LE(14)
  const stride = bits / 8,
    frame = channels * stride
  if (
    !((format === 1 && [16, 24, 32].includes(bits)) || (format === 3 && bits === 32)) ||
    ![1, 2].includes(channels) ||
    rate < 8000 ||
    rate > 96000 ||
    data.length % frame ||
    fmt.readUInt32LE(8) !== rate * frame ||
    fmt.readUInt16LE(12) !== frame
  )
    invalid()
  return { format, channels, rate, bits, data, stride, frame }
}

function hubWave(bytes) {
  const { format, channels, rate, bits, data, stride, frame } = inspectWave(bytes)
  if (data.length / frame > 8 * 1024 * 1024) invalid()
  if (format === 1 && channels === 1 && bits === 16) return pcm16(data, rate)
  const normalized = Buffer.alloc((2 * data.length) / frame)
  for (let i = 0; i < data.length; i += frame) {
    let mixed = 0
    for (let ch = 0; ch < channels; ch++) {
      const pos = i + ch * stride
      const v =
        format === 3
          ? data.readFloatLE(pos) * 32768
          : data.readIntLE(pos, stride) / 2 ** (bits - 16)
      if (!Number.isFinite(v)) invalid()
      mixed += v / channels
    }
    normalized.writeInt16LE(Math.max(-32768, Math.min(32767, Math.round(mixed))), (2 * i) / frame)
  }
  return pcm16(normalized, rate)
}

// Never surface remote text or accept a partial recording, even if it has a valid WAV header.
// Only a provider's explicit length stop is eligible for a shorter follow-up.
function decodeMiMo(bytes) {
  let result
  try {
    result = JSON.parse(bytes.toString('utf8'))
  } catch {
    throw Error('MiMo 返回格式异常，未保存本句音频。')
  }
  if (result?.error != null) {
    const code = String(result.error.code || result.error.type || '').toLowerCase()
    if (['401', '403', 'invalid_api_key', 'authentication_error'].includes(code))
      throw Error('MiMo 鉴权失败，请检查密钥和模型权限。')
    if (['429', 'insufficient_quota', 'rate_limit_exceeded'].includes(code))
      throw Error('MiMo 已限流或额度不足。')
    if (code === 'content_filter') throw Error('MiMo 内容审核未通过，请检查本句和音色描述。')
    throw Error('MiMo 服务返回错误，未保存本句音频。')
  }
  const choice = Array.isArray(result?.choices) && result.choices[0]
  if (!choice) throw Error('MiMo 未返回合成结果，请检查模型权限和服务状态。')
  const reason = String(choice.finish_reason ?? 'stop')
    .trim()
    .toLowerCase()
  if (choice.message?.refusal || reason === 'content_filter')
    throw Error('MiMo 内容审核未通过，请检查本句和音色描述。')
  if (reason === 'length') return null
  if (reason !== 'stop') throw Error('MiMo 提前结束合成，未保存本句音频。')
  const data = choice.message?.audio?.data
  if (!data || typeof data !== 'string') throw Error('MiMo 未返回音频数据，请检查本句和音色设置。')
  const wav = base64(data.replace(/^data:audio\/(?:x-)?wav;base64,/i, '').replace(/[\r\n]/g, ''))
  if (wav.length > 8 * 1024 * 1024) throw Error('MiMo 单句音频超过 8 MB，请缩短本句。')
  return hubWave(wav)
}

function mimoBoundary(text) {
  const chars = Array.from(text)
  if (chars.length < 16) return 0
  const word = (c) => /[\p{L}\p{N}]/u.test(c)
  const margin = Math.floor(chars.length / 4)
  const first = Math.max(margin, chars.findIndex(word) + 1)
  const last = Math.min(chars.length - margin, chars.findLastIndex(word))
  let best = 0,
    score = Infinity
  for (let i = first; i <= last; i++) {
    if ('，。！？；：、,.!?;:」』”'.includes(chars[i]) || /\p{M}/u.test(chars[i])) continue
    const rank = '。！？；.!?;'.includes(chars[i - 1])
      ? 0
      : '，、：,: \n'.includes(chars[i - 1])
        ? 1
        : 2
    const cost = rank * chars.length + Math.abs(chars.length / 2 - i)
    if (cost < score) {
      best = i
      score = cost
    }
  }
  return chars.slice(0, best).join('').length
}

async function renderMiMo(body, send) {
  const [style, sentence] = body.messages
  async function render(text, depth) {
    const payload = depth ? { ...body, messages: [style, { ...sentence, content: text }] } : body
    const wav = await send(payload, Array.from(text).length)
    if (wav !== null) return wav
    const at = depth < 3 && mimoBoundary(text)
    if (!at) throw Error('MiMo 达到生成长度上限，未保存残缺音频，请缩短本句后重试。')
    const left = inspectWave(await render(text.slice(0, at), depth + 1))
    const right = inspectWave(await render(text.slice(at), depth + 1))
    if (left.rate !== right.rate) throw Error('MiMo 分段采样率不一致，未保存本句音频。')
    if (left.data.length + right.data.length > 8 * 1024 * 1024 - 44)
      throw Error('MiMo 单句音频超过 8 MB，请缩短本句。')
    return pcm16(Buffer.concat([left.data, right.data]), left.rate)
  }
  return render(sentence.content, 0)
}

function decodeSpeech(profile, { bytes, mime }, measured) {
  if (profile.protocol === 'mimo') return decodeMiMo(bytes) ?? invalid()
  try {
    if (profile.protocol === 'hub') return hubWave(bytes)
    if (profile.protocol === 'custom' && profile.response) {
      bytes = base64(responseData(bytes, profile.response))
      mime = 'application/octet-stream'
    }
    if (profile.protocol === 'moss') return mossAudio(bytes, measured)
    if (profile.protocol === 'fish' || profile.format === 'pcm') {
      if (
        !['audio/pcm', 'application/octet-stream', 'audio/x-pcm'].includes(mime) ||
        /^(RIFF|ID3|OggS|fLaC)/.test(bytes.toString('ascii', 0, 4))
      )
        invalid()
      return pcm16(bytes, 24000)
    }
    if (profile.protocol === 'custom' && profile.format !== 'pcm') return hubWave(bytes)
    waveInfo(bytes)
    return bytes
  } catch {
    invalid()
  }
}

async function decodeReply(profile, reply, measured, mp3Decoder, take) {
  const mossMp3 = profile.protocol === 'moss' && profile.streaming === false
  if (
    !mossMp3 &&
    (profile.format !== 'mp3' || !['custom', 'openai', 'fish'].includes(profile.protocol))
  )
    return decodeSpeech(profile, reply, measured)
  let { bytes } = reply
  if (profile.protocol === 'custom' && profile.response) {
    try {
      bytes = base64(responseData(bytes, profile.response))
    } catch {
      invalid()
    }
  }
  const { decodeResponseMp3 } = require('./services-mp3.cjs')
  const native = mossMp3 || profile.protocol === 'fish' ? take : undefined
  return pcm16(await decodeResponseMp3(bytes, mp3Decoder, native), 24000)
}

module.exports = {
  fishModels,
  online,
  validateVoices,
  speechRequest,
  mossStream,
  decodeSpeech,
  decodeReply,
  renderMiMo,
  decodeMiMo,
  pcm16,
  inspectWave,
}
