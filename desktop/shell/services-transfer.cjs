'use strict'

const { open, lstat, writeFile } = require('node:fs/promises')
const { extname } = require('node:path')
const { isDeepStrictEqual } = require('node:util')
const { models, options } = require('./services-hub-models.cjs')
const { preset, design, clone } = require('./services-reading.cjs')

const maxBytes = 32 * 1024
const filters = [{ name: '听墨服务设置', extensions: ['json'] }]
const kinds = {
  speech: ['openai', 'mimo', 'moss', 'fish', 'custom', 'hub'],
  chat: ['openai', 'modern', 'deepseek', 'mimo-chat', 'anthropic'],
}
const catalogs = {
  moss: ['moss-tts-2.0-pro-preview', 'moss-tts-2.0-pro-preview-2026-12-15'],
  fish: ['s3-pro-free', 's2.1-pro-free', 's3-pro', 'drama-3', 's2.1-pro', 's2-pro'],
  mimo: [preset, design, clone],
  deepseek: [
    'deepseek-flash',
    'deepseek-v4-flash',
    'deepseek-v4-flash-vision-exp',
    'deepseek-v4-pro',
  ],
  'mimo-chat': ['mimo-v2.6-flash', 'mimo-v2.6-pro', 'mimo-v2.6-pro-ultraspeed'],
  hub: models.map((m) => m.id),
}
const mimoVoices = ['冰糖', '苏打', '茉莉', '白桦', 'Mia', 'Milo', 'Chloe', 'Dean']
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
const invalid = () => {
  throw new Error('请选择由听墨桌面版导出的无密钥服务设置，最多 32 KiB。')
}
function bounded(value, min = 0, max = 1000000) {
  if (!Number.isFinite(value) || value < min || value > max) invalid()
  return value
}

