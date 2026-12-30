'use strict'

// audio.cpp Hub 0.0.6. Discovery annotates this local catalogue. It cannot
// supply parameter names, upload locations, endpoints or new request types.
const integer = (min, max, value) => ({ min, max, value, integer: true })
const decimal = (min, max, value) => ({ min, max, value })
const choice = (values, value) => ({ values, value })
const steps = (n) => integer(1, 100, n)
const seed = integer(0, 2147483647, 0)
const topP = decimal(0, 1, 1)
const topK = integer(0, 200, 50)
const maxTokens = (value) => integer(50, 8192, value)
const qwen = {
  language: choice([
    'Auto',
    'chinese',
    'english',
    'japanese',
    'korean',
    'french',
    'german',
    'italian',
    'portuguese',
    'russian',
    'spanish',
  ]),
  temperature: decimal(0.1, 2, 0.9),
  top_k: topK,
  top_p: topP,
  repetition_penalty: decimal(1, 2, 1.05),
  text_chunk_size: integer(1, 65536, 8192),
  max_tokens: integer(1, 65536, 8192),
}
const index = {
  seed,
  emotion_alpha: decimal(0, 1, 1),
  temperature: decimal(0.1, 2, 0.8),
  top_p: decimal(0, 1, 0.8),
  top_k: integer(0, 100, 30),
  repetition_penalty: decimal(1, 20, 10),
  max_tokens: maxTokens(1500),
  interval_silence_ms: integer(0, 5000, 200),
  emotion_vector: { vector: true },
  emotion_text: { length: 300 },
}
const moss = (n) => ({
  temperature: decimal(0.1, 3, 1.7),
  top_p: decimal(0, 1, 0.8),
  top_k: integer(0, 200, 25),
  max_tokens: maxTokens(n),
})
const fields = {
  'breeze-tts': {
    seed,
    guidance_scale: decimal(0, 10, 1),
    text_chunk_size: integer(1, 65536, 600),
    text_chunk_mode: choice(['default', 'tag_aware', 'japanese', 'endline'], 'default'),
    max_tokens: integer(1, 65536, 1500),
    temperature: decimal(0, 10, 0.9),
    depth_temperature: decimal(0, 10, 0.9),
    top_k: integer(0, 2147483647, 50),
    top_p: topP,
  },
  index_tts2: { ...index, language: choice(['auto', 'zh', 'en']) },
  index_tts2_5: {
    ...index,
    lang: choice(['auto', 'zh', 'en', 'ja', 'es', 'ar']),
    duration_factor: decimal(0.5, 2, 1),
  },
  miotts: {
    max_tokens: integer(50, 4096, 700),
    temperature: decimal(0.1, 2, 0.8),
    top_k: topK,
    top_p: topP,
  },
  irodori_tts: { num_inference_steps: integer(1, 200, 40) },
  moss_tts_local: moss(4096),
  moss_tts_nano: moss(300),
  omnivoice: {
    guidance_scale: decimal(0, 20, 2),
    num_inference_steps: steps(32),
    speed: decimal(0.5, 2, 1),
  },
  vibevoice: {
    seed,
    guidance_scale: decimal(0, 5, 1.3),
    num_inference_steps: steps(10),
    max_length_times: decimal(0.1, 10, 2),
    temperature: decimal(0.05, 2, 1),
    top_p: decimal(0.05, 1, 1),
    do_sample: { value: false },
  },
  qwen3_tts_base: qwen,
  qwen3_tts_customvoice: qwen,
  qwen3_tts_voicedesign: { ...qwen, seed, do_sample: { value: true } },
  supertonic: {
    language: choice(['en', 'ko', 'es', 'pt', 'fr']),
    num_inference_steps: steps(8),
    speaking_rate: decimal(0.5, 2, 1.05),
  },
  vevo2: {},
  voxcpm2: {
    guidance_scale: decimal(0, 20, 2),
    temperature: decimal(0.1, 2, 1),
    max_tokens: maxTokens(4096),
    num_inference_steps: steps(10),
    retry_badcase: { value: true },
  },
  citrinet_asr: {},
  higgs_audio_stt: { max_new_tokens: integer(16, 8192, 1024) },
  hviske_asr: {
    temperature: decimal(0, 2, 1),
    top_p: topP,
    top_k: topK,
    num_beams: integer(1, 8, 1),
  },
  nemotron_asr: { max_tokens: integer(16, 8192, 1024) },
  qwen3_asr: { max_new_tokens: integer(16, 4096, 512) },
  vibevoice_asr: { max_new_tokens: integer(1024, 65536, 32768) },
  qwen3_forced_aligner: {},
  htdemucs: {},
  mel_band_roformer: {},
  miocodec: {},
  stable_audio: {
    duration_seconds: integer(1, 190, 120),
    num_inference_steps: steps(8),
    guidance_scale: decimal(0, 20, 1),
    negative_prompt: { length: 600 },
  },
}
function hint(field) {
  if (field.values) return field.values.join(' / ')
  if (field.vector) return '依次填喜、怒、哀、惧、反感、低落、惊讶、自然，8 个 0 到 1 的数值'
  if (field.length) return '文本，最多 ' + field.length + ' 字'
  if (typeof field.value === 'boolean') return 'true / false'
  return (field.integer ? '整数 ' : '数值 ') + field.min + '–' + field.max
}
function hints(id) {
  return Object.entries(fields[id])
    .map(([k, f]) => k + ' · ' + hint(f) + (f.value == null ? '' : '（默认 ' + f.value + '）'))
    .join('\n')
}
function textValue(s, max) {
  return (
    typeof s === 'string' &&
    s.trim() &&
    s.length <= max &&
    !/[\p{Cc}]|:\/\/|[A-Za-z]:[\\/]|\\\\|sk-|bearer\s/iu.test(s)
  )
}
function checked(field, value) {
  if (field.values) return field.values.includes(value)
  if (field.vector)
    return (
      Array.isArray(value) &&
      value.length === 8 &&
      value.every((n) => Number.isFinite(n) && n >= 0 && n <= 1)
    )
  if (field.length) return textValue(value, field.length)
  if (typeof field.value === 'boolean') return typeof value === 'boolean'
  return (
    Number.isFinite(value) &&
    value >= field.min &&
    value <= field.max &&
    (!field.integer || Number.isInteger(value))
  )
}
function options(id, extra = '', includeDefaults = true) {
  if (!Object.hasOwn(fields, id)) throw new Error('Hub 模型不受支持。')
  const schema = fields[id]
  let input
  try {
    if (typeof extra !== 'string' || extra.length > 1200) throw new Error()
    input = JSON.parse(extra.trim() || '{}')
    if (!input || typeof input !== 'object' || Array.isArray(input)) throw new Error()
  } catch {
    throw new Error('Hub 附加参数请填写单层 JSON 对象，最多 1200 字。')
  }
  const out = {}
  if (includeDefaults) {
    for (const [k, f] of Object.entries(schema)) {
      if (f.value !== undefined && (id !== 'breeze-tts' || ['seed', 'guidance_scale'].includes(k)))
        out[k] = f.value
    }
  }
  for (const k of Object.keys(input)) {
    if (!Object.hasOwn(schema, k)) throw new Error('此模型不支持填写的参数，请查看可用字段。')
    if (!checked(schema[k], input[k])) throw new Error(k + ' 请填写' + hint(schema[k]) + '。')
    out[k] = input[k]
  }
  if (out.emotion_vector && out.emotion_text) throw new Error('情绪向量和情绪文本只能填一种。')
  return out
}
const presets = [
  'Vivian',
  'Aiden',
  'Dylan',
  'Eric',
  'Ono_anna',
  'Ryan',
  'Serena',
  'Sohee',
  'Uncle_fu',
]
const models = [
  ['breeze-tts', 'BreezeTTS 2', 'prompt', ['自然清晰的中文旁白']],
  ['qwen3_tts_customvoice', 'Qwen3 TTS CustomVoice', 'preset', presets],
  ['qwen3_tts_voicedesign', 'Qwen3 TTS VoiceDesign', 'prompt', ['温和沉稳的中文旁白']],
  ['qwen3_tts_base', 'Qwen3 TTS Base', 'reference'],
  ['index_tts2', 'Index TTS 2', 'reference'],
  ['index_tts2_5', 'Index TTS 2.5', 'reference'],
  ['miotts', 'MioTTS', 'reference'],
  ['vevo2', 'Vevo 2 · 参考音朗读', 'reference'],
  ['omnivoice', 'OmniVoice', 'prompt', ['自然清晰的中文旁白']],
  ['moss_tts_local', 'MOSS TTS Local'],
  ['moss_tts_nano', 'MOSS TTS Nano'],
  ['vibevoice', 'VibeVoice 1.5B'],
  ['voxcpm2', 'VoxCPM2'],
  ['irodori_tts', 'Irodori TTS · 日语', 'prompt', ['明るく自然な声']],
  [
    'supertonic',
    'Supertonic',
    'preset',
    ['M1', 'M2', 'M3', 'M4', 'M5', 'F1', 'F2', 'F3', 'F4', 'F5'],
  ],
].map(([id, title, type = 'single', voices = ['默认音色']]) => ({
  id,
  title,
  voices,
  type,
  hint: hints(id),
  acceptsReference: type !== 'preset' && id !== 'qwen3_tts_voicedesign',
  requiresReference: type === 'reference',
  needsText: ['breeze-tts', 'omnivoice'].includes(id),
  acceptsText: [
    'breeze-tts',
    'omnivoice',
    'moss_tts_local',
    'moss_tts_nano',
    'qwen3_tts_base',
    'voxcpm2',
  ].includes(id),
}))
const vevoRoutes = {
  style_preserved_vc: '换声 · 保留风格',
  style_converted_vc: '换声 · 转换风格',
  editing: '音频编辑',
  zero_shot_tts: '参考音朗读',
  text_to_singing: '文字转歌声',
  svs: '歌声合成',
  style_preserved_svc: '歌声转换 · 保留风格',
  style_converted_svc: '歌声转换 · 转换风格',
  singing_style_conversion: '演唱风格转换',
  humming_to_singing: '哼唱转歌声',
  instrument_to_singing: '乐器转歌声',
}
const tools = [
  ['citrinet_asr', 'Citrinet ASR', '识别'],
  ['higgs_audio_stt', 'Higgs Audio STT', '识别', ['en', 'auto', 'zh', 'ja', 'ko']],
  ['hviske_asr', 'Hviske ASR', '识别', ['da']],
  ['nemotron_asr', 'Nemotron ASR', '识别', ['auto', 'en-US', 'da-DK']],
  ['qwen3_asr', 'Qwen3 ASR', '识别', ['auto', 'zh', 'en', 'ja', 'ko', 'yue']],
  ['vibevoice_asr', 'VibeVoice ASR', '识别'],
  ['qwen3_forced_aligner', 'Qwen3 强制对齐', '对齐', ['zh', 'en', 'ja', 'ko', 'yue']],
  ['htdemucs', 'HTDemucs', '分离'],
  ['mel_band_roformer', 'Mel-Band RoFormer', '分离'],
  ['miocodec', 'MioCodec', '换声'],
  ['stable_audio', 'Stable Audio', '音频生成'],
  ['vevo2', 'Vevo 2', 'Vevo 2'],
].map(([id, title, group, languages = []]) => ({
  id,
  title,
  group,
  languages,
  hint: hints(id),
  routes: id === 'vevo2' ? vevoRoutes : null,
}))

module.exports = { models, tools, options, textValue }
