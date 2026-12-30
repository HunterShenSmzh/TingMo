'use strict'

const { createHash, createHmac } = require('node:crypto')
const { waveInfo } = require('./recordings.cjs')
const { routeScope } = require('./services-profiles.cjs')
const { online } = require('./services-audio.cjs')

const digest = (value) => createHash('sha256').update(value).digest('hex')
const number = (n) => Number.isSafeInteger(n) && n > 0
const versionId = (value) => typeof value === 'string' && /^[a-f0-9]{64}$/.test(value)
const short = (n) => Number.isInteger(n) && n >= 500 && n <= 15000
const duration = (bytes) => {
  const { frames, sampleRate } = waveInfo(bytes)
  return Math.round((1000 * frames) / sampleRate)
}
const distance = (a, b) => Math.abs(4000 - a.ms) - Math.abs(4000 - b.ms)
const signingKey = (auth) =>
  createHash('sha256')
    .update('local-moss-clip\n' + auth)
    .digest()
const stamp = (key, id, row) =>
  createHmac('sha256', key)
    .update(
      JSON.stringify([id, row.scope, row.role, row.book, row.chapter, row.id, row.version, row.ms]),
    )
    .digest('hex')

// A voice name or a current binding alone cannot prove which account
// generated a recording. The proof follows the actual main-process buffer
// until that same rendering has been committed to a cue. No clip is copied.
class LocalPreviews {
  constructor() {
    this.proofs = new WeakMap()
  }
  produced(owner, auth, profile, speech, wav) {
    if (
      profile.protocol !== 'moss' ||
      speech.direct ||
      speech.solo ||
      !speech.voice?.startsWith(online) ||
      !speech.role?.trim?.() ||
      !number(speech.book) ||
      !number(speech.cueId) ||
      !profile.voices.includes(speech.voice.slice(online.length)) ||
      speech.routeScope !== routeScope(profile, speech.profileId)
    )
      return
    this.proofs.set(wav, {
      owner,
      key: signingKey(auth),
      voice: speech.voice.slice(online.length),
      scope: speech.routeScope,
      role: digest(speech.role),
      book: speech.book,
      chapter: speech.chapter,
      id: speech.cueId,
    })
  }
  split(wav, parts, speeches) {
    const proof = this.proofs.get(wav)
    if (!proof) return
    this.proofs.delete(wav)
    for (const [i, part] of parts.entries()) {
      const speech = speeches[i]
      if (
        !speech ||
        speech.solo ||
        speech.direct ||
        speech.book !== proof.book ||
        speech.cueId !== proof.id + i ||
        speech.voice !== online + proof.voice ||
        speech.routeScope !== proof.scope ||
        !speech.role ||
        digest(speech.role) !== proof.role
      )
        continue
      this.proofs.set(part, { ...proof, id: speech.cueId })
    }
  }
  async remember(service, wav, { book, chapter, id, durationMs }, version, role) {
    const proof = this.proofs.get(wav)
    if (!proof) return
    this.proofs.delete(wav)
    if (
      !number(chapter) ||
      book !== proof.book ||
      id !== proof.id ||
      (proof.chapter != null && proof.chapter !== chapter) ||
      !versionId(version) ||
      !role ||
      digest(role) !== proof.role
    )
      return
    // A grouped take has already trimmed the separator before storage.
    const ms = durationMs ?? duration(wav)
    if (!short(ms)) return
    const find = (data) =>
      data.mossLibraries?.[proof.owner]?.voices.find((v) => v.id === proof.voice)
    if (!find(service.data)) return
    const clip = { book, chapter, id, version, role: proof.role, scope: proof.scope, ms }
    clip.stamp = stamp(proof.key, proof.voice, clip)
    await service.transaction((data) => {
      const voice = find(data)
      if (!voice) return
      const recent = (voice.clips || []).filter(
        (r) => r.book !== book || r.chapter !== chapter || r.id !== id,
      )
      voice.clips = [clip, ...recent].slice(0, 8)
    })
  }
}

// Preview metadata is optional. It must never turn a successful recording
// commit into a failed take or trigger another paid synthesis.
async function rememberTake(service, wav, scope, version, role) {
  try {
    await service?.moss?.previews?.remember(service, wav, scope, version, role)
  } catch {}
}

async function localSample(recordings, ctx, voice, routes, role) {
  if (!recordings || !routes.length || !Array.isArray(voice.clips)) return null
  const key = signingKey(ctx.authorization)
  const allowed = new Set(routes.map((r) => r.scope))
  for (const clip of voice.clips.slice(0, 8).filter(Boolean).sort(distance)) {
    let bytes
    try {
      const { book, chapter, id, version } = clip
      if (
        ![book, chapter, id].every(number) ||
        !versionId(version) ||
        !allowed.has(clip.scope) ||
        !short(clip.ms) ||
        clip.stamp !== stamp(key, voice.id, clip) ||
        (role && digest(role) !== clip.role)
      )
        continue
      const scope = { book, chapter, id }
      const state = await recordings.request('recording', scope)
      if (
        state.current !== version ||
        state.pending ||
        !state.script?.role ||
        digest(state.script.role) !== clip.role
      )
        continue
      const take = await recordings.run({ ...scope, expectedRole: state.script.role }, 'read')
      if (take?.current !== version || !take.bytes) continue
      const ms = duration(take.bytes)
      if (!short(ms) || Math.abs(ms - clip.ms) > 3) continue
      bytes = take.bytes
    } catch {
      continue
    }
    const current = await ctx.service.transaction()
    if (
      current.revision !== ctx.revision ||
      current.speech?.protocol !== 'moss' ||
      (current.speech.linked &&
        (await ctx.service.headers(current.speech)).Authorization !== ctx.authorization)
    )
      throw new Error('服务或账号已更改，请重新打开声音工作室。')
    return { mime: 'audio/wav', bytes, local: true }
  }
  return null
}

module.exports = { LocalPreviews, rememberTake, localSample }
