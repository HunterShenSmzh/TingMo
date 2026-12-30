import { eligibleForCasting } from './casting.mjs'
import { editFields } from './translation-draft.mjs'

const prefix = '在线 · '

// A system reader is a perfectly valid local preference. It must not become
// the fallback for a multi-speaker project with an active cloud service.
export function studioVoice(state, preferred) {
  const service = state?.speech
  if (!service) return preferred
  if (service.disabled || service.needsSync) return ''
  if (preferred?.startsWith(prefix) && service.voices?.includes(preferred.slice(prefix.length)))
    return preferred
  const first = service.voices?.[0]
  return first ? prefix + first : ''
}

export function setupIssue(state, cues) {
  if (!state?.speech || state.speech.disabled || state.speech.needsSync) return 'speech'
  if (state.speech.protocol === 'moss' && (!state.mossCatalogue || !state.speech.voices?.length))
    return 'speech'
  if (cues.some(eligibleForCasting) && (!state.chat || state.chat.disabled)) return 'chat'
  if (state.speech.protocol === 'moss' && state.voicePolicy?.mode === 'off') return 'policy'
  return ''
}

// Only offer the first local take of an untouched, generic role. Explicit
// single-voice jobs, edits, imports and existing version history stay intact.
function originalLocal(cue) {
  const route = cue.route
  return !!(
    cue.current &&
    !cue.previous &&
    !cue.delivery &&
    (!cue.mood || cue.mood === '自然') &&
    (cue.pause == null || cue.pause === 0.3) &&
    route?.voice?.trim() &&
    !route.voice.startsWith(prefix) &&
    !route.profileId &&
    !route.routeScope &&
    !route.direct &&
    !route.solo &&
    !route.mobileSolo &&
    eligibleForCasting({ ...cue, current: null })
  )
}

export function localTakes(data, resolve) {
  const allowed = new Map()
  const takes = []
  for (const cue of data.cues) {
    if (!originalLocal(cue)) continue
    if (!allowed.has(cue.role)) {
      const actor = resolve(data.book, cue.role)
      allowed.set(cue.role, !actor?.voice && !actor?.reader && !actor?.readerIssue)
    }
    if (allowed.get(cue.role)) takes.push([cue.id, cue.current, cue.role])
  }
  return takes
}

// Quotes, retries and the actual job must operate on the same immutable takes.
// The old recording remains live until retakeCue commits its replacement.
export function prepareRetakes(data, task) {
  if (!task.chapterAuto || !task.localTakes?.length || data.chapter !== task.chapter) return
  const selected = new Map(task.localTakes.map(([id, version, role]) => [id, { version, role }]))
  data.cues = data.cues.map((cue) => {
    const take = selected.get(cue.id)
    if (!take || take.version !== cue.current || !originalLocal(cue) || take.role !== cue.role)
      return cue
    return { ...cue, current: null, replaces: cue.current, originalScript: editFields(cue) }
  })
}
