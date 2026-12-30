// The service and the picker must agree on what a custom template actually
// sends. Use parsed values so escaped JSON braces behave like plain ones.
export function voiceSpec(template) {
  const slots = new Set(
    Array.from(JSON.stringify(JSON.parse(template)).matchAll(/\{\{([a-z_]+)\}\}/g), (m) => m[1]),
  )
  const fields = ['role', 'age', 'gender', 'prompt', 'style'].filter(
    (name) => slots.has(name) || (name === 'role' && slots.has('speaker')),
  )
  return {
    ids: slots.has('voice') || slots.has('voice_id'),
    description: slots.has('prompt') || slots.has('style'),
    fields,
  }
}

// A model driven by role parameters still needs a local selection label,
// but that label is never an ID in its HTTP request.
export function parameterVoice(template) {
  if (typeof template !== 'string' || template.length > 8000) return false
  try {
    const spec = voiceSpec(template)
    return (
      !spec.ids &&
      !!spec.fields.length &&
      !JSON.stringify(JSON.parse(template)).includes('{{reference_audio}}')
    )
  } catch {
    return false
  }
}

export function voiceParameters(profile, speech) {
  const brief = profile.autoCast ? speech.actorBrief || '' : ''
  const base = profile.prompt || ''
  return {
    role: speech.role || '旁白',
    age: speech.age || 'unknown',
    gender: speech.gender || 'neutral',
    prompt: speech.prompt || [base, brief].filter(Boolean).join('。'),
    style: speech.style || brief,
  }
}

// Legacy configurations have a price per 10,000 characters. A time-based
// endpoint must have a user-selected hold per call, never a guessed tariff.
export function customMeter(value) {
  const { metering = 'TEXT', reserveSeconds } = value
  if (!['TEXT', 'AUDIO', 'CALL', 'NONE'].includes(metering))
    throw new Error('请选择自定义接口计费方式。')
  if (metering === 'AUDIO') {
    if (!Number.isInteger(reserveSeconds) || reserveSeconds < 1 || reserveSeconds > 3600)
      throw new Error('请填写单次请求预留的音频时长，范围为 1 到 3600 秒。')
    return { metering, reserveSeconds }
  }
  if (metering === 'NONE' && value.price !== 0)
    throw new Error('已关闭金额统计，请将单价设为 0 或选择计费方式。')
  return value.metering === undefined ? {} : { metering }
}

export function priceLabel(profile) {
  if (profile.protocol === 'fish') return '每万 UTF-8 字节（元）'
  if (profile.protocol === 'custom') {
    if (profile.metering === 'CALL') return '每次请求（元）'
    if (profile.metering === 'AUDIO') return '每分钟音频（元）'
    if (profile.metering === 'NONE') return '不计金额'
  }
  return '每万字符（元）'
}

export function speechMeter(profile, quantity, durationMs) {
  if (profile.protocol === 'custom') {
    if (profile.metering === 'CALL')
      return { unit: 'requests', units: 1, cost: Math.ceil(profile.price * 1e6) }
    if (profile.metering === 'AUDIO') {
      const units = durationMs ?? profile.reserveSeconds * 1000
      return { unit: 'milliseconds', units, cost: Math.ceil((units * profile.price * 1e6) / 60000) }
    }
  }
  return {
    unit: profile.protocol === 'fish' ? 'bytes' : 'characters',
    units: quantity,
    cost: Math.ceil(quantity * profile.price * 100),
  }
}
