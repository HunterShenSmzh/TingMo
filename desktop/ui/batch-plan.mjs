import { eligibleForCasting, originalLines } from './casting.mjs'
import { prepareRetakes } from './chapter-production.mjs'
import { voiceLabel } from './voice-labels.mjs'
import { reviewChanges } from './services-review.mjs'
import { outlinePlan, excerpt } from './script-context.mjs'
import {
  languages,
  translatedEdit,
  translationPlan,
  targetFor,
  checkLanguages,
} from './translation-draft.mjs'

export { languages }
const validNumber = (n) => Number.isSafeInteger(n) && n > 0 && n <= 30000
const micro = (price) => Math.round(price * 1e6)
const kinds = (task) =>
  [
    task.scriptOnly,
    task.reviewed,
    task.batchApproval,
    task.auto,
    task.cast,
    task.directVoice,
    task.soloVoice,
    !!task.targets,
    task.refreshLegacy === true,
    task.targets?.narrator,
    task.targets?.dialogue,
    task.trial,
    task.startCue,
    task.endCue,
    task.limit,
    task.recast?.role,
    task.recast?.voice,
    task.recast?.profileId,
    task.recast?.routeScope,
    task.recast?.independent,
  ]
    .map((v) => String(v || ''))
    .join('\n')
export function kindName(task) {
  if (task.chapterAuto) return task.localTakes?.length ? '本章自动重配' : '本章自动配音'
  if (task.reviewed) return '按校对稿配音'
  if (task.soloVoice) return '单音色 · ' + voiceLabel(task.soloVoice)
  if (task.recast) return '重配 · ' + task.recast.role
  return (
    (task.directVoice
      ? '原文直读'
      : task.scriptOnly
        ? task.auto
          ? '台本分析'
          : task.targets && !task.targets.narrator && !task.targets.dialogue
            ? '译稿切回原文'
            : '仅生成译稿'
        : '批量配音') +
    (task.targets && (task.auto || !task.scriptOnly)
      ? task.targets.narrator || task.targets.dialogue
        ? '及翻译'
        : ' · 切回原文'
      : '') +
    (task.refreshLegacy ? ' · 含旧稿重译' : '') +
    (task.trial ? ' · 试配' : '')
  )
}
export function recastLines(data, choice) {
  return data.cues
    .filter(
      (c) =>
        c.role === choice.role &&
        c.current &&
        typeof c.route?.voice === 'string' &&
        !c.route.direct &&
        !c.route.solo &&
        !!c.route.voice.trim() &&
        !c.route.mobileSolo &&
        (!choice.voice.startsWith('在线 · ') || !!choice.routeScope) &&
        (choice.independent && choice.routeScope && choice.voice.startsWith('在线 · ')
          ? c.route.voice !== choice.voice ||
            (c.route.profileId || '') !== (choice.profileId || '') ||
            c.route.routeScope !== choice.routeScope
          : (c.route.profileId || '') === (choice.profileId || '') &&
            (c.route.routeScope || '') === (choice.routeScope || '') &&
            c.route.voice.startsWith('在线 · ') === choice.voice.startsWith('在线 · ') &&
            c.route.voice !== choice.voice) &&
        (c.speech || (c.voiceText ?? c.text)).trim(),
    )
    .map((c) => ({ ...c, current: null, replaces: c.current }))
}
export function chapterNumbers(task) {
  if (
    !Number.isSafeInteger(task.book) ||
    task.book <= 0 ||
    !validNumber(task.first) ||
    !validNumber(task.last) ||
    task.first > task.last
  )
    throw new Error('无效的制作范围。')
  const excluded = new Set(task.skipped || [])
  const numbers = new Set()
  for (const [first, last] of task.ranges?.length ? task.ranges : [[task.first, task.last]]) {
    if (
      !validNumber(first) ||
      !validNumber(last) ||
      first < task.first ||
      last > task.last ||
      last < first
    )
      throw new Error('自选章节范围无效。')
    for (let n = first; n <= last; n++) if (!excluded.has(n)) numbers.add(n)
  }
  return [...numbers]
}
export function intervals(numbers) {
  const ranges = []
  for (const num of numbers) {
    const last = ranges.at(-1)
    if (last && num === last[1] + 1) last[1] = num
    else ranges.push([num, num])
  }
  return ranges
}
export function persistable(task) {
  const { index, total, fallback, error, ...saved } = task
  return structuredClone(saved)
}

