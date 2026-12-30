'use strict'
const { waveInfo } = require('./recordings.cjs')
const { fishRates } = require('../ui/services-fish-rates.mjs')

const preset = 'mimo-v2.5-tts'
const design = preset + '-voicedesign'
const clone = preset + '-voiceclone'
const direction = (text, n = 1200) => {
  if (
    typeof text !== 'string' ||
    !text.isWellFormed() ||
    text.length > n ||
    /[\p{Cc}]|:\/\/|[A-Za-z]:[\\/]|\\\\|sk-|bearer\s/iu.test(text)
  )
    throw new Error('请检查声音描述，不含路径、密钥或网址。')
  return text.trim()
}
function readingOptions(profile, config) {
  const { protocol, model } = profile
  if (!['mimo', 'fish', 'hub', 'custom'].includes(protocol)) return
  profile.autoCast = config.autoCast === true
  if (protocol === 'custom') {
    const { voiceSpec } = require('../ui/services-custom.mjs')
    profile.describe =
      profile.autoCast && config.describe === true && voiceSpec(profile.template).description
    return
  }
  if (protocol === 'mimo') {
    profile.direction = direction(config.direction ?? '')
    profile.requiresReference = model === clone
  }
  if (protocol === 'fish') {
    if (config.fishRates != null) profile.fishRates = fishRates(config.fishRates)
    profile.fishInline = config.fishInline === true
    profile.requiresReference = profile.fishInline
    profile.autoDesign = profile.autoCast && !profile.fishInline && config.autoDesign === true
    if (profile.autoDesign) {
      const { designRank, designLimit, designPrice, registerPrice } = config
      if (
        ![1, 2, 3].includes(designRank) ||
        !Number.isInteger(designLimit) ||
        designLimit < 1 ||
        designLimit > 50 ||
        ![designPrice, registerPrice].every((n) => Number.isFinite(n) && n >= 0 && n <= 1000000)
      )
        throw new Error('请检查 Fish 自动设计的角色等级、数量上限和两项价格。')
      Object.assign(profile, { designRank, designLimit, designPrice, registerPrice })
    }
  }
  if (protocol === 'hub') {
    profile.hubDirectory =
      profile.autoCast &&
      config.hubDirectory === true &&
      ['reference', 'single'].includes(
        require('./services-hub-models.cjs').models.find((m) => m.id === model)?.type,
      )
    profile.hubPin =
      config.hubPin === true && ['breeze-tts', 'omnivoice', 'irodori_tts'].includes(model)
  }
  profile.describe =
    config.describe === true &&
    (model === design ||
      profile.autoDesign ||
      (protocol === 'hub' && ['breeze-tts', 'omnivoice', 'qwen3_tts_voicedesign'].includes(model)))
}

function referenceWav(reference) {
  try {
    const wav = Buffer.from(reference.audio, 'base64')
    const info = waveInfo(wav)
    if (info.sampleRate !== 24000 || info.frames < 48000 || info.frames > 480000) throw new Error()
    return wav
  } catch {
    throw new Error('请先在「独立制样」绑定有效的 2 至 20 秒参考音。')
  }
}
function mimoBody(profile, voice, text, mood, ref) {
  const { model } = profile
  const audio = { format: 'wav' }
  let content
  if (model === design) {
    audio.optimize_text_preview = false
    content = [direction(voice, 128), profile.direction].filter(Boolean).join('。')
    if (!content.trim()) throw new Error('MiMo 声音设计需要音色描述。')
  } else {
    audio.voice =
      model === clone ? 'data:audio/wav;base64,' + referenceWav(ref).toString('base64') : voice
    content = [profile.direction || '自然朗读，吐字清楚。', direction(mood ?? '', 40)]
      .filter(Boolean)
      .join(' ')
  }
  return {
    model,
    stream: false,
    messages: [
      { role: 'user', content },
      { role: 'assistant', content: text },
    ],
    audio,
  }
}

// Fish's inline API uses MessagePack str32 and bin32, with a single
// reference map. No local alias, path, voice ID or account field is encoded.
function fishReference(text, ref, format = 'pcm') {
  const wav = referenceWav(ref)
  const transcript = direction(ref.text, 400)
  if (!transcript) throw new Error('请先填写 Fish 参考音逐字原文。')
  const chunks = []
  const bytes = (type, buf) => {
    const header = Buffer.alloc(5)
    header[0] = type
    header.writeUInt32BE(buf.length, 1)
    chunks.push(header, buf)
  }
  const str = (s) => bytes(0xdb, Buffer.from(s))
  chunks.push(Buffer.from([format === 'mp3' ? 0x83 : 0x84]))
  str('text')
  str(text)
  str('format')
  str(format)
  if (format === 'pcm') {
    str('sample_rate')
    chunks.push(Buffer.from([0xcd, 0x5d, 0xc0]))
  }
  str('references')
  chunks.push(Buffer.from([0x91, 0x82]))
  str('text')
  str(transcript)
  str('audio')
  bytes(0xc6, wav)
  return Buffer.concat(chunks)
}

module.exports = { preset, design, clone, direction, readingOptions, mimoBody, fishReference }
