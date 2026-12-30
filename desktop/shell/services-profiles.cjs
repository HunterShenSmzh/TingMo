'use strict'

const { randomUUID, createHash } = require('node:crypto')
const { online, fishModels } = require('./services-audio.cjs')
const { options } = require('./services-hub-models.cjs')

function supportsEmotion(profile) {
  return profile.protocol === 'hub' && ['index_tts2', 'index_tts2_5'].includes(profile.model)
}
function checkEmotion(profile) {
  if (!supportsEmotion(profile)) throw new Error('只有 Index TTS 2 和 2.5 可以使用独立情绪参考音。')
  const opts = options(profile.model, profile.hubExtra, false)
  if (opts.emotion_vector || opts.emotion_text)
    throw new Error('情绪参考音、情绪文本和情绪向量只能使用一种，请先解除绑定或清空冲突参数。')
}

const kinds = ['speech', 'chat']
function rates(profile, values) {
  const config = { ...profile, price: values.price }
  if (profile.protocol === 'moss') config.designPrice = values.designPrice ?? profile.designPrice
  if (profile.outputPrice !== undefined) {
    config.outputPrice = values.outputPrice
    config.cachedPrice = values.cachedPrice
    if (profile.protocol === 'deepseek' && Object.hasOwn(values, 'offPeak'))
      config.offPeak = values.offPeak
    if (profile.protocol === 'anthropic') config.writePrice = values.writePrice
  }
  return config
}

function readProfiles(data, validate) {
  data.profiles ??= []
  if (!Array.isArray(data.profiles) || data.profiles.length > 100) throw new Error()
  for (const item of data.profiles) {
    if (
      !kinds.includes(item.kind) ||
      !validName(item.name) ||
      typeof item.id !== 'string' ||
      !/^[a-f0-9-]{36}$/.test(item.id)
    )
      throw new Error()
    const p = item.value
    item.value = restore(
      { ...validate(item.kind, p), secret: p.secret, linked: p.linked === true },
      p,
    )
  }
}
function restore(value, prior) {
  if (
    value.protocol === 'moss' &&
    value.secret &&
    value.secret === prior?.secret &&
    prior.mossOwner
  )
    value.mossOwner = prior.mossOwner
  if (
    (value.requiresReference || value.acceptsReference) &&
    prior &&
    value.protocol === prior.protocol &&
    value.model === prior.model &&
    value.url === prior.url &&
    value.auth === prior.auth &&
    value.template === prior.template &&
    value.secret === prior.secret
  ) {
    value.references = (prior.references ?? [])
      .filter((r) => value.voices.includes(r.voice) && /^[a-f0-9-]{36}$/.test(r.id))
      .map(({ voice, id, sampleSource, fingerprint }) => ({
        voice,
        id,
        ...(/^[a-f0-9]{64}$/.test(sampleSource) ? { sampleSource } : {}),
        ...(/^[a-f0-9]{64}$/.test(fingerprint) ? { fingerprint } : {}),
      }))
    // Pin the approved recording rather than a reusable voice name.
    if (value.references.some((r) => r.id === prior.narratorRef))
      value.narratorRef = prior.narratorRef
    if (prior.emotionId && /^[a-f0-9-]{36}$/.test(prior.emotionId)) {
      checkEmotion(value)
      value.emotionId = prior.emotionId
    }
  }
  return value
}
function validName(value) {
  return (
    typeof value === 'string' &&
    value === value.trim() &&
    value.length > 0 &&
    value.length <= 40 &&
    !/[\p{Cc}]|:\/|\\|sk-|bearer\s/iu.test(value)
  )
}
function profiles(data) {
  return data.profiles.map(({ name, id, kind, value }) => ({
    name,
    id,
    kind,
    protocol: value.protocol,
    model: value.model,
    host: new URL(value.url).host,
    hasKey: !!value.secret,
    linked: value.linked === true,
    voices: value.voices?.length || 0,
    price: value.price,
    outputPrice: value.outputPrice,
  }))
}

