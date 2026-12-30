'use strict'

// A second allowlist at the process boundary. Only static labels, enums,
// booleans and bounded numbers can enter an inactive Android service draft.
const slots = {
  deepseek: ['chat', 'deepseek', 'DeepSeek'],
  moss: ['speech', 'moss', 'MOSS'],
  fish: ['speech', 'fish', 'Fish Audio'],
  mimo: ['speech', 'mimo', 'MiMo 语音'],
  mimoChat: ['chat', 'mimo-chat', 'MiMo 文字'],
  openAi: ['chat', 'openai', 'OpenAI 兼容'],
  anthropic: ['chat', 'anthropic', 'Anthropic 兼容'],
  custom: ['speech', 'custom', '自定义语音'],
  reader: ['speech', 'custom', '临时朗读'],
  sample: ['speech', 'custom', '独立制样'],
}
const models = {
  deepseek: [
    'deepseek-flash',
    'deepseek-v4-flash',
    'deepseek-v4-flash-vision-exp',
    'deepseek-v4-pro',
  ],
  mimoChat: ['mimo-v2.6-flash', 'mimo-v2.6-pro', 'mimo-v2.6-pro-ultraspeed'],
  fish: ['s3-pro-free', 's2.1-pro-free', 's3-pro', 'drama-3', 's2.1-pro', 's2-pro'],
}
const modes = {
  PRESET: 'mimo-v2.5-tts',
  DESIGN: 'mimo-v2.5-tts-voicedesign',
  CLONE: 'mimo-v2.5-tts-voiceclone',
}
const voices = ['冰糖', '苏打', '茉莉', '白桦', 'Mia', 'Milo', 'Chloe', 'Dean']
const languages = [
  'Chinese',
  'English',
  'Japanese',
  'Korean',
  'French',
  'German',
  'Spanish',
  'Russian',
]
const auth = ['Bearer', 'x-api-key', 'api-key', 'Authorization']
function mobileHints(input) {
  const result = {}
  if (!input || typeof input !== 'object' || Array.isArray(input)) return result
  for (const [id, [kind, protocol]] of Object.entries(slots)) {
    if (!Object.hasOwn(input, id)) continue
    const value = input[id]
    if (
      !value ||
      typeof value !== 'object' ||
      Array.isArray(value) ||
      typeof value.active !== 'boolean'
    )
      continue
    const d = { active: value.active }
    const number = (key, min = 0, max = 1e6) => {
      const n = value[key]
      if (Number.isFinite(n) && n >= min && n <= max) d[key] = n
    }
    if (models[id]?.includes(value.model)) d.model = value.model
    if (Number.isInteger(value.timeoutSeconds)) number('timeoutSeconds', 1, 3600)
    if (['moss', 'fish'].includes(id) && typeof value.merge === 'boolean') d.merge = value.merge
    if (
      ['openAi', 'anthropic', 'custom', 'reader', 'sample'].includes(id) &&
      auth.includes(value.auth)
    )
      d.auth = value.auth
    if (['openAi', 'anthropic', 'custom', 'sample', 'deepseek', 'moss'].includes(id))
      number('price')
    if (kind === 'chat' && id !== 'mimoChat') {
      number('outputPrice')
      number('cachedPrice')
      if (id === 'deepseek' && d.model && value.offPeak) {
        const keys = ['price', 'cachedPrice', 'outputPrice']
        if (
          keys.every(
            (key) =>
              Number.isFinite(d[key]) &&
              Number.isFinite(value.offPeak[key]) &&
              value.offPeak[key] >= 0 &&
              value.offPeak[key] <= 1e6,
          )
        )
          d.offPeak = Object.fromEntries(keys.map((key) => [key, value.offPeak[key]]))
      }
    }
    if (id === 'openAi' && typeof value.modern === 'boolean') d.modern = value.modern
    if (id === 'moss') {
      if (Number.isInteger(value.concurrency)) number('concurrency', 1, 4)
      if (typeof value.streaming === 'boolean') d.streaming = value.streaming
      number('designPrice')
    }
    if (id === 'mimo' && typeof value.mode === 'string' && Object.hasOwn(modes, value.mode)) {
      d.mode = value.mode
      if (d.mode === 'PRESET' && voices.includes(value.voice)) d.voice = value.voice
    }
    if (protocol === 'custom') {
      number('speed', 0.25, 4)
      number('pitch', 0.25, 4)
      if (languages.includes(value.language)) d.language = value.language
    }
    result[id] = d
  }
  return result
}
function mobileDrafts(input) {
  return Object.entries(mobileHints(input))
    .map(([id, hint]) => {
      const [kind, service, title] = slots[id]
      const { active, modern, mode, voice, ...fields } = hint
      const protocol = modern ? 'modern' : service
      const config = { protocol, ...fields }
      if (mode) config.model = modes[mode]
      if (voice) config.voices = [voice, ...voices.filter((v) => v !== voice)]
      const retained = ['服务类型']
      if (config.model) retained.push('内置模型')
      if (voice) retained.push('预置音色')
      if (config.timeoutSeconds) retained.push('请求超时')
      if (config.streaming != null || config.merge != null || config.concurrency != null)
        retained.push('制作参数')
      if (config.speed != null || config.pitch != null || config.language) retained.push('朗读参数')
      if (config.price != null || config.outputPrice != null || config.designPrice != null)
        retained.push(config.offPeak ? '峰谷费率' : '本地费率')
      return {
        mobileDraft: id,
        kind,
        protocol,
        title,
        active,
        config,
        retained: retained.join('、'),
      }
    })
    .sort((a, b) => Number(b.active) - Number(a.active))
}
module.exports = { mobileHints, mobileDrafts }