export function enqueue(waiting, task) {
  const same = waiting.find(
    (item) =>
      item.book === task.book &&
      !task.chapterAuto &&
      !item.chapterAuto &&
      kinds(item) === kinds(task) &&
      !item.spent &&
      !item.analyzed &&
      !Object.keys(item.failed || {}).length &&
      !item.batchId &&
      item.chapter === chapterNumbers(item)[0],
  )
  if (!same) {
    if (waiting.length >= 100) throw new Error('待办已满，请先移除或完成部分任务。')
    waiting.push(task)
    return
  }
  const order = [...new Set([...chapterNumbers(same), ...chapterNumbers(task)])]
  same.first = Math.min(...order)
  same.chapter = order[0]
  same.last = Math.max(...order)
  same.ranges = intervals(order)
  same.skipped = []
}
export function bill(task, cost) {
  const extra = micro(cost)
  if (!Number.isSafeInteger(extra) || extra < 0) throw new Error('预估费用异常。')
  const next = (task.spent || 0) + extra
  if (task.limit && next > micro(task.limit))
    throw new Error('本批预估将超出费用上限，请调整限额后继续。')
  task.spent = next
}
export function trialLines(task, lines) {
  return task.trial ? lines.slice((task.startCue || 1) - 1, task.endCue || 10) : lines
}
export function cleanLines(data) {
  return data.cues
    .filter(
      (c) =>
        (c.analysisText ?? c.text)?.trim() &&
        !c.current &&
        !c.pendingVersion &&
        !c.checked &&
        !c.speech &&
        eligibleForCasting(c),
    )
    .map(({ id, text, analysisText, role }) => ({ id, text: analysisText ?? text, role }))
}
export async function quoteBatch(
  task,
  { call, getSpeech, services, stopped, progress, getContext, approval, quoteSound },
) {
  const plan = {
    chapters: 0,
    ready: 0,
    missing: 0,
    characters: 0,
    silent: 0,
    textSize: 0,
    voice: 0,
    chat: 0,
    noVoice: 0,
    roles: 0,
    translations: 0,
  }
  const numbers = chapterNumbers(task)
  const automatic = task.auto || task.targets?.narrator || task.targets?.dialogue
  let state
  const ensureChat = async () => {
    state ??= await call('services', { op: 'state' })
    if (!state.chat) throw new Error('请在设置中配置识别与翻译。')
    approval?.chat(state)
  }
  for (const chapter of numbers) {
    if (stopped()) return null
    const data = await call('open', {
      book: task.book,
      chapter,
      mode: 'peek',
      compact: true,
      readOnly: true,
    })
    if (task.directVoice) data.directVoice = task.directVoice
    prepareRetakes(data, task)
    checkLanguages(data, task.targets)
    data.soloVoice = task.soloVoice || ''
    const sound = await quoteSound?.(data, task)
    if (sound) {
      approval?.chat(sound.state)
      plan.chat += micro(sound.cost)
      ;(plan.soundChapters ??= []).push(chapter)
    }
    const context = automatic ? getContext?.(data) : undefined
    if (task.auto) {
      const completed = new Set(
        task.chapterWork?.[chapter] || (chapter === task.chapter ? task.analyzedLines : []) || [],
      )
      const lines =
        chapter === task.analyzed ? [] : cleanLines(data).filter((c) => !completed.has(c.id))
      if (lines.length) {
        await ensureChat()
        const part = await call('services', {
          op: 'plan',
          revision: state.revision,
          cues: lines,
          context,
        })
        const outline = await outlinePlan(
          lines,
          state.revision,
          (op, p) => call('services', { op, ...p }),
          context,
        )
        plan.chat += micro(part.cost) + micro(outline?.cost || 0)
        plan.roles += lines.length
      }
    }
    data.cues = trialLines(task, data.cues)
    if (task.targets) {
      const { requests: lines, cached } = translationPlan(data, task.targets, task.refreshLegacy)
      const applied = new Map(cached.map((row) => [row.id, row]))
      data.cues = data.cues.map((cue) =>
        applied.has(cue.id) ? { ...cue, ...applied.get(cue.id) } : cue,
      )
      if (lines.length) {
        await ensureChat()
        const part = await call('services', {
          op: 'planTranslation',
          context,
          revision: state.revision,
          cues: lines,
          targets: task.targets,
        })
        plan.chat += micro(part.cost)
        plan.translations += part.ids.length
      }
    }
    if (!task.scriptOnly) {
      if (task.directVoice) data.cues = originalLines(data.cues)
      if (task.recast) data.cues = recastLines(data, task.recast)
      const lines = data.cues
        .filter((c) => !c.current)
        .map((c) => getSpeech(c, data, { estimateOnly: true }))
      const speech = services.estimate(lines)
      approval?.speech(speech)
      plan.ready += data.cues.length - lines.length
      plan.missing += lines.length
      plan.characters += speech.characters
      for (const line of lines) {
        if (line.silent) plan.silent++
        else plan.textSize += Array.from(line.text || '').length
      }
      plan.voice += micro(speech.cost)
      plan.noVoice += lines.filter(
        (line) => !line.voice && !line.silent && !line.pendingReader,
      ).length
    }
    plan.chapters++
    progress(plan.chapters, numbers.length)
  }
  return { ...plan, total: (plan.chat + plan.voice) / 1e6 }
}

