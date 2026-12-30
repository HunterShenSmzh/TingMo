'use strict'
const { createHash } = require('node:crypto')

// Compare the effective synthesis input only. Never include credentials, reference
// audio, batch identifiers, UI selection or the changing service revision.
const fields = [
  'voice',
  'profileId',
  'routeScope',
  'language',
  'text',
  'mood',
  'rate',
  'lineRate',
  'volume',
  'style',
  'age',
  'gender',
  'prompt',
  'pauses',
  'readings',
]
function signature(speech) {
  const stable = fields.map((key) => speech[key] ?? null)
  // A custom template may include a reviewed actor description. Keep all
  // existing signatures stable for routes and lines that don't use it.
  if (speech.actorBrief) stable.push(speech.actorBrief)
  if (speech.renderedPauseMs) stable.push({ renderedPauseMs: speech.renderedPauseMs })
  return createHash('sha256').update(JSON.stringify(stable)).digest('hex')
}
function takeRoute(speech, joined = false) {
  return {
    voice: speech.voice,
    profileId: speech.profileId || '',
    routeScope: speech.routeScope || '',
    direct: speech.direct === true,
    solo: speech.solo === true,
    language: speech.language || '',
    input: signature(speech),
    ...(speech.renderedPauseMs ? { renderedPauseMs: speech.renderedPauseMs } : {}),
    joined,
  }
}
function matchTakes(rows) {
  if (!Array.isArray(rows) || rows.length > 60) throw Error('请分页核对台本。')
  return rows.map(({ input, speech }) => (input ? signature(speech) === input : null))
}
module.exports = { takeRoute, matchTakes }