// Reconstruct an allowlisted settings document. No URL or account, no names,
// prompts, templates, user-defined model/voice IDs, files, receipts or grants.
// Import uses the very same allowlist and rejects any unrecognised field.
function portable(kind, p) {
  if (
    !Object.hasOwn(kinds, kind) ||
    !kinds[kind].includes(p?.protocol) ||
    !['Bearer', 'x-api-key', 'api-key', 'Authorization'].includes(p.auth)
  )
    invalid()
  const { protocol, auth } = p
  const config = { protocol, auth, price: bounded(p.price) }
  if (p.timeoutSeconds !== undefined) {
    if (!Number.isInteger(p.timeoutSeconds)) invalid()
    config.timeoutSeconds = bounded(p.timeoutSeconds, 0, 3600)
  }
  if (catalogs[protocol]?.includes(p.model)) config.model = p.model
  if (['mimo', 'moss', 'fish', 'hub'].includes(protocol) && !config.model) invalid()
  if (kind === 'chat') {
    config.outputPrice = bounded(p.outputPrice)
    if (p.cachedPrice != null) config.cachedPrice = bounded(p.cachedPrice)
    if (protocol === 'deepseek' && p.offPeak != null) {
      config.offPeak = {
        price: bounded(p.offPeak.price),
        outputPrice: bounded(p.offPeak.outputPrice),
      }
      if (p.offPeak.cachedPrice != null) config.offPeak.cachedPrice = bounded(p.offPeak.cachedPrice)
    }
    if (protocol === 'anthropic' && p.writePrice != null) config.writePrice = bounded(p.writePrice)
  } else if (protocol === 'custom' || protocol === 'openai') {
    if (!['pcm', 'wav', 'mp3'].includes(p.format)) invalid()
    config.format = p.format
    if (protocol === 'custom') {
      if (!languages.includes(p.language)) invalid()
      config.language = p.language
      Object.assign(config, require('../ui/services-custom.mjs').customMeter(p))
      config.speed = bounded(p.speed, 0.25, 4)
      config.pitch = bounded(p.pitch, 0.25, 4)
    }
  } else if (protocol === 'moss') {
    config.designPrice = bounded(p.designPrice)
    if (p.streaming !== undefined) {
      if (typeof p.streaming !== 'boolean') invalid()
      config.streaming = p.streaming
    }
    if (p.concurrency !== undefined) {
      if (!Number.isInteger(p.concurrency)) invalid()
      config.concurrency = bounded(p.concurrency, 1, 4)
    }
  } else if (protocol === 'fish') {
    config.fishInline = p.fishInline === true
    if (!config.fishInline && p.designLimit !== undefined) {
      if (!Number.isInteger(p.designLimit) || ![1, 2, 3].includes(p.designRank)) invalid()
      config.designLimit = bounded(p.designLimit, 1, 50)
      config.designRank = p.designRank
      config.designPrice = bounded(p.designPrice)
      config.registerPrice = bounded(p.registerPrice)
    }
  }
  if (['moss', 'fish', 'hub'].includes(protocol) && p.merge !== undefined && !p.fishInline) {
    if (typeof p.merge !== 'boolean') invalid()
    config.merge = p.merge
  }
  const hub = protocol === 'hub' && models.find((m) => m.id === config.model)
  const allowed =
    hub?.type === 'preset'
      ? hub.voices
      : protocol === 'mimo' && config.model === preset
        ? mimoVoices
        : null
  if (allowed && Array.isArray(p.voices)) {
    const voices = [...new Set(p.voices.filter((v) => allowed.includes(v)))]
    if (voices.length) config.voices = voices
  }
  if (hub) {
    const extra = options(hub.id, p.hubExtra, false)
    // Keep typed numeric parameters and known enums only. No free text.
    delete extra.emotion_text
    if (Object.keys(extra).length) config.hubExtra = JSON.stringify(extra)
  }
  return { schema: 'tingmo-service', version: 1, kind, config }
}
function readSettings(text) {
  try {
    if (typeof text !== 'string' || Buffer.byteLength(text) > maxBytes) invalid()
    const obj = JSON.parse(text)
    const safe = portable(obj.kind, obj.config)
    if (!isDeepStrictEqual(obj, safe)) invalid()
    return safe
  } catch {
    invalid()
  }
}
function summary({ kind, config }) {
  const items = ['协议', '鉴权方式', '单价']
  if (config.model) items.push('内置模型')
  if (config.voices) items.push('内置音色')
  if (config.hubExtra) items.push('模型参数')
  if (config.format) items.push('返回格式')
  if (config.language) items.push('语言、语速与音调')
  if (config.designPrice != null) items.push('设计费率')
  if (config.offPeak) items.push('峰谷费率')
  if (config.designLimit) items.push('角色范围与上限')
  if (config.fishInline != null) items.push('音色来源模式')
  if (config.merge != null) items.push('短句合成')
  if (config.concurrency != null) items.push('并发上限')
  if (config.streaming != null) items.push('单句合成方式')
  if (config.timeoutSeconds) items.push('请求超时')
  return { kind, protocol: config.protocol, retained: items.join('、') }
}
async function loadFile(path) {
  if (extname(path).toLowerCase() !== '.json') invalid()
  const info = await lstat(path)
  if (!info.isFile() || info.isSymbolicLink() || !info.size || info.size > maxBytes) invalid()
  const fd = await open(path, 'r')
  try {
    const current = await fd.stat()
    if (
      !current.isFile() ||
      current.ino !== info.ino ||
      current.dev !== info.dev ||
      current.size !== info.size
    )
      invalid()
    const bytes = Buffer.alloc(info.size + 1)
    const { bytesRead } = await fd.read(bytes)
    if (bytesRead !== info.size) invalid()
    return readSettings(
      new TextDecoder('utf-8', { fatal: true }).decode(bytes.subarray(0, info.size)),
    )
  } finally {
    await fd.close()
  }
}
async function transfer(files, p, data) {
  if (!files?.dialog) throw new Error('本机文件选择器不可用。')
  if (p.revision !== data.revision) throw new Error('服务设置已改变，请重新打开。')
  const { dialog, window } = files
  if (p.op === 'transferRead') {
    const result = await dialog.showOpenDialog(window(), { properties: ['openFile'], filters })
    if (result.canceled || !result.filePaths.length) return null
    try {
      const safe = await loadFile(result.filePaths[0])
      return { ...summary(safe), config: safe.config }
    } catch {
      invalid()
    }
  }
  if (p.op !== 'transferExport' || p.confirmed !== true || !Object.hasOwn(kinds, p.kind)) invalid()
  const selected = p.id
    ? data.profiles.find((r) => r.kind === p.kind && r.id === p.id)?.value
    : data[p.kind]
  if (!selected) throw new Error('请选择要导出的服务配置。')
  const safe = portable(p.kind, selected)
  const text = JSON.stringify(safe, null, 2) + '\n'
  readSettings(text)
  const pick = await dialog.showSaveDialog(window(), { defaultPath: '听墨服务设置.json', filters })
  if (pick.canceled || !pick.filePath) return null
  if (extname(pick.filePath).toLowerCase() !== '.json') throw new Error('请使用 .json 扩展名。')
  try {
    await writeFile(pick.filePath, text, { flag: 'wx', mode: 0o600 })
  } catch (e) {
    throw new Error(
      e.code === 'EEXIST' ? '文件已存在，请换个名称。' : '无法写入服务设置，请检查目标文件夹。',
    )
  }
  return summary(safe)
}

module.exports = { transfer, portable, readSettings }
