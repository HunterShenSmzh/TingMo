'use strict'

const { createHash } = require('node:crypto')
const { hubAudio, identifier } = require('./services-hub.cjs')
const { decodeSpeech, online } = require('./services-audio.cjs')
const billing = require('./services-usage.cjs')

// Only a digest, a validated task identity and the original usage receipt
// survive a restart. Never persist prose, voice paths or the request body.
function fingerprint(profile, speech, body, meter) {
  const voice = speech.voice.slice(online.length)
  const reference = profile.references?.find((r) => r.voice === voice)?.id
  const key = [
    profile.url,
    profile.model,
    profile.hubInstance,
    speech.profileId || '',
    meter.kind,
    meter.book,
    speech.cueId,
    voice,
    reference,
    ...(profile.emotionId ? [profile.emotionId] : []),
    body,
  ]
  return createHash('sha256').update(JSON.stringify(key)).digest('hex')
}

class HubQueue {
  constructor() {
    this.running = new Map()
    this.uploads = new Map()
  }
  render(service, profile, speech, request, reference, meter, cost) {
    if (speech.skipCache === true)
      return this.transient(
        service,
        profile,
        speech.serviceRevision,
        request,
        reference,
        meter,
        cost,
      )
    const key = fingerprint(profile, speech, request, meter)
    const id = profile.references?.find((r) => r.voice === speech.voice.slice(online.length))?.id
    const uploadKey = (kind) => {
      const slot = kind === 'emotion' ? profile.emotionId : id
      return slot && meter.batchId
        ? JSON.stringify([
            profile.url,
            profile.model,
            profile.hubInstance,
            speech.profileId || '',
            meter.batchId,
            slot,
          ])
        : null
    }
    if (this.running.has(key)) return this.running.get(key)
    const pending = this.produce(
      service,
      profile,
      speech.serviceRevision,
      request,
      reference,
      meter,
      cost,
      key,
      uploadKey,
    ).finally(() => this.running.delete(key))
    this.running.set(key, pending)
    return pending
  }
  async transient(service, profile, revision, request, reference, meter, cost) {
    const charge = await service.reserve('speech', revision, cost, meter, {})
    const reply = await hubAudio(profile, request, service.hub.send, reference)
    const wav = decodeSpeech(profile, reply)
    await service.settle(charge)
    return wav
  }
  async produce(service, profile, revision, request, reference, meter, cost, key, uploadKey) {
    const data = await service.transaction()
    if (data.revision !== revision) throw new Error('服务设置已改变，请重新确认。')
    const saved = data.hubTickets?.[key]
    if (
      saved &&
      (!identifier(saved.task?.id) ||
        saved.task.model !== profile.model ||
        !identifier(saved.task.instanceId) ||
        saved.receipt?.model !== profile.model ||
        saved.receipt?.protocol !== 'hub')
    )
      throw new Error('Hub 任务记录无效，请检查服务配置。')
    if (!saved && Object.keys(data.hubTickets ?? {}).length >= 256)
      throw new Error('尚未取回的 Hub 任务过多，请先继续处理已提交的任务。')
    const { receipt } = saved || (await service.reserve('speech', revision, cost, meter, {}))
    let task = saved?.task
    const remember = async (value) => {
      await service.transaction((d) => {
        d.hubTickets ??= {}
        d.hubTickets[key] = { task: value, receipt }
      })
      task = value
    }
    const finish = async (success) =>
      service.transaction((d) => {
        if (!task || d.hubTickets?.[key]?.task?.id !== task.id)
          throw new Error('Hub 任务记录已更改，请核对任务。')
        if (success) billing.settle(d, receipt)
        delete d.hubTickets[key]
      })
    let reply
    const upload = async (make, kind) => {
      const target = uploadKey(kind)
      if (!target) return make()
      const entry = this.uploads.get(target)
      if (entry && entry.expires > Date.now()) return entry.path
      const path = await make()
      if (this.uploads.size >= 64) this.uploads.delete(this.uploads.keys().next().value)
      this.uploads.set(target, { path, expires: Date.now() + 30 * 60000 })
      return path
    }
    try {
      reply = await hubAudio(profile, request, service.hub.send, reference, {
        task,
        remember,
        upload,
      })
    } catch (error) {
      for (const kind of ['voice', 'emotion']) this.uploads.delete(uploadKey(kind))
      if (!task) throw error
      if (error.ended || error.httpStatus === 404) {
        await finish(false)
        throw new Error('Hub 任务已失败、取消或被清理，再次制作将提交新任务。')
      }
      throw new Error(error.message + ' 已记录 Hub 任务，重试相同配音可继续取回。')
    }
    let wav
    try {
      wav = decodeSpeech(profile, reply)
    } catch (error) {
      await finish(false)
      throw error
    }
    await finish(true)
    return wav
  }
}
module.exports = { HubQueue }