export async function translateChapter({
  data,
  request,
  confirm,
  stopped,
  reserve,
  targets,
  refreshLegacy = false,
  onApplied,
}) {
  const scope = { book: data.book.id, chapter: data.chapter }
  const { requests: lines, cached } = translationPlan(data, targets, refreshLegacy)
  const originals = new Map(data.cues.map((c) => [c.id, { ...c }]))
  const apply = async (cues) => {
    if (!cues.length) return
    const result = await request('updateCues', { ...scope, cues })
    await onApplied(result.cues)
  }
  if (cached.length) {
    if (
      stopped() ||
      !(await confirm(
        '更新第 ' + data.chapter + ' 章的配音文本？',
        cached.length +
          ' 句将切回原文或复用已保存的同语种译稿。手写稿与录音保持不变，不产生翻译费用。',
        '应用本地稿件',
      ))
    )
      return false
    for (let i = 0; i < cached.length; i += 100) {
      if (stopped()) return false
      await apply(cached.slice(i, i + 100))
    }
  }
  if (!lines.length) return true
  const state = await request('services', { op: 'state' })
  if (!state.chat) throw new Error('请在设置中配置翻译服务。')
  const { revision } = state
  let context = data.context
  const { cost, sizes, ids } = await request('services', {
    op: 'planTranslation',
    context,
    revision,
    cues: lines,
    targets,
  })
  if (!ids.length) return true
  const wanted = new Set(ids)
  const selected = lines.filter((c) => wanted.has(c.id))
  if (state.limit && state.usage.spend + cost > state.limit)
    throw new Error('本章翻译预估超过今日上限。')
  if (
    stopped() ||
    !(await confirm(
      '翻译第 ' + data.chapter + ' 章？',
      '将 ' +
        selected.length +
        ' 句经净化的原文与角色名发送到 ' +
        new URL(state.chat.url).host +
        (context ? '，附相关角色档案、术语、前文和导演偏好' : '') +
        '。旁白 · ' +
        languages[targets.narrator] +
        '，对白 · ' +
        languages[targets.dialogue] +
        '。预计预留 ' +
        Number(cost.toFixed(6)) +
        ' 元。补齐缺稿，并更新语种、说话人或净化后原文变化的自动译稿。' +
        (refreshLegacy ? '本次也重译未核验的旧译稿。' : '未核验的同语种旧译稿仍沿用。') +
        '手写稿保持不变。',
      '翻译并应用',
    ))
  )
    return false
  let start = 0
  for (const size of sizes) {
    if (stopped()) return false
    const batch = selected.slice(start, start + size)
    const part = await request('services', {
      op: 'planTranslation',
      context,
      revision,
      cues: batch,
      targets,
    })
    if (stopped()) return false
    await reserve(part.cost)
    if (stopped()) return false
    const rows = await request('services', {
      op: 'translate',
      revision,
      cues: batch,
      targets,
      context,
      book: data.book.id,
      batchId: data.batchId,
    })
    if (context)
      context = {
        ...context,
        history: excerpt(batch.map((c, i) => ({ ...c, speech: rows[i].speech }))),
      }
    const edits = reviewChanges(originals, rows, true)
    const latest = await request('open', { ...scope, mode: 'peek', compact: true })
    const valid = new Map(latest.cues.map((c) => [c.id, c]))
    const applicable = edits
      .filter((c) => c.selected)
      .map(({ id, speech, target }) => {
        const old = originals.get(id),
          current = valid.get(id)
        if (
          !current ||
          current.current ||
          current.pendingVersion ||
          current.checked ||
          ['text', 'role', 'speech', 'translationKey', 'translationBlocked'].some(
            (k) => old[k] !== current[k],
          ) ||
          target !== targetFor(old, targets)
        )
          throw Error('配音稿已更改，请重新核对本章。')
        return translatedEdit(old, target, speech)
      })
    if (stopped()) return false
    await apply(applicable)
    if (edits.some((c) => c.hint)) throw new Error('译稿语种待核对，请用 AI 台本检查后继续。')
    if (applicable.length !== edits.length) throw new Error('配音稿已更改，请重新核对本章。')
    start += size
  }
  return true
}
