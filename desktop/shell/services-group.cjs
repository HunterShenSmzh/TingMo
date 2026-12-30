'use strict'
const { online, speechRequest } = require('./services-audio.cjs')
const { routeScope } = require('./services-profiles.cjs')
const { fishSilent } = require('../ui/services-prosody.mjs')

const same = [
  'book',
  'batchId',
  'profileId',
  'routeScope',
  'serviceRevision',
  'voice',
  'role',
  'language',
  'mood',
  'rate',
  'lineRate',
  'direct',
  'chapter',
  'age',
  'gender',
  'style',
  'prompt',
]
const fishSounds = /<\|phoneme_start\|>[a-z]+[1-5]<\|phoneme_end\|>/g
const vibe = 'Speaker 1: '
function groupRequest(profile, lines, revision) {
  const first = lines?.[0]
  if (
    !profile?.merge ||
    !Array.isArray(lines) ||
    lines.length < 2 ||
    lines.length > 3 ||
    !['moss', 'fish', 'hub'].includes(profile.protocol) ||
    profile.fishInline ||
    typeof first?.voice !== 'string' ||
    !first.voice.startsWith(online) ||
    !Number.isSafeInteger(first.book) ||
    first.book <= 0 ||
    typeof first.batchId !== 'string' ||
    !first.batchId ||
    typeof first.role !== 'string' ||
    !first.role.trim() ||
    !Number.isSafeInteger(first.cueId) ||
    first.cueId < 1 ||
    first.serviceRevision !== revision ||
    first.routeScope !== routeScope(profile, first.profileId) ||
    !profile.voices.includes(first.voice.slice(online.length))
  )
    return null
  if (
    lines.some(
      (line, i) =>
        !line ||
        line.cueId !== first.cueId + i ||
        line.silent ||
        (profile.protocol === 'fish' && fishSilent(line.text)) ||
        line.pendingVersion ||
        line.skipCache ||
        ![0, 300].includes(line.pauseMs) ||
        (line.pauses != null && (!Array.isArray(line.pauses) || line.pauses.length)) ||
        same.some((k) => line[k] !== first[k]),
    )
  )
    return null
  const protocol = profile.protocol,
    moss = protocol === 'moss',
    fish = protocol === 'fish'
  const requests = lines.map((line) => speechRequest(profile, { ...line, streaming: true }))
  const key = moss ? 'input' : 'text'
  const texts = requests.map((req) =>
    profile.model === 'vibevoice' ? req.body.text.slice(vibe.length) : req.body[key],
  )
  const size = texts.reduce((n, t) => n + t.length, 0) + 12 * (lines.length - 1)
  if (size > 170) return null
  const uniform = new Set(requests.map((r) => JSON.stringify({ ...r.body, [key]: undefined })))
  if (uniform.size !== 1) return null
  const continuous = lines
    .slice(0, -1)
    .map((v) => v.continuous === true && (v.pauseMs === 0 || v.pauseMs === 300))
  let text = texts[0]
  for (let i = 1; i < texts.length; i++) {
    const gap = continuous[i - 1] ? '' : moss ? '[pause 0.3s]' : fish ? '\n' : ' '
    text += gap + texts[i]
  }
  const request = requests[0]
  request.body[key] = profile.model === 'vibevoice' ? vibe + text : text
  request.characters = Array.from(text).length
  request.units = fish ? Buffer.byteLength(text) : request.characters
  request.length = text.length
  const weights = texts.map((t) => {
    const plain = fish
      ? t.replace(fishSounds, '字').replace(/\[[a-z-]+\]/g, '')
      : t.replace(/\[pause [0-9.]+s\]/g, '')
    return Math.max(1, (plain.match(/[\p{L}\p{N}]/gu) || []).length)
  })
  return { request, weights, continuous }
}
module.exports = { groupRequest }
