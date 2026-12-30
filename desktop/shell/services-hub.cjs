'use strict'

const { setTimeout: delay } = require('node:timers/promises')

const { isIPv4 } = require('node:net')
const { lineFactor, speechMoods } = require('../ui/services-prosody.mjs')
const { models, tools, options, textValue } = require('./services-hub-models.cjs')
const mb = 1024 * 1024

function hubEndpoint(value) {
  const input = typeof value === 'string' ? value.trim() : ''
  const address = /^[0-9.]+:\d+$/.test(input) ? 'http://' + input : input
  const parts = /^(https?):\/\/([a-z0-9.-]+|\[::1\])(?::([0-9]{1,5}))?\/?$/i.exec(address)
  if (!parts || address.length > 256 || /sk-/i.test(address) || parts[3] === '0')
    throw new Error('Hub 地址只需主机与端口，无需账号、参数或 /api 路径。')
  let url
  try {
    url = new URL(address)
  } catch {
    throw new Error('请核对 Hub 地址和端口。')
  }
  const host = url.hostname
  if (parts[2].toLowerCase() !== host || url.port === '0') throw new Error('请填写完整 Hub 地址。')
  const lan = isIPv4(host) && /^(10\.|192\.168\.|172\.(?:1[6-9]|2[0-9]|3[01])\.)/.test(host)
  if (url.protocol !== 'https:' && !lan && !['localhost', '127.0.0.1', '[::1]'].includes(host))
    throw new Error('Hub 的明文 HTTP 仅限本机回环地址和可信私网 IPv4。')
  return url.href
}
function validateHub(p, value = {}) {
  const entry = models.find((m) => m.id === p.model)
  if (
    !entry ||
    p.voices.some((id) =>
      entry.type === 'preset' ? !entry.voices.includes(id) : !textValue(id, 128),
    )
  )
    throw new Error('请核对 Hub 模型与内置音色。')
  const instance = value.hubInstance ?? ''
  if (instance !== '' && !textValue(instance, 128))
    throw new Error('请填写有效的 Hub 实例名称或编号，或留空自动选择。')
  if (value.hubStyle && !textValue(value.hubStyle, 400)) throw new Error('请检查 Hub 说话风格。')
  p.requiresReference = entry.requiresReference
  p.acceptsReference = entry.acceptsReference
  p.hubInstance = instance
  p.hubStyle = p.model === 'qwen3_tts_customvoice' ? value.hubStyle || '' : ''
  const extra = options(p.model, value.hubExtra, false)
  p.hubExtra = Object.keys(extra).length ? JSON.stringify(extra) : ''
}

