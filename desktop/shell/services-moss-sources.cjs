'use strict'

const { createHash } = require('node:crypto')
const { unlink } = require('node:fs/promises')
const {
  activeSources,
  proposals,
  generate,
  roleReader,
  verifyReader,
} = require('./services-samples.cjs')
const { route } = require('./services-profiles.cjs')
const { usageScope } = require('./services-usage.cjs')

const hash = (value) => createHash('sha256').update(value).digest('hex')
const profile = (owner, role, id) => ({
  protocol: 'moss',
  url: 'https://api.moss.cn/v1/audio/voices',
  model: 'register',
  auth: 'Bearer',
  secret: owner,
  references: [{ id, voice: role }],
})
const missing = () => new Error('角色样音已变化，请重新核对制样选择。')
function identity(p) {
  try {
    const [type, owner, name] = JSON.parse(p.roleKey)
    if (
      !['book', 'series'].includes(type) ||
      (type === 'book' ? owner !== p.book : typeof owner !== 'string' || !owner.trim()) ||
      typeof name !== 'string' ||
      !name.trim()
    )
      throw new Error()
    return hash(JSON.stringify([type, owner]))
  } catch {
    throw missing()
  }
}
function options(ctx, p) {
  const choice = p.reader
    ? { ...roleReader(ctx.settings, p.reader), suggest: true }
    : activeSources(ctx.settings)
  const scope = usageScope(p)
  if (
    !choice?.suggest ||
    choice.registerPrice == null ||
    route(ctx.settings, p.reader?.profileId)?.protocol !== 'moss' ||
    !ctx.service.canProtect() ||
    !scope.book ||
    !scope.batchId
  )
    throw missing()
  return { choice, scope }
}

async function load(ctx, role, id) {
  const sample = await ctx.service.samples.read(profile(ctx.owner, role, id), role)
  return Buffer.from(sample.audio, 'base64')
}

async function release(ctx, id) {
  if (!id) return
  const samples = ctx.service.samples
  await samples.ensureDirectory()
  await unlink(samples.path(id))
}

// Role keys, identities of used voices and normalized PCM fingerprints are
// account scoped. Raw audio exists only in an encrypted, role-bound draft.
async function source(ctx, p, role, mutate) {
  const group = identity(p)
  const { choice, scope } = options(ctx, p)
  if (p.reader) await verifyReader(ctx.service, ctx.settings, p)
  const records = ctx.data.sourceRoles || {}
  const current = records[role]
  if (current?.id) {
    if (p.op === 'mossSourceMake') throw new Error('已有待核对的样音，请先试听。')
    const bytes = await load(ctx, role, current.id)
    if (p.op === 'mossSourceDrop') {
      if (p.confirmed !== true || p.sampleId !== current.id) throw missing()
      await mutate((account) => {
        if (
          account.sourceRoles?.[role]?.id !== current.id ||
          account.pending.some((e) => e.role === role)
        )
          throw missing()
        delete account.sourceRoles[role]
      })
      await release(ctx, current.id)
      return true
    }
    return { bytes, sampleId: current.id, cost: choice.registerPrice }
  }
  if (p.op === 'mossSourceDrop') throw missing()
  if (Object.values(records).filter((r) => r.id).length >= 50)
    throw new Error('尚有 50 条样音待核对，请先处理已有样音。')
  const history = Object.values(records).filter((r) => r.group === group)
  const args = {
    ...scope,
    pin: true,
    narrator: p.narrator === true,
    roleKey: p.roleKey,
    language: p.language,
    voiceGender: p.voiceGender,
    voiceAge: p.voiceAge,
    discovery: p.discovery,
    ...(p.reader
      ? { reader: p.reader, readerTicket: p.readerTicket, queryFailed: p.queryFailed }
      : {}),
  }
  const quotes = await proposals(
    ctx.service,
    ctx.settings,
    args,
    choice,
    new Set(history.map((r) => r.sampleSource)),
  )
  if (p.op === 'mossSource') return { ...quotes, cost: choice.registerPrice }
  const plan = p.fallbackOf ? quotes.fallback : quotes.primary
  if (
    !plan ||
    p.confirmed !== true ||
    (p.fallbackOf && p.fallbackConfirmed !== true) ||
    p.voice !== plan.voice ||
    p.profileId !== plan.profileId ||
    p.routeScope !== plan.routeScope
  )
    throw new Error('请单独确认制样来源、去向和费用。')
  if (p.reader) await verifyReader(ctx.service, ctx.settings, p, true)
  const sample = await generate(ctx.service, ctx.settings, args, plan)
  const { bytes, sampleSource, fingerprint } = sample
  const id = await ctx.service.samples.persist(profile(ctx.owner, role), role, sample)
  try {
    await mutate((account) => {
      const map = (account.sourceRoles ??= {})
      if (map[role] || account.pending.some((e) => e.role === role) || account.assigned[role])
        throw missing()
      if (
        Object.values(map).some(
          (r) =>
            r.group === group && (r.fingerprint === fingerprint || r.sampleSource === sampleSource),
        )
      )
        throw new Error('制样服务返回了本书或系列已用的录音，请更换来源。')
      map[role] = { id, group, sampleSource, fingerprint }
    })
  } catch (error) {
    await release(ctx, id).catch(() => {})
    throw error
  }
  return { bytes, sampleId: id, cost: choice.registerPrice }
}

async function fromDraft(ctx, p, role) {
  const record = ctx.data.sourceRoles?.[role]
  if (!record?.id || p.sampleId !== record.id || record.group !== identity(p) || p.clip)
    throw missing()
  const { choice } = options(ctx, p)
  if (p.reader) await verifyReader(ctx.service, ctx.settings, p)
  if (p.price !== choice.registerPrice) throw missing()
  return { ...p, name: '', clip: await load(ctx, role, record.id) }
}
module.exports = { source, fromDraft, release }
