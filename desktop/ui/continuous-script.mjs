import { castChapter } from './casting.mjs'
import { translateChapter, languages } from './batch-plan.mjs'
import { checkLanguages } from './translation-draft.mjs'

export function scriptOptions(entry) {
  const targets = {
    narrator: entry.targets?.narrator || '',
    dialogue: entry.targets?.dialogue || '',
  }
  if (Object.values(targets).some((t) => !Object.hasOwn(languages, t)))
    throw Error('配音语言无效，请重新设置。')
  return {
    auto: entry.auto === true,
    cast: ['auto', 'local'].includes(entry.cast) ? entry.cast : 'keep',
    targets: targets.narrator || targets.dialogue || entry.useSource ? targets : null,
    ...(entry.useSource && !targets.narrator && !targets.dialogue ? { useSource: true } : {}),
  }
}
export const languageOptions = Object.entries(languages)
  .map(([k, v]) => '<option value="' + k + '">' + v + '</option>')
  .join('')

export function requireConsent(entry, state, chat = false) {
  if (entry.revision !== state.revision) throw Error('服务设置已更改，请重新确认自动合成范围。')
  if (
    chat &&
    (!state.chat ||
      state.chat.disabled ||
      !entry.chatHost ||
      new URL(state.chat.url).host !== entry.chatHost)
  )
    throw Error('台本服务已变化，请重新确认自动合成范围。')
}

// Casting has a separate, book-local reader override. Check the final receiver
// before asking for (or paying for) a sample from a different provider.
export function pendingReader(data, casting, entry, state) {
  let pending = false
  const checked = new Set()
  for (const cue of data.cues) {
    if (
      cue.current ||
      checked.has(cue.role) ||
      !(cue.speech || cue.voiceText || cue.text || '').trim()
    )
      continue
    checked.add(cue.role)
    const actor = casting.resolve?.(data.book, cue.role)
    if (!actor?.reader) continue
    if (actor.readerIssue && !actor.readerPending) throw Error(actor.readerIssue)
    const { profileId, routeScope } = actor.reader
    const route = state.routes?.find((r) => r.id === profileId && r.scope === routeScope)
    if (!route?.host || !entry.hosts.includes(route.host))
      throw Error('独立朗读服务已变化，请重新确认自动合成范围。')
    if (actor.readerPending) pending = true
  }
  return pending
}

export async function prepareForListening({
  data,
  entry,
  book,
  call,
  services,
  casting,
  director,
  check,
  save,
  reserve,
  updated,
}) {
  const { auto, targets, cast, useSource } = scriptOptions(entry)
  if (!auto && !targets && cast === 'keep') return
  checkLanguages(data, targets)
  const chat = !!(auto || (targets && !useSource))
  const verify = async (readers = false) => {
    check()
    if (chat || cast === 'auto' || readers) {
      const state = await services.refresh()
      check()
      requireConsent(entry, state, chat)
      return state
    }
  }
  await verify()
  const task = { ...data, batchId: entry.batchId, streaming: true }
  if (chat) task.context = await director.prepare(task)
  check()
  const request = async (method, params) => {
    if (method === 'services') {
      check()
      if (params.op === 'state') {
        const state = await call(method, params)
        requireConsent(entry, state, true)
        return state
      }
      if (params.revision !== entry.revision) throw Error('请重新确认台本服务。')
    }
    return call(method, params)
  }
  const onApplied = (edits) => {
    const saved = new Map(edits.map((c) => [c.id, c]))
    const visible = book()
    for (const source of new Set([data, visible])) {
      if (source?.book.id !== data.book.id || source.chapter !== data.chapter) continue
      for (const cue of source.cues) if (saved.has(cue.id)) Object.assign(cue, saved.get(cue.id))
    }
    if (visible?.book.id === data.book.id && visible.chapter === data.chapter) updated?.()
  }
  const options = {
    data: task,
    request,
    onApplied,
    confirm: async () => {
      await verify()
      return true
    },
    stopped: () => {
      check()
      return false
    },
    reserve: (cost) => reserve(cost, entry.chatHost),
  }
  if (auto) {
    await castChapter({ ...options, reconcile: casting.reconcile })
    if (task.context) await director.complete(task, task.context.summary || task.context.event)
    check()
  }
  if (targets) await translateChapter({ ...options, targets })
  if (task.context) director.remember(task, task.context.summary)
  check()
  if (cast === 'local') await casting.assign(task)
  if (
    cast === 'auto' ||
    (cast === 'local' &&
      task.cues.some((c) => !c.current && casting.resolve?.(data.book, c.role)?.readerPending))
  ) {
    const state = await verify(true)
    if (!pendingReader(task, casting, entry, state) && cast === 'local') return
    const approved = await services.matchVoices({
      data: task,
      task: entry,
      actors: await casting.actors(data.book),
      resolve: casting.resolve,
      bind: casting.bind,
      meteredCall: call,
      // A separately confirmed sample provider may differ from the final
      // narration endpoint. Keep its quote and revision on this reservation.
      reserve: (cost, source) => reserve(cost, undefined, source),
      checkpoint: save,
      stopped: options.stopped,
    })
    if (!approved) throw Error('选声尚未完成。')
    if (pendingReader(task, casting, entry, await verify(true)))
      throw Error('角色独立朗读模型尚未就绪，请核对音色。')
  }
  check()
}