const iso = {
  chinese: 'zh',
  english: 'en',
  japanese: 'ja',
  korean: 'ko',
  french: 'fr',
  german: 'de',
  italian: 'it',
  portuguese: 'pt',
  russian: 'ru',
  spanish: 'es',
  arabic: 'ar',
}
const japaneseDelivery = [
  '',
  '喜びを込めて',
  '怒りを込めて',
  '悲しげに',
  '怯えた様子で',
  '驚いた調子で',
  'ささやくように',
  '緊張した様子で',
  '優しく',
  '問いかけるように',
]
function hubBody(model, voice, text, speed, profile = {}, speech = {}) {
  const entry = models.find((m) => m.id === model)
  if (!entry) throw new Error('不支持此 Hub 朗读模型。')
  const opts = options(model, profile.hubExtra)
  const request = { text, options: opts }
  const lang = typeof speech.language === 'string' ? speech.language.toLowerCase() : ''
  const code = Object.hasOwn(iso, lang) ? iso[lang] : lang
  const mood =
    textValue(speech.mood, 40) && !['自然', '平静', '中性'].includes(speech.mood) ? speech.mood : ''
  const guidance = (prompt) => {
    const parts = [prompt]
    if (code === 'en') parts.push('用英语自然朗读。')
    if (mood) parts.push('用' + mood + '的语气自然表达。')
    if ((!lang || code === 'zh') && Array.isArray(speech.readings)) {
      const hints = speech.readings
        .filter(
          (r) =>
            textValue(r?.word, 80) &&
            text.includes(r.word) &&
            textValue(r?.pinyin, 80) &&
            /^[a-zü1-5 '\-]+$/i.test(r.pinyin),
        )
        .slice(0, 10)
      if (hints.length)
        parts.push('读音提示，' + hints.map((r) => r.word + '读作' + r.pinyin).join('，') + '。')
    }
    return parts.filter(Boolean).join(' ')
  }
  if (model.startsWith('qwen3_tts_')) {
    const key = Object.keys(iso).find((k) => iso[k] === code && k !== 'arabic')
    request.language = opts.language || key || 'chinese'
    if (model === 'qwen3_tts_customvoice') {
      request.speaker = voice
      const message = guidance(profile.hubStyle)
      if (message) request.instruct = message
    }
    if (model === 'qwen3_tts_voicedesign') {
      request.instruct = guidance(voice)
      request.seed = opts.seed
      delete opts.seed
    }
  } else if (model.startsWith('index_tts2')) {
    if (model === 'index_tts2')
      request.language = opts.language || (['zh', 'en'].includes(code) ? code : 'auto')
    else opts.lang ??= ['zh', 'en', 'ja', 'es', 'ar'].includes(code) ? code : 'auto'
    if (profile.emotionId) {
      if (opts.emotion_vector || opts.emotion_text)
        throw new Error('情绪参考音与文本、向量不能同时使用。')
    } else if (opts.emotion_vector) opts.use_random_emotion = false
    else {
      if (
        !opts.emotion_text &&
        textValue(speech.mood, 40) &&
        !['自然', '平静', '中性'].includes(speech.mood)
      )
        opts.emotion_text = speech.mood
      if (opts.emotion_text) opts.use_emotion_text = true
    }
  } else
    switch (model) {
      case 'breeze-tts':
        opts.instruction = guidance(voice)
        break
      case 'irodori_tts':
        request.language = 'ja'
        opts.caption =
          voice +
          (japaneseDelivery[speechMoods.indexOf(mood)]
            ? ' ' + japaneseDelivery[speechMoods.indexOf(mood)] + '。'
            : '')
        break
      case 'omnivoice':
        request.instruct = guidance(voice)
        if (options(model, profile.hubExtra, false).speed == null) opts.speed = speed
        break
      case 'vibevoice':
        request.text = 'Speaker 1: ' + text.replace(/[\r\n]/g, ' ')
        break
      case 'supertonic':
        request.voice_id = voice
        request.language =
          opts.language || (['en', 'ko', 'es', 'pt', 'fr'].includes(code) ? code : 'en')
        if (options(model, profile.hubExtra, false).speaking_rate == null)
          opts.speaking_rate = speed
        break
      case 'vevo2':
        request.task_route = 'zero_shot_tts'
        break
    }
  delete opts.language
  if (model === 'index_tts2_5' || model === 'omnivoice') {
    const key = model === 'index_tts2_5' ? 'duration_factor' : 'speed'
    const ratio = lineFactor(speech)
    if (ratio !== 1)
      opts[key] = Math.max(
        0.5,
        Math.min(2, key === 'speed' ? opts[key] * ratio : opts[key] / ratio),
      )
  }
  return request
}

function identifier(id) {
  return typeof id === 'string' && /^[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,127}$/.test(id)
}
function safePath(path) {
  if (
    typeof path !== 'string' ||
    !path ||
    path.trim() !== path ||
    path.length > 2048 ||
    /[\p{Cc}]/u.test(path)
  )
    return false
  const part = path.replaceAll('\\', '/').replace(/^[a-zA-Z]:(?=\/)/, '')
  return !part.startsWith('//') && !part.includes(':') && !part.split('/').includes('..')
}
function audioBytes(value) {
  if (
    typeof value !== 'string' ||
    value.length < 60 ||
    value.length % 4 ||
    /[^A-Za-z0-9+/=]/.test(value) ||
    value.slice(0, -2).includes('=')
  )
    throw new Error('Hub 没有返回有效音频。')
  const bytes = Buffer.from(value, 'base64')
  if (bytes.length > 32 * mb) throw new Error('Hub 单轨音频超过 32 MiB。')
  return bytes
}
const label = (value, n) =>
  typeof value === 'string'
    ? value
        .replace(/[\p{Cc}]/gu, '')
        .trim()
        .slice(0, n)
    : ''
class HubSession {
  constructor(url, send) {
    this.root = hubEndpoint(url) + 'api/'
    this.send = send
  }
  async json(path, body, limit = mb) {
    const { bytes } = await this.send(this.root + path, body, limit)
    try {
      return JSON.parse(bytes.toString('utf8'))
    } catch {
      throw new Error('Hub 响应格式有误，请核对实例与服务器版本。')
    }
  }
  async catalog() {
    const items = await this.json('models', undefined, 4 * mb)
    if (
      !Array.isArray(items) ||
      items.some((m) => !identifier(m?.id)) ||
      new Set(items.map((m) => m.id)).size !== items.length
    )
      throw new Error('Hub 模型目录格式无效或编号重复。')
    return { ids: items.map((m) => m.id), instances: await this.instances() }
  }
  async instances() {
    const instances = await this.json('instances')
    if (!Array.isArray(instances)) throw new Error('Hub 未返回实例列表。')
    const ready = instances.filter(
      (x) => x?.status === 'READY' && identifier(x.id) && identifier(x.modelId),
    )
    if (new Set(ready.map((x) => x.id)).size !== ready.length)
      throw new Error('Hub 实例编号重复，无法安全选择。')
    return ready.map((x) => ({
      id: x.id,
      modelId: x.modelId,
      name: label(x.instanceName, 80),
      backend: label(x.backend, 20),
    }))
  }
  async ready(model, id, allowName = false) {
    const choices = (await this.instances()).filter((x) => x.modelId === model)
    let target = choices.find((x) => !id || id === x.id)
    if (!target && allowName && id) {
      const named = choices.filter((x) => x.name === id)
      if (named.length > 1) throw new Error('有多个同名实例，请指定实例编号。')
      target = named[0]
    }
    if (!target) throw new Error('没有匹配的就绪实例，请检查 Hub 中选定的模型与实例编号。')
    return target.id
  }
  async voices() {
    const values = await this.json('voices', undefined, 4 * mb)
    if (!Array.isArray(values)) throw new Error('Hub 音色库格式不正确。')
    const result = new Map()
    for (const item of values) {
      const id = Number.isSafeInteger(item?.vid) ? String(item.vid) : item?.vid
      if (!identifier(id) || !safePath(item.path)) continue
      if (result.has(id)) throw new Error('Hub 音色编号重复。')
      const text = [item.reference_text, item.text].find((t) => textValue(t, 400)) || ''
      result.set(id, { id, name: label(item.name, 80) || id, path: item.path, text })
    }
    return result
  }
  async upload(bytes) {
    if (!Buffer.isBuffer(bytes) || !bytes.length || bytes.length > 32 * mb)
      throw new Error('Hub 单份 WAV 最大 32 MiB。')
    const result = await this.json('audio/upload', bytes)
    if (!safePath(result?.path)) throw new Error('Hub 上传返回的音频路径无效。')
    return result.path
  }
  async submit(model, instanceId, request) {
    const job = await this.json('tasks', { instanceId, request })
    if (
      !identifier(job?.id) ||
      (job.modelId !== undefined && job.modelId !== model) ||
      (job.instanceId !== undefined && job.instanceId !== instanceId)
    )
      throw new Error('Hub 任务编号或模型不匹配。')
    return { id: job.id, model, instanceId }
  }
  async poll({ id, model, instanceId }) {
    const state = await this.json('tasks/' + id)
    if (
      state?.id !== id ||
      (state.modelId !== undefined && state.modelId !== model) ||
      (state.instanceId !== undefined && state.instanceId !== instanceId)
    )
      throw new Error('Hub 任务状态与请求不匹配。')
    if (['QUEUED', 'RUNNING', 'FAILED', 'CANCELLED'].includes(state.status)) return state.status
    if (state.status === 'DONE' && state.modelId === model) return state.status
    throw new Error('Hub 任务状态与请求不匹配。')
  }
  async result(id) {
    const obj = await this.json('tasks/' + id + '/result', undefined, 48 * mb)
    if (!obj || typeof obj !== 'object' || Array.isArray(obj) || !Object.keys(obj).length)
      throw new Error('Hub 未返回有效任务结果。')
    return obj
  }
}
async function submitSpeech(hub, profile, request, ref, upload = (fn) => fn()) {
  const { model } = profile
  const entry = models.find((m) => m.id === model)
  if (!entry || (!ref && entry.requiresReference) || (ref && !entry.acceptsReference))
    throw new Error('请核对 Hub 模型与参考音绑定。')
  if (ref && entry.needsText && !ref.text?.trim()) throw new Error('请提供参考音的逐字原文。')
  const instanceId = await hub.ready(model, profile.hubInstance, true)
  const body = structuredClone(request)
  if (ref) {
    let directory
    const locate = async (sample, kind) => {
      if (!sample.vid) return upload(() => hub.upload(Buffer.from(sample.audio, 'base64')), kind)
      directory ??= await hub.voices()
      const row = directory.get(sample.vid)
      if (!row || (entry.acceptsText && row.text && row.text !== sample.text))
        throw new Error('Hub 音色已变化，请重新选择参考音。')
      return row.path
    }
    const path = await locate(ref, 'voice')
    if (!safePath(path)) throw new Error('Hub 音色已不可用，请重新选择参考音。')
    if (model === 'vibevoice') {
      if (path.includes(',')) throw new Error('VibeVoice 单人参考音路径不能包含逗号。')
      body.options.voice_samples = path
    } else body.voice_ref = path
    if (entry.acceptsText && ref.text) body.reference_text = ref.text
    if (ref.emotion) {
      if (!profile.emotionId || !model.startsWith('index_tts2'))
        throw new Error('情绪参考音不适用于该模型。')
      body.audio = await locate(ref.emotion, 'emotion')
    }
  }
  // Exactly one submission. An interrupted response never implies rejection.
  return hub.submit(model, instanceId, body)
}
async function hubAudio(profile, request, send, ref, progress = {}) {
  const { model, url } = profile
  const timeout = profile.timeoutSeconds ? profile.timeoutSeconds * 1000 : undefined
  // Queueing and inference share one deadline. Individual slow polls must
  // not restart that clock. Retrying a saved job does not resubmit it.
  let until
  const timedSend = (target, body, limit) => {
    const remaining = until == null ? timeout : until - Date.now()
    if (remaining != null && remaining <= 0) throw Error('等待 Hub 任务超时，请稍后继续取回。')
    return send(
      target,
      body,
      limit,
      remaining != null && !timeout ? Math.min(remaining, 90000) : remaining,
    )
  }
  const hub = new HubSession(url, timedSend)
  let job = progress.task
  if (!job) {
    job = await submitSpeech(hub, profile, request, ref, progress.upload)
    await progress.remember?.(job)
  }
  until = Date.now() + (timeout ?? 15 * 60000)
  while (Date.now() < until) {
    const status = await hub.poll(job)
    if (status === 'DONE') {
      until = undefined
      if (model === 'vevo2') {
        const result = await hub.result(job.id)
        return {
          bytes: audioBytes(result.audio || result.named_audio_outputs?.[0]?.audio),
          mime: 'audio/wav',
        }
      }
      return timedSend(hub.root + 'history/' + model + '/' + job.id + '/audio', undefined, 32 * mb)
    }
    if (!['QUEUED', 'RUNNING'].includes(status)) {
      const error = new Error('Hub 任务未完成，请检查服务器。')
      error.ended = true
      throw error
    }
    await delay(Math.min(1200, Math.max(0, until - Date.now())))
  }
  throw new Error('等待 Hub 任务超时，请稍后继续取回。')
}

module.exports = {
  models,
  tools,
  validateHub,
  hubEndpoint,
  hubBody,
  hubAudio,
  HubSession,
  identifier,
  audioBytes,
}