// Only accept validated profiles with a main-process protected credential.
function addProfile(data, { name, kind, confirmed }, current) {
  if (!kinds.includes(kind) || !current || !validName(name))
    throw new Error('请先保存服务，再填写 1 到 40 字的配置名称。')
  if (data.profiles.length >= 100) throw new Error('最多保存 100 份常用配置。')
  if (current.secret && confirmed !== true)
    throw new Error('请确认保留此配置使用的加密凭据或本机关联。')
  if (data.profiles.some((item) => item.kind === kind && item.name === name))
    throw new Error('已有同名配置，请换一个名称。')
  data.profiles.push({ id: randomUUID(), name, kind, value: structuredClone(current) })
}

function manage(data, p, validate) {
  if (p.revision !== data.revision) throw new Error('服务设置已改变，请重新打开。')
  const { kind, op } = p
  if (!kinds.includes(kind)) throw new Error('请选择语音服务或文字模型。')
  const current = data[kind]
  if (op === 'rates') {
    if (!current) throw new Error('请先配置服务。')
    data[kind] = restore(
      {
        ...validate(kind, rates(current, p)),
        secret: current.secret,
        linked: current.linked === true,
      },
      current,
    )
  } else if (op === 'profileSave') {
    addProfile(data, p, current)
  } else {
    const i = data.profiles.findIndex((v) => v.id === p.id && v.kind === kind)
    if (i < 0 || p.confirmed !== true) throw new Error('请先选择并确认要操作的配置。')
    if (op === 'profileApply')
      require('./services-providers.cjs').activate(
        data,
        kind,
        structuredClone(data.profiles[i].value),
        p.remember,
      )
    else if (op === 'profileDelete') data.profiles.splice(i, 1)
    else throw new Error('未知配置操作。')
  }
  data.revision++
}

function route(data, id) {
  if (id == null || id === '') return data.speech
  const saved = data.profiles.find((p) => p.kind === 'speech' && p.id === id)
  if (!saved) throw new Error('角色绑定的语音配置不存在，请重新选声。')
  return saved.value
}

function routeScope(p, id = '') {
  if (!p) return ''
  return createHash('sha256')
    .update(JSON.stringify([p.protocol, id || '', new URL(p.url).href, p.model]))
    .digest('hex')
}
function narratorVoice(profile) {
  const ref = profile.references?.find((r) => r.id === profile.narratorRef)
  return ref && profile.voices.includes(ref.voice) ? online + ref.voice : ''
}
function routes(data) {
  const all = [
    { id: '', name: '当前服务', value: data.speech },
    ...data.profiles.filter((p) => p.kind === 'speech'),
  ]
  return all
    .filter(({ value: p }) => p && (p.secret || ['openai', 'custom', 'hub'].includes(p.protocol)))
    .map(({ id, name, value: p }) => ({
      id,
      scope: routeScope(p, id),
      // Fish IDs are portable within the same service. Keep the exact model
      // scope above for actual requests, receipts, recordings and estimates.
      ...(p.protocol === 'fish' && !p.fishInline && !id
        ? {
            voiceScopes: fishModels
              .filter((m) => m !== p.model)
              .map((model) => routeScope({ ...p, model }, id)),
          }
        : {}),
      label: name,
      voices: p.voices.map((v) => online + v),
      host: new URL(p.url).host,
      model: p.model,
      protocol: p.protocol,
      merge: p.merge === true,
      concurrency: p.protocol === 'moss' ? (p.concurrency ?? 2) : 1,
      price: p.price,
      ...(p.metering ? { metering: p.metering, reserveSeconds: p.reserveSeconds } : {}),
      ...(p.protocol === 'custom' && p.autoCast
        ? { briefFields: require('../ui/services-custom.mjs').voiceSpec(p.template).fields }
        : {}),
      requiresReference: !!p.requiresReference,
      supportsLineRate:
        (p.protocol === 'custom' && p.template.includes('{{speed}}')) ||
        (p.protocol === 'hub' && ['index_tts2_5', 'omnivoice'].includes(p.model)),
      acceptsReference: !!(p.requiresReference || p.acceptsReference),
      acceptsEmotion: supportsEmotion(p),
      hasEmotion: !!p.emotionId,
      plain: p.protocol === 'hub' && p.url.startsWith('http:'),
      references: (p.references || []).map((r) => online + r.voice),
      narratorVoice: narratorVoice(p),
    }))
}
module.exports = {
  readProfiles,
  profiles,
  manage,
  route,
  routes,
  restore,
  routeScope,
  addProfile,
  checkEmotion,
}
