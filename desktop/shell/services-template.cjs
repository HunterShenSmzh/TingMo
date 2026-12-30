'use strict'

const { lineFactor, speechMoods } = require('../ui/services-prosody.mjs')
const { voiceParameters, customMeter } = require('../ui/services-custom.mjs')

// Mirrors Android's expandSpeechTemplate in EngineTransport.kt. Substitution
// happens on parsed JSON values only. A sentence can never create fields.
const reserved = new Set([
  'authorization',
  'apikey',
  'token',
  'password',
  'secret',
  'cookie',
  'key',
  'accesskey',
  'accesstoken',
  'headers',
  'apikeyheader',
  'url',
  'endpoint',
  'host',
  'path',
  'filepath',
  'book',
  'bookid',
  'batchid',
  'profileid',
  'servicerevision',
  'proto',
  'prototype',
  'constructor',
])
const slot = /\{\{([a-z_]+)\}\}/g
const mossReserved = new Set([
  'fileid',
  'webhookurl',
  'webhook',
  'voiceurl',
  'voicedata',
  'callback',
  'callbackurl',
  'streamformat',
  'expecteddurationsec',
  'referenceaudio',
  'referencetext',
])
const languages = {
  Chinese: 'zh',
  English: 'en',
  Japanese: 'ja',
  Korean: 'ko',
  French: 'fr',
  German: 'de',
  Spanish: 'es',
  Russian: 'ru',
}
const sensitive =
  /(?:^|\s)(?:sk-\S+|Bearer\s+\S+)|:\/\/|[a-z]:[\\/]|\\\\|(?:^|\s)\/(?:[^/\s]+\/)+/iu

