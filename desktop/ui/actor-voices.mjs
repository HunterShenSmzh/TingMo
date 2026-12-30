const remote = (value) => typeof value?.voice === 'string' && value.voice.startsWith('在线 · ')
const valid = (value) => /^[a-f0-9]{64}$/.test(value || '')

function variants(row) {
  const choices = new Map()
  for (const entry of [...(Array.isArray(row?.voiceRoutes) ? row.voiceRoutes : []), row]) {
    if (!remote(entry) || entry.profileId || !valid(entry.routeScope)) continue
    choices.set(entry.routeScope, { voice: entry.voice, routeScope: entry.routeScope })
  }
  return choices
}

export function actorScope(getRoutes) {
  const current = (id = '') => getRoutes()?.find((r) => r.id === (id ?? ''))
  const scope = (id = '') => current(id)?.scope || ''
  scope.route = current
  scope.compatible = (voice) => {
    const route = current()
    return route?.voiceScopes && route.voices.includes(voice) ? route.voiceScopes : []
  }
  return scope
}

// A manually pinned profile keeps its own route even if the default changes.
// Default service voices are keyed by protocol, endpoint, model and profile.
export function activeActor(row, scope) {
  if (!row || !scope) return row
  const { voiceRoutes, routeScope, voice, profileId, ...info } = row
  if (voice && !remote(row)) return { ...info, voice, profileId: '' }
  if (profileId && remote(row)) {
    if (valid(routeScope) && scope(profileId) === routeScope) return { ...info, voice, profileId }
    return { ...info, unverifiedVoice: voice }
  }
  const current = scope('')
  const choices = variants(row)
  const selected =
    valid(current) &&
    (choices.get(current) ||
      [...choices.values()]
        .reverse()
        .find((e) => scope.compatible?.(e.voice).includes(e.routeScope)))
  if (selected) return { ...info, voice: selected.voice, profileId: '' }
  if (voice && !valid(routeScope)) return { ...info, unverifiedVoice: voice }
  return info
}

// A role's reader is a book-local overlay. Its removal exposes the previous
// local/series voice, including any per-service variants, without copying it.
export function readerBinding(reader, scope) {
  if (!reader) return null
  const { profileId, routeScope, voice } = reader
  const result = { reader, profileId, readerPending: false, local: true, voice: undefined }
  const target = scope?.route?.(profileId)
  if (
    typeof profileId !== 'string' ||
    !valid(routeScope) ||
    scope?.(profileId) !== routeScope ||
    !target
  )
    return {
      ...result,
      readerIssue:
        profileId === ''
          ? '独立朗读模型已更换或移除，请在「角色与音色 → 独立模型」切回原服务或重新选择。'
          : '独立朗读模型已更换或移除，请在「角色与音色」重新选择。',
    }
  if (voice && !target.voices.includes(voice))
    return { ...result, readerIssue: '独立朗读音色已移除，请在「角色与音色」重新选择。' }
  const needsSample = target.requiresReference || (target.acceptsReference && reader.primary)
  if (voice && (!needsSample || target.references.includes(voice))) return { ...result, voice }
  if (voice && !reader.primary)
    return { ...result, readerIssue: '独立朗读音色缺少参考音，请绑定样音或选择制样来源。' }
  return {
    ...result,
    readerPending: true,
    readerIssue: voice
      ? '独立朗读模型待制样，请先制作本章或手动绑定样音。'
      : '独立朗读模型待选声，请先制作本章或手动指定音色。',
  }
}

export function setReader(state, book, role, reader, scope, expected) {
  const prior = state.bindings.find((row) => row.book === book && row.role === role)
  if (expected !== undefined && JSON.stringify(prior?.reader ?? null) !== JSON.stringify(expected))
    throw Error('角色朗读模型已改变，请重新核对。')
  if (reader) {
    const choice = readerBinding(reader, scope)
    if (choice.readerIssue && !choice.readerPending) throw Error(choice.readerIssue)
    if (prior) prior.reader = reader
    else state.bindings.push({ book, role, reader })
  } else if (prior) {
    delete prior.reader
    if (!prior.voice && !prior.voiceRoutes?.length)
      state.bindings = state.bindings.filter((a) => a !== prior)
  }
}

export function saveActorVoice(prior, choice, scope) {
  const fields = choice?.voice ? { voice: choice.voice, profileId: choice.profileId || '' } : {}
  if (!scope) return fields
  const choices = variants(prior)
  const current = scope('')
  if (valid(current)) {
    choices.delete(current)
    for (const [id, e] of choices) if (scope.compatible?.(e.voice).includes(id)) choices.delete(id)
  }
  if (remote(choice)) {
    const target = scope(choice.profileId || '')
    if (!valid(target) || (choice.routeScope && choice.routeScope !== target))
      throw Error('语音服务已变化，请重新选声。')
    fields.routeScope = target
  }
  if (choices.size) fields.voiceRoutes = [...choices.values()]
  return fields
}

export function changeBinding(state, book, role, choice, scope) {
  const match = (a) => a.book === book && a.role === role
  const prior = state.bindings.find(match)
  if (prior?.reader || choice.readerExpected) {
    const reader = prior?.reader
    if (
      !reader ||
      (choice.voice &&
        (!remote(choice) ||
          reader.profileId !== (choice.profileId || '') ||
          (choice.routeScope && choice.routeScope !== reader.routeScope)))
    )
      throw Error('该角色使用独立朗读模型，请先在「角色与音色」修改或关闭。')
    const next = { ...reader }
    if (choice.voice) next.voice = choice.voice
    else delete next.voice
    if (choice.voice && (choice.locked || (choice.voice === reader.voice && reader.locked)))
      next.locked = true
    else delete next.locked
    setReader(state, book, role, next, scope, choice.readerExpected)
    return
  }
  const saved = saveActorVoice(prior, choice, scope)
  state.bindings = state.bindings.filter((a) => !match(a))
  if (saved.voice || saved.voiceRoutes?.length)
    state.bindings.push({
      book,
      role,
      ...saved,
      ...(choice.locked ? { locked: true } : {}),
      ...(choice.brief ? { brief: choice.brief } : {}),
    })
}
