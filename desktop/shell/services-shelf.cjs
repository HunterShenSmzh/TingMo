'use strict'

const { createHash } = require('node:crypto')
const { unlink } = require('node:fs/promises')
const { textValue } = require('./services-hub-models.cjs')
const { checkedWave } = require('./services-hub-tools.cjs')
const { waveInfo } = require('./recordings.cjs')

const maxEntries = 150
const digest = (bytes) => createHash('sha256').update(bytes).digest('hex')
const hash = (s) => typeof s === 'string' && /^[a-f0-9]{64}$/.test(s)
const nameOk = (s) => textValue(s, 40) && s === s.trim() && s.isWellFormed() && !/[\\/]/.test(s)
const wordsOk = (s) => s === '' || (textValue(s, 400) && s.isWellFormed())
const valid = (item) =>
  item &&
  typeof item.id === 'string' &&
  /^[0-9a-f-]{36}$/.test(item.id) &&
  nameOk(item.name) &&
  hash(item.fingerprint) &&
  hash(item.sampleSource) &&
  Number.isInteger(item.duration) &&
  item.duration >= 2000 &&
  item.duration <= 20000 &&
  typeof item.transcript === 'boolean'

// A shelf item is never a service route. Only a manual pick can turn one into
// a short-lived candidate. Binding creates a separate, destination-scoped copy.
const profile = ({ id, fingerprint }) => ({
  protocol: 'shelf',
  url: 'local://shelf/',
  auth: 'none',
  model: 'manual',
  references: [{ id, voice: fingerprint }],
})
function shelfItems(data) {
  if (!Array.isArray(data.sampleShelf)) return []
  return data.sampleShelf
    .slice(0, maxEntries)
    .filter(valid)
    .map(({ id, name, duration, transcript }) => ({ id, name, duration, transcript }))
}
function available(d, name, skip) {
  if (!nameOk(name)) throw new Error('请为样音填写 1 至 40 字的名称，不含路径或凭据。')
  if (d.sampleShelf?.some((i) => i.id !== skip && i.name === name))
    throw new Error('样音架已经有同名录音。')
  if (!skip && d.sampleShelf?.length >= maxEntries)
    throw new Error('样音架已满，请先整理已有样音。')
}
function selected(data, p) {
  const item = data.sampleShelf?.find((v) => v.id === p.id)
  if (!valid(item) || item.name !== p.name) throw new Error('样音记录已更新，请重新打开样音架。')
  return item
}
async function read(samples, item) {
  const { audio, text } = await samples.read(profile(item), item.fingerprint)
  const bytes = Buffer.from(audio, 'base64')
  if (!wordsOk(text) || digest(bytes) !== item.fingerprint)
    throw new Error('样音已变化，请重新导入。')
  return { bytes, text }
}
async function shelf(samples, service, p, data, normalize) {
  const check = (d) => {
    if (d.revision !== p.revision) throw new Error('服务设置已改变，请重新打开。')
  }
  const pick = p.op === 'sampleShelfPick'
  if (p.op === 'sampleShelfRead' || pick) {
    const item = selected(data, p)
    const { bytes, text } = await read(samples, item)
    return pick
      ? samples.candidate(data.revision, bytes, text, undefined, undefined, item.sampleSource)
      : { bytes, text }
  }
  if (p.confirmed !== true) throw new Error('请先确认对这份样音的操作。')
  if (p.op === 'sampleShelfRename') {
    const next = await service.transaction((d) => {
      check(d)
      const item = selected(d, p)
      available(d, p.newName, item.id)
      item.name = p.newName
    })
    return service.state(next)
  }
  if (p.op === 'sampleShelfDelete') {
    const item = selected(data, p)
    // Verify ownership before removing a file, even if metadata has changed.
    await read(samples, item)
    const next = await service.transaction((d) => {
      check(d)
      const record = selected(d, p)
      if (record.fingerprint !== item.fingerprint) throw new Error('样音已变化，请重新确认。')
      d.sampleShelf = d.sampleShelf.filter((v) => v.id !== record.id)
    })
    await samples.ensureDirectory()
    try {
      await unlink(samples.path(item.id))
    } catch {
      throw new Error('已移除样音条目，本机加密文件暂未能删除。请检查目录权限。')
    }
    return service.state(next)
  }
  if (!service.canProtect()) throw new Error('本机密钥保护不可用，无法保存样音。')
  available(data, p.name)
  let draft
  if (p.op === 'sampleShelfImport') {
    const text = typeof p.text === 'string' ? p.text.trim() : ''
    if (!wordsOk(text)) throw new Error('请核对录音逐字稿，最多 400 字，不含网址或凭据。')
    const bytes = normalize(checkedWave(p.bytes))
    draft = { bytes, text }
  } else if (p.op === 'sampleShelfSave') {
    draft = samples.draft
    if (
      !draft?.sampleSource ||
      draft.id !== p.ticket ||
      draft.revision !== p.revision ||
      draft.scope ||
      draft.vid ||
      !draft.bytes ||
      !wordsOk(draft.text)
    )
      throw new Error('生成的候选样音已失效或不可跨服务复用。')
  } else throw new Error('无效的样音架操作。')
  const fingerprint = digest(draft.bytes)
  const record = {
    name: p.name,
    fingerprint,
    sampleSource: draft.sampleSource ?? digest('shelf:' + fingerprint),
    duration: Math.round(waveInfo(draft.bytes).frames / 24),
    transcript: !!draft.text,
  }
  const id = await samples.persist(profile(record), fingerprint, draft)
  try {
    const next = await service.transaction((d) => {
      check(d)
      available(d, record.name)
      d.sampleShelf ??= []
      if (d.sampleShelf.some((v) => v.fingerprint === fingerprint))
        throw new Error('同一份录音已在样音架上。')
      d.sampleShelf.unshift({ ...record, id })
    })
    return service.state(next)
  } catch (error) {
    await unlink(samples.path(id)).catch(() => {})
    throw error
  }
}
module.exports = { shelfItems, shelf }