function field(value, max = 2000) {
  if (
    typeof value !== 'string' ||
    value.length > max ||
    /[\p{Cc}]/u.test(value) ||
    sensitive.test(value) ||
    !value.isWellFormed()
  )
    throw new Error('请检查模板参数，不要包含地址、文件路径、密钥或控制字符。')
  return value
}
function number(value, low, high) {
  if (!Number.isFinite(value) || value < low || value > high)
    throw new Error('请检查自定义语速、音调或停顿参数。')
  return value
}
function language(value) {
  const match = Object.keys(languages).find(
    (name) =>
      name === value || languages[name] === value || languages[name] === value?.split?.('-')[0],
  )
  if (!match) throw new Error('请选择支持的朗读语言。')
  return match
}
function hints(value, readings, text) {
  if (!Array.isArray(value) || value.length > 128) throw new Error('请检查读音与停顿标记。')
  if (readings)
    return value
      .map((r) => ({ word: field(r?.word, 80), pinyin: field(r?.pinyin, 256) }))
      .filter((r) => r.word && text.includes(r.word) && /^[a-zü1-5 '\\-]+$/i.test(r.pinyin))
  return value
    .map((p) => ({ offset: number(p?.offset, 1, 8500), ms: number(p?.ms, 1, 10000) }))
    .filter((p) => Number.isInteger(p.offset) && p.offset < text.length)
}

function expand(template, params, mossModel) {
  let root
  try {
    if (typeof template !== 'string' || template.length > 8000) throw new Error()
    root = JSON.parse(template)
    if (!root || Array.isArray(root) || typeof root !== 'object') throw new Error()
  } catch {
    throw new Error('请求模板应为 JSON 对象，最多 8000 个字符。')
  }
  if (mossModel) {
    if (
      template.length > 6000 ||
      root.model !== mossModel ||
      root.voice_id !== '{{voice_id}}' ||
      root.input !== '{{input}}'
    )
      throw new Error('MOSS 模板应保留所选模型、voice_id 和 input 的完整占位符，最多 6000 个字符。')
    if (
      root.response_format !== 'mp3' ||
      ('stream' in root && root.stream !== false) ||
      ('async' in root && root.async !== false) ||
      ('delivery_method' in root && root.delivery_method !== 'audio')
    )
      throw new Error('请使用同步 MP3 作为 MOSS 模板，流式合成时会自动适配。')
  }
  let inserts = 0,
    references = 0,
    transcript = false
  function value(v, depth) {
    if (depth > (mossModel ? 10 : 12)) throw new Error('请求模板嵌套过深。')
    if (Array.isArray(v)) return v.map((entry) => value(entry, depth + 1))
    if (v && typeof v === 'object') {
      const result = Object.create(null)
      for (const [key, child] of Object.entries(v)) {
        const normalized = key.toLowerCase().replace(/[^a-z]/g, '')
        if (
          reserved.has(normalized) ||
          (mossModel && mossReserved.has(normalized)) ||
          key.includes('{{') ||
          sensitive.test(key)
        ) {
          throw new Error('请求模板不能包含密钥、请求头、地址或动态字段名。')
        }
        result[key] = value(child, depth + 1)
      }
      return result
    }
    if (typeof v === 'number' && !Number.isFinite(v)) throw new Error('请检查模板数字范围。')
    if (typeof v !== 'string') return v
    if (sensitive.test(v)) throw new Error('请勿在模板中填写密钥或地址。')
    if (/[{}]{2}/.test(v.replace(slot, ''))) throw new Error('模板占位符格式有误。')
    function resolve(_, name) {
      if (!Object.hasOwn(params, name)) throw new Error('模板包含不支持的占位符。')
      if (name === 'input' || name === 'text') inserts++
      if (name === 'reference_audio') references++
      if (name === 'reference_text') transcript = true
      return params[name]
    }
    const whole = v.match(/^\{\{([a-z_]+)\}\}$/)
    return whole ? resolve(...whole) : v.replace(slot, resolve)
  }
  const body = value(root, 0)
  if (inserts !== 1) throw new Error('请在模板中用一次 {{input}} 或 {{text}} 插入朗读稿。')
  if (references > 1 || (transcript && !references))
    throw new Error('模板中参考音只能插入一次，参考文本须与参考音一起使用。')
  return { body, requiresReference: references === 1 }
}

function mossBody(profile, speech, text, voice) {
  const name = Object.hasOwn(languages, speech.language) ? speech.language : 'Chinese'
  const params = {
    voice_id: field(voice, 128),
    language: name === 'Spanish' ? 'Spanish (Spain)' : name,
    input: text,
  }
  const stream = profile.streaming !== false || speech.streaming === true
  let body
  if (profile.mossTemplate) {
    body = expand(
      profile.mossTemplate,
      {
        ...params,
        role: field(speech.role || '旁白', 128),
        mood: field(speech.mood || '自然', 64),
      },
      profile.model,
    ).body
  } else {
    body = {
      model: profile.model,
      ...params,
      stream: false,
      response_format: 'mp3',
      delivery_method: 'audio',
    }
  }
  if (stream) {
    delete body.sample_rate
    delete body.delivery_method
    delete body.async
    Object.assign(body, { stream: true, stream_format: 'sse', response_format: 'pcm' })
  }
  return body
}

// The optional reference is resolved from the account's local store. Keep the
// renderer's speech object and all bookkeeping fields out of the template map.
function build(profile, speech, voice, speed, reference) {
  const lang = language(speech.language || profile.language || 'Chinese')
  if (profile.autoCast && speech.actorBrief) field(speech.actorBrief, 400)
  const params = voiceParameters(profile, speech)
  const role = field(speech.role || '旁白', 64)
  const mood = field(speech.mood || '自然', 64)
  const moodId = speechMoods.indexOf(mood)
  return expand(profile.template, {
    model: field(profile.model, 160),
    voice: field(voice, 128),
    voice_id: voice,
    input: speech.text,
    text: speech.text,
    speed: Number((speed * number(profile.speed ?? 1, 0.25, 4) * lineFactor(speech)).toFixed(4)),
    pitch: number(profile.pitch ?? 1, 0.25, 4),
    role,
    speaker: role,
    mood,
    emotion: mood,
    mood_id: Math.max(moodId, 0),
    language: lang,
    lang: languages[lang],
    prompt: field(params.prompt),
    style: field(params.style),
    age: field(speech.age || 'unknown', 24),
    gender: field(speech.gender || 'neutral', 24),
    cue_id: Number.isSafeInteger(speech.cueId) && speech.cueId > 0 ? speech.cueId : 1,
    is_narrator: role === '旁白',
    pause_ms: number(speech.pauseMs ?? 0, 0, 120000),
    pauses: hints(speech.pauses ?? [], false, speech.text),
    readings: hints(speech.readings ?? [], true, speech.text),
    reference_audio: reference?.audio ?? '<WAV Base64>',
    reference_text: reference?.text ?? '样音文本',
    format: profile.format,
  })
}
function customBody(profile, speech, voice, speed, reference) {
  return build(profile, speech, voice, speed, reference).body
}

function customProfile(value) {
  const { template, response = '' } = value
  if (
    typeof response !== 'string' ||
    response.length > 256 ||
    (response && !response.split('.').every((field) => /^[a-zA-Z0-9_-]+$/.test(field)))
  )
    throw new Error('请使用 data.0.audio 这样的 Base64 字段路径。')
  const { requiresReference } = build(value, { text: '测试。' }, value.voices[0], 1)
  return {
    ...customMeter(value),
    template,
    response,
    requiresReference,
    prompt: value.prompt ?? '',
    language: language(value.language || 'Chinese'),
    speed: value.speed ?? 1,
    pitch: value.pitch ?? 1,
  }
}

function responseData(bytes, path) {
  let v = JSON.parse(bytes.toString('utf8'))
  for (const key of path.split('.')) {
    if (!v || typeof v !== 'object' || !Object.hasOwn(v, key)) throw new Error()
    v = v[key]
  }
  return v.replace(/^data:audio\/[a-z0-9.+_-]+;base64,/i, '').replace(/[\r\n]/g, '')
}

module.exports = { customBody, customProfile, responseData, mossBody }
