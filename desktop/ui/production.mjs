import { preproduction, checkMode } from './production-mode.mjs'
import { productionVoice } from './production-voice.mjs'
import { actionName, batchFields, renderActions } from './production-actions.mjs'
import { scopedApproval } from './production-approval.mjs'
import { localTakes, prepareRetakes, setupIssue } from './chapter-production.mjs'
import { voiceLabel } from './voice-labels.mjs'
import { checkLanguages, editFields } from './translation-draft.mjs'
import { panel, textButton } from './dialog.mjs'
import {
  bill,
  chapterNumbers,
  enqueue,
  intervals,
  kindName,
  languages,
  persistable,
  quoteBatch,
  recastLines,
  translateChapter,
  trialLines,
} from './batch-plan.mjs'
import { castChapter, chapterRanges, originalLines } from './casting.mjs'
import { automaticScope } from './player-scope.mjs'
import { inProduction } from './player-listening.mjs'
import { nextJobs, processJobs } from './production-groups.mjs'
import { remaining, orderPanel } from './production-order.mjs'
import { chooseChapters, selectedSummary, scriptScope } from './production-picker.mjs'
import { allowance, reconcileAllowance } from './request-cost.mjs'

const q = (s) => document.querySelector(s)
const call = window.tingmo.call
const online = (line) => line.voice?.startsWith('在线 · ')
const missing = (lines, source, getSpeech) =>
  lines.filter((c) => !c.current).map((c) => getSpeech(c, source))
const amount = (n) => Number(n.toFixed(6)) + ' 元'
// Keep only request identity, not the text, voice samples or credentials.
const unresolvedSpeech = (task) => {
  const rows = task.pendingSpeech || []
  if (!rows.length) return ''
  return rows
    .map(
      (row) =>
        '第 ' +
        row.chapter +
        ' 章 · 第 ' +
        row.cues.map((cue) => cue.id).join('、') +
        ' 句（' +
        row.host +
        '）',
    )
    .join('；')
}
const retryNotice = (task) => {
  const unknown = unresolvedSpeech(task)
  return unknown
    ? '上次请求结果未确认：' +
        unknown +
        '。请先核对服务商记录；重新提交可能重复计费，已预留费用保留。'
    : ''
}

export function production({
  notify,
  guard,
  ask,
  book,
  flush,
  getSpeech,
  services,
  prefs,
  savePrefs,
  saveTasks,
  voices,
  casting,
  director,
  sound,
  monitor,
  updated,
  openProof,
}) {
  const indicator = q('.queueIndicator')
  let currentTask
  let approval
  const scriptScopes = new Map()
  let waiting = []
  let currentOrder = []
  const grants = new WeakMap()
  let queue = null,
    active = false,
    pausing = false,
    view
  let receiving = ''
  const liveCues = new Set()
  window.tingmo.onPauseProduction?.(pause)
  window.tingmo.onProgress?.(({ batchId, book, cueId, frames, rate }) => {
    if (
      !active ||
      pausing ||
      queue?.batchId !== batchId ||
      queue?.book !== book ||
      !liveCues.has(cueId) ||
      !Number.isFinite(frames / rate) ||
      rate <= 0
    )
      return
    receiving = '第 ' + cueId + ' 句 · 已接收 ' + (frames / rate).toFixed(1) + ' 秒'
    sync()
  })
  function sync() {
    indicator.hidden = !queue
    if (!queue) return
    indicator.title =
      queue.title +
      ' · ' +
      (active ? '制作中' : '等待继续') +
      (waiting.length ? ' · 另有 ' + waiting.length + ' 个待办' : '')
    indicator.classList.toggle('working', active)
    if (!view?.el.open) return
    view.get('.batchName').textContent = queue.title + ' · ' + kindName(queue)
    view.get('progress').max = currentOrder.length
    view.get('progress').value =
      Math.max(0, currentOrder.indexOf(queue.chapter)) +
      (queue.total ? queue.index / queue.total : 0)
    view.get('.queueStatus').textContent =
      (!active && retryNotice(queue)) ||
      queue.error ||
      '第 ' +
        queue.chapter +
        ' / ' +
        queue.last +
        ' 章　' +
        (queue.total ? queue.index + ' / ' + queue.total + ' 句　' : '') +
        (pausing ? '正在暂停…' : active ? receiving || '正在制作' : '已暂停')
    view.get('.queueToggle').textContent = active ? '暂停' : '继续制作'
    view.get('.queueToggle').disabled = pausing
    view.get('.queueClear').disabled = active
    view.get('.queueOrder').disabled = active
    view.get('.queueCost').textContent =
      '已用及预留 ' +
      amount((queue.spent || 0) / 1e6) +
      ' · ' +
      (queue.limit ? '本批上限 ' + amount(queue.limit) : '未设单批上限')
    view.get('.queueLimit').disabled = active
    view.get('.queueFails').textContent = Object.entries(queue.failed || {})
      .map(([n, reason]) => '第 ' + n + ' 章 · ' + reason)
      .join('\n')
    view.get('.queueRetry').hidden = active || !Object.keys(queue.failed || {}).length
    view.get('.queueLater').inert = active
  }
  async function authorize(cues, data, stopped = () => false, batch) {
    const planned = missing(cues, data, getSpeech)
    if (planned.length && !data?.directVoice)
      checkMode(data, planned[0].solo ? planned[0].voice : '')
    const lines = planned.filter(online)
    if (!lines.length) return true
    // Approve only the current text/voice pairs once per open chapter. Never persist consent.
    const available = new Set(data?.cues || [])
    const candidates = data ? cues.filter((c) => available.has(c) && !c.current) : []
    const canGroup = candidates.length === cues.length && !!data
    const signature = (c) => JSON.stringify(getSpeech(c, data))
    const rev = services.estimate([]).revision
    const grant = grants.get(data)
    if (
      canGroup &&
      grant?.source === data &&
      grant.revision === rev &&
      candidates.every((c) => grant.items.get(c.id) === signature(c))
    )
      return true
    await services.refresh()
    if (stopped()) return false
    const selection = canGroup ? data.cues.filter((c) => !c.current) : cues
    const estimate = services.estimate(missing(selection, data, getSpeech))
    batch?.check(queue, estimate)
    batch?.speech(estimate)
    const { characters, cost, limit, used, host, revision, referenceHosts = [] } = estimate
    if (!host) throw new Error('请先配置在线语音服务或切回本机音色。')
    if (limit && used + cost > limit)
      throw new Error('本次预估超过今日限额，请在设置中核对服务用量。')
    const items = canGroup ? new Map(selection.map((c) => [c.id, signature(c)])) : null
    const ok =
      !!batch ||
      (await ask(
        canGroup ? '允许本章在线配音？' : '使用在线语音？',
        '按需将' +
          (canGroup ? '本章尚未制作的' : '所选') +
          '朗读稿发往 ' +
          host +
          (referenceHosts.length
            ? '，同时向 ' + referenceHosts.join('、') + ' 发送已绑定样音'
            : '') +
          '，最多 ' +
          characters +
          ' 字。按设置单价预估 ' +
          amount(cost) +
          '，实际收费以服务商为准。',
        '允许合成',
      ))
    if (ok && canGroup) grants.set(data, { source: data, revision, items })
    return ok
  }

  function activate(next) {
    queue = next || null
    currentOrder = queue ? chapterNumbers(queue) : []
    if (queue && !currentOrder.includes(queue.chapter)) queue.chapter = currentOrder[0]
    sync()
  }
  function restore(tasks) {
    const saved = Array.isArray(tasks)
      ? tasks
      : prefs.production
        ? [prefs.production, ...(prefs.laterTasks || [])]
        : []
    waiting = []
    for (const item of saved) {
      try {
        if (chapterNumbers(item).length && waiting.length < 101) waiting.push(persistable(item))
      } catch {
        notify('已跳过范围无效的制作任务。')
      }
    }
    const next = waiting.shift()
    if (next) next.error = '上次制作尚未完成。继续时保留已经保存的结果。'
    activate(next)
  }
  function pause() {
    if (active) {
      monitor?.cancel()
      pausing = true
      sync()
    }
  }
  async function checkpoint() {
    const items = queue ? [queue, ...waiting].map(persistable) : []
    if (saveTasks) {
      await saveTasks(items)
      if (prefs.production) {
        delete prefs.production
        delete prefs.laterTasks
        await savePrefs()
      }
    } else {
      if (queue) prefs.production = items[0]
      else delete prefs.production
      prefs.laterTasks = items.slice(1)
      await savePrefs()
    }
  }
  const meter = allowance(call, window.tingmo.metered, async (delta) => {
    await reconcileAllowance(queue, delta, checkpoint)
    sync()
  })
  async function reserve(cost) {
    await meter.finish()
    if (monitor && !(await network())) throw Error('已暂停制作。')
    approval?.check(queue, services.estimate([]))
    if (cost === 0) return meter.begin(0)
    const prior = queue.spent
    bill(queue, cost)
    try {
      await checkpoint()
    } catch (e) {
      queue.spent = prior
      throw e
    }
    meter.begin(queue.spent - (prior || 0))
    sync()
  }
  async function sendSpeech(method, params, group, checked) {
    if (!window.tingmo.metered || !online(group[0].speech)) return meter.send(method, params)
    const entry = {
      chapter: queue.chapter,
      cues: group.map(({ cue }) => ({ id: cue.id, prior: cue.replaces || null })),
      host: services.estimate(group.map((line) => line.speech)).host || '在线语音服务',
    }
    const ids = new Set(entry.cues.map((cue) => cue.id))
    // Replace only this dispatch's reviewed IDs. Other in-flight siblings
    // keep their own identity, including if a grouped request falls back.
    const replaced = []
    const remaining = (queue.pendingSpeech || []).flatMap((row) => {
      if (row.chapter !== entry.chapter || !row.cues.some((cue) => ids.has(cue.id))) return [row]
      replaced.push({ ...row, cues: row.cues.filter((cue) => ids.has(cue.id)) })
      const cues = row.cues.filter((cue) => !ids.has(cue.id))
      return cues.length ? [{ ...row, cues }] : []
    })
    queue.pendingSpeech = [...remaining, entry]
    const clear = () => {
      queue.pendingSpeech = (queue.pendingSpeech || []).filter((row) => row !== entry)
      if (!queue.pendingSpeech.length) delete queue.pendingSpeech
    }
    try {
      await checkpoint()
      if (pausing) throw Error('已暂停制作。')
      group.forEach(checked)
    } catch (e) {
      // No request was made. Restore prior unresolved entries, preserving siblings.
      clear()
      if (replaced.length) queue.pendingSpeech = [...(queue.pendingSpeech || []), ...replaced]
      throw e
    }
    try {
      const result = await meter.send(method, params)
      clear()
      return result
    } catch (e) {
      if (!e.outcomeUnknown) clear()
      throw e
    }
  }
  async function network() {
    if (!monitor) return !pausing
    return monitor.online(queue.chapter, (message) => {
      queue.error = message
      sync()
    })
  }
  function run(recheck = false, grant) {
    if (!active && queue) currentTask = processQueue(recheck, grant)
    return currentTask
  }
  function applyChapter(data, edits) {
    const next = new Map(edits.map((c) => [c.id, c]))
    for (const source of [data, book()]) {
      if (!source || source.book.id !== data.book.id || source.chapter !== data.chapter) continue
      for (const cue of source.cues) if (next.has(cue.id)) Object.assign(cue, next.get(cue.id))
    }
    updated(true)
  }
  async function produceChapter() {
    if (approval) approval.check(queue, await services.refresh())
    const scope = { book: queue.book, chapter: queue.chapter }
    const data = await call('open', { ...scope, mode: 'peek', compact: true })
    prepareRetakes(data, queue)
    queue.batchId ??= crypto.randomUUID()
    data.batchId = queue.batchId
    data.streaming = queue.streaming === true
    checkLanguages(data, queue.targets)
    data.soloVoice = queue.soloVoice || ''
    if (data.soloVoice && !voices().includes(data.soloVoice))
      throw Error('指定单音色不可用，请先恢复音色。')
    if (
      !queue.scriptOnly &&
      !queue.directVoice &&
      !queue.recast &&
      data.cues.some((c) => !c.current)
    )
      checkMode(data, data.soloVoice)
    if (director && !queue.directVoice && (queue.auto || queue.targets || queue.scriptOnly))
      data.context = await director.prepare(data)
    if (queue.recast) {
      data.cues = recastLines(data, queue.recast)
      if (!data.cues.length) return true
      const current = getSpeech(data.cues[0], data)
      if (
        (queue.recast.independent && !casting.resolve(data.book, queue.recast.role).reader) ||
        current.voice !== queue.recast.voice ||
        (current.profileId || '') !== queue.recast.profileId ||
        (current.routeScope || '') !== (queue.recast.routeScope || '') ||
        (online(current) && queue.recast.revision !== current.serviceRevision)
      )
        throw Error('选声或服务配置已变化，请移除此任务，再按角色重新创建。')
    }
    if (pausing) return false
    queue.index = 0
    queue.total = trialLines(queue, data.cues).length
    sync()
    const request = async (method, params) => {
      if (approval) {
        approval.check(queue, services.estimate([]))
        if (
          method === 'services' &&
          params.op !== 'state' &&
          params.revision !== services.estimate([]).revision
        )
          throw Error('台本服务已更换，请重新确认。')
      }
      const result = await meter.send(method, params)
      if (approval && method === 'services' && params.op === 'state') approval.chat(result)
      return result
    }
    const confirm = approval
      ? async () => {
          approval.check(queue, services.estimate([]))
          return !pausing
        }
      : ask
    if (
      !queue.directVoice &&
      (queue.auto || (queue.scriptOnly && !queue.targets)) &&
      queue.analyzed !== queue.chapter
    ) {
      receiving = '正在识别角色'
      sync()
      const result = await castChapter({
        data,
        request,
        confirm,
        stopped: () => pausing,
        reserve,
        completed: queue.analyzedLines || [],
        reconcile: casting?.reconcile,
        onApplied: async (edits) => {
          applyChapter(data, edits)
          queue.analyzedLines = [...(queue.analyzedLines || []), ...edits.map((c) => c.id)]
          await checkpoint()
        },
      })
      if (!result) return false
      if (director && data.context)
        await director.complete(data, data.context.summary || data.context.event)
      // Only committed edits survive a pause. Re-analyse remaining local
      // takes on resume, without charging for the already saved sentences.
      if (!queue.localTakes?.length) {
        queue.analyzed = queue.chapter
        delete queue.analyzedLines
      }
      await checkpoint()
    }
    data.cues = trialLines(queue, data.cues)
    if (queue.directVoice) {
      if (!voices().includes(queue.directVoice))
        throw new Error('指定的直读音色不可用，请在设置中恢复音色或重新创建任务。')
      const saved = data.cues.filter((c) => c.current).length
      const revised = data.cues.filter((c) => !c.current && c.speech && c.speech !== c.text).length
      if (
        (saved || revised) &&
        saved < data.cues.length &&
        !(await ask(
          '继续直读第 ' + queue.chapter + ' 章？',
          '将保留 ' +
            saved +
            ' 句已有录音，其余句子只按原文合成。' +
            (revised ? '其中 ' + revised + ' 句已有配音稿或译稿，本次不朗读这些修改。' : '') +
            '已有录音的音色或语言可能不同。',
          '仅补齐缺句',
        ))
      )
        return false
      data.directVoice = queue.directVoice
      data.beforeDirect = new Map(data.cues.map((c) => [c.id, c]))
      data.cues = originalLines(data.cues)
    } else if (queue.targets) {
      if (
        !(await translateChapter({
          data,
          targets: queue.targets,
          refreshLegacy: queue.refreshLegacy,
          request,
          confirm,
          stopped: () => pausing,
          reserve,
          onApplied: (edits) => applyChapter(data, edits),
        }))
      )
        return false
    }
    if (data.context) director.remember(data, data.context.summary)
    if (!pausing && sound) {
      await sound.produce(data, queue, {
        meteredCall: request,
        approve: async ({ cost, model, revision, count }) => {
          if (pausing) return false
          if (approval) {
            approval.check(queue, services.estimate([]))
            if (!approval.includesSound(queue.chapter)) return false
          } else if (
            !(await ask(
              '用 AI 编排第 ' + queue.chapter + ' 章音效？',
              '将过滤后的 ' +
                count +
                ' 句台本、候选音效和相关前情编号发往 ' +
                model +
                '。另计一次用量，预计预留 ' +
                amount(cost) +
                '。取消后继续本机匹配。',
              '确认编排',
            ))
          )
            return false
          if (pausing || revision !== services.estimate([]).revision) return false
          receiving = '正在编排音效'
          await reserve(cost)
          return !pausing
        },
      })
    }
    if (queue.scriptOnly || pausing) return !pausing
    if (
      !queue.recast &&
      !queue.directVoice &&
      !queue.soloVoice &&
      services?.matchVoices &&
      data.cues.some((c) => !c.current)
    ) {
      receiving = '正在匹配角色音色'
      sync()
      if (
        !(await services.matchVoices({
          data,
          task: queue,
          automaticPublic: !!(approval && queue.chapterAuto),
          actors: await casting.actors(data.book),
          resolve: casting.resolve,
          bind: casting.bind,
          meteredCall: meter.send,
          reserve,
          checkpoint,
          stopped: () => pausing,
        }))
      )
        return false
    }
    if (!queue.directVoice && queue.cast) await casting.assign(data)
    if (queue.chapterAuto) {
      for (const cue of data.cues) {
        if (cue.current) continue
        const line = getSpeech(cue, data)
        if (
          !line.silent &&
          !online(line) &&
          (cue.originalScript || !casting.resolve(data.book, cue.role)?.voice)
        )
          throw Error('未找到可用的在线音色，请核对语音服务和角色选声。')
      }
    }
    receiving = '正在合成配音'
    sync()
    if (
      pausing ||
      !(await authorize(
        data.cues.filter((c) => !c.current),
        data,
        () => pausing,
        approval,
      ))
    )
      return false
    const make = (cue) => {
      const speech = getSpeech(cue, data)
      const policy =
        !queue.recast && online(speech) ? services.speechPolicy?.(speech.profileId) : null
      return { cue, speech, policy: cue.replaces ? { ...policy, merge: false } : policy || {} }
    }
    const checked = (line) => {
      approval?.check(queue, services.estimate([]))
      if (!online(line.speech)) return
      const grant = grants.get(data)
      if (
        !grant ||
        grant.source !== data ||
        grant.revision !== services.estimate([]).revision ||
        grant.items.get(line.cue.id) !== JSON.stringify(line.speech) ||
        JSON.stringify(getSpeech(line.cue, data)) !== JSON.stringify(line.speech)
      )
        throw new Error('音色或服务已更新，继续前请重新核对用量。')
    }
    const changed = []
    const completed = ({ cue }, result) => {
      if (result.fallback && !queue.fallback) {
        queue.fallback = true
        notify('压缩失败，本次任务改用 WAV。请检查本机 FFmpeg。')
      }
      const visible = book()
      if (visible?.book.id === queue.book && visible.chapter === queue.chapter) {
        const saved = visible.cues.find((c) => c.id === cue.id)
        if (saved) {
          Object.assign(saved, {
            ...(cue.originalScript ? result.script || editFields(cue) : {}),
            current: result.current,
            pendingVersion: null,
            previous: result.previous,
            route: result.route ?? null,
            durationMs: result.durationMs,
          })
          if (cue.originalScript) changed.push(saved)
        }
      }
    }
    const execute = async (group) => {
      if (pausing) return false
      group.forEach(checked)
      if (group.length > 1) {
        const items = group.map(({ cue, speech, continuous }) => {
          return {
            id: cue.id,
            speech: { ...speech, continuous: !!continuous },
            expectedScript: editFields(data.beforeDirect?.get(cue.id) || cue),
          }
        })
        const merged = await sendSpeech(
          'speakGroup',
          {
            ...scope,
            items,
            mp3: prefs.compressAudio && !queue.fallback,
          },
          group,
          checked,
        )
        if (merged !== null) {
          if (merged.warning) notify(merged.warning)
          group.forEach((line, i) => completed(line, merged.items[i]))
          return true
        }
      }
      for (const line of group) {
        if (pausing) return false
        checked(line)
        const { cue, speech } = line
        const result = await sendSpeech(
          cue.replaces ? 'retakeCue' : 'speakCue',
          {
            ...scope,
            id: cue.id,
            expected: cue.replaces,
            expectedRole: queue.recast?.role,
            expectedScript: cue.originalScript || editFields(data.beforeDirect?.get(cue.id) || cue),
            ...(cue.originalScript ? { draft: editFields(cue), localRetake: true } : {}),
            mp3: prefs.compressAudio && !queue.fallback,
            speech,
          },
          [line],
          checked,
        )
        completed(line, result)
      }
      return true
    }
    let index = 0
    while (index < data.cues.length) {
      if (pausing) return false
      if (data.cues[index].current) {
        queue.index = ++index
        sync()
        continue
      }
      const { jobs, next } = nextJobs(data.cues, index, make)
      const lines = jobs.flat()
      lines.forEach(checked)
      if (online(lines[0].speech))
        await reserve(services.estimate(lines.map((row) => row.speech)).cost)
      lines.forEach(({ cue }) => liveCues.add(cue.id))
      try {
        if (pausing || !(await processJobs(jobs, execute))) return false
      } finally {
        liveCues.clear()
        receiving = ''
        if (changed.length) updated(false, changed.splice(0))
      }
      queue.index = index = next
      sync()
    }
    return true
  }
  const invalidResult =
    /语言模型返回空标注|译稿语种|台本无法解析|台词编号、数量|译稿不完整|语言模型未返回有效 JSON/
  async function reviewRemaining() {
    const order = remaining(queue)
    if (queue.pendingSpeech?.length) {
      const remainingRows = []
      const chapters = new Map()
      for (const row of queue.pendingSpeech) {
        if (!order.includes(row.chapter)) continue
        if (!chapters.has(row.chapter))
          chapters.set(
            row.chapter,
            await call('open', {
              book: queue.book,
              chapter: row.chapter,
              mode: 'peek',
              compact: true,
              readOnly: true,
            }),
          )
        const data = chapters.get(row.chapter)
        const cues = row.cues.filter(({ id, prior }) => {
          const cue = data.cues.find((cue) => cue.id === id)
          return cue && (!cue.current || cue.current === prior)
        })
        if (cues.length) remainingRows.push({ ...row, cues })
      }
      if (remainingRows.length) queue.pendingSpeech = remainingRows
      else delete queue.pendingSpeech
      await checkpoint()
    }
    const task = { ...queue, ranges: intervals(order), skipped: [] }
    const state = await services.refresh()
    const proposed =
      queue.batchApproval || queue.chapterAuto
        ? scopedApproval(queue, order, state, { chapter: !!queue.chapterAuto })
        : null
    if (pausing) return false
    const plan = await quoteBatch(task, {
      approval: proposed,
      quoteSound: sound?.quote,
      call,
      getSpeech,
      services,
      getContext: director?.get,
      stopped: () => pausing,
      progress: (n, total) => {
        queue.error = '复核剩余章节 · ' + n + ' / ' + total
        sync()
      },
    })
    queue.error = ''
    if (!plan || pausing) return false
    const used = (queue.spent || 0) / 1e6
    const budget = queue.limit
      ? '本批已用及预留 ' + amount(used) + '，上限 ' + amount(queue.limit) + '。'
      : '本批未设单独上限。'
    const details = proposed?.seal(plan)
    const accepted = await ask(
      queue.chapterAuto
        ? '继续自动制作本章？'
        : proposed
          ? '仅本次允许所选章节连续制作？'
          : queue.reviewed
            ? '按校对稿补齐配音？'
            : '按当前设置继续制作？',
      queue.title +
        ' · ' +
        kindName(queue) +
        ' · 剩余 ' +
        plan.chapters +
        ' 章。识别 ' +
        plan.roles +
        ' 句，翻译 ' +
        plan.translations +
        ' 句，已录 ' +
        plan.ready +
        ' 句，待配 ' +
        plan.missing +
        ' 句。' +
        (queue.localTakes?.length ? '仅重配已确认范围内尚未替换的本机录音，保留上一版。' : '') +
        '按现有台本预估新增 ' +
        amount(plan.total) +
        '。' +
        budget +
        (retryNotice(queue) ? '\n' + retryNotice(queue) : '') +
        (queue.limit && used + plan.total > queue.limit
          ? '预估超过上限，将在额度不足时暂停。'
          : '') +
        (plan.noVoice ? '仍有 ' + plan.noVoice + ' 句缺少音色。' : '') +
        (details || '选声和改稿可能改变实际费用，已保存的结果会保留。'),
      queue.pendingSpeech?.length
        ? '已核对，继续制作'
        : proposed
          ? '确认本批用量'
          : queue.reviewed
            ? '立即配音'
            : '继续制作',
    )
    if (!accepted || pausing) return false
    if (proposed) {
      proposed.check(queue, await services.refresh())
      approval = proposed
    }
    return !pausing
  }
  async function processQueue(recheck = false, grant) {
    if (active || !queue) return
    active = true
    approval = grant
    pausing = false
    queue.error = ''
    sync()
    let finished = false,
      completedScript
    monitor?.start()
    try {
      if (!(await flush())) return
      if (
        !approval &&
        (queue.chapterAuto ||
          queue.batchApproval ||
          ((recheck || queue.reviewed || queue.pendingSpeech?.length) && services)) &&
        !(await reviewRemaining())
      )
        return
      const from = Math.max(0, currentOrder.indexOf(queue.chapter))
      for (let i = from; i < currentOrder.length; i++) {
        if (pausing) return
        queue.chapter = currentOrder[i]
        if (queue.chapterWork?.[queue.chapter]) {
          queue.analyzedLines = queue.chapterWork[queue.chapter]
          delete queue.chapterWork[queue.chapter]
        }
        monitor?.record('chapter', queue.chapter)
        try {
          try {
            if (!(await produceChapter())) return
          } finally {
            await meter.finish()
            approval?.check(queue, services.estimate([]))
          }
          monitor?.record('saved', queue.chapter)
          if (queue.failed) delete queue.failed[queue.chapter]
        } catch (e) {
          if (!queue.scriptOnly || !invalidResult.test(e.message)) throw e
          monitor?.record('format', queue.chapter, e)
          queue.failed ??= {}
          queue.failed[queue.chapter] = e.message.slice(0, 150)
        }
        queue.index = 0
        delete queue.analyzedLines
        if (i + 1 < currentOrder.length) {
          queue.chapter = currentOrder[i + 1]
          await checkpoint()
        }
      }
      if (Object.keys(queue.failed || {}).length) {
        const failed = currentOrder.filter((n) => queue.failed[n])
        queue.ranges = intervals(failed)
        queue.first = Math.min(...failed)
        queue.last = Math.max(...failed)
        queue.chapter = failed[0]
        queue.skipped = []
        queue.error = failed.length + ' 章待重试，其余已完成。'
        currentOrder = failed
        notify(queue.error)
      } else {
        const selection = scriptScope(queue)
        if (selection) {
          if (scriptScopes.size >= 20) scriptScopes.delete(scriptScopes.keys().next().value)
          scriptScopes.set(selection.book, selection)
          if (view?.el.open && book()?.book?.id === selection.book) completedScript = selection
        }
        notify(
          (queue.scriptOnly ? '台本分析完成 · ' : '制作完成 · ') +
            queue.title +
            (queue.fallback ? ' · 已改用 WAV' : ''),
        )
        view?.close()
        finished = true
        activate(waiting.shift())
      }
    } catch (e) {
      if (!pausing)
        monitor?.record(/费用|上限|限额/.test(e.message) ? 'limit' : 'failure', queue.chapter, e)
      queue.error = '第 ' + queue.chapter + ' 章 · ' + e.message
      notify('制作已暂停 · ' + e.message)
    } finally {
      approval = undefined
      receiving = ''
      monitor?.record(finished ? 'finished' : 'pause')
      active = false
      pausing = false
      sync()
      await checkpoint()
      updated()
      if (completedScript && openProof && !active && book()?.book?.id === completedScript.book)
        continueFromScript(completedScript)
    }
  }
  function drawWaiting() {
    if (!view?.el.open) return
    const list = view.get('.queueLater')
    if (!list.replaceChildren) return
    list.replaceChildren()
    for (const [i, item] of waiting.entries()) {
      const row = document.createElement('div')
      const name = document.createElement('span')
      name.textContent =
        item.title + ' · ' + kindName(item) + ' · ' + chapterNumbers(item).length + ' 章'
      const action = (label, fn) =>
        textButton(
          label,
          guard(async () => {
            if (active) return
            await fn()
            await checkpoint()
            drawWaiting()
            sync()
          }),
        )
      const switchTo = action('切换', () => {
        waiting[i] = queue
        activate(item)
      })
      const up = action('上移', () => {
        if (i > 0) waiting.splice(i - 1, 0, ...waiting.splice(i, 1))
      })
      up.disabled = !i
      const remove = action('移除', async () => {
        if (await ask('移除待办？', '已保存的台本和录音都会保留。', '移除')) waiting.splice(i, 1)
      })
      row.append(name, switchTo, up, remove)
      list.append(row)
    }
  }
  function progress() {
    if (!queue || view?.el.open) return
    view = panel(
      '制作队列',
      '<h3 class="batchName"></h3><progress></progress><p class="queueStatus muted"></p><div class="queueBill"><small class="queueCost muted"></small><button type="button" class="queueLimit">调整上限</button></div><div class="lineup"><button class="queueToggle primary" type="button"></button><button type="button" class="queueOrder">调整章节</button><button type="button" class="queueClear">移除任务</button><button class="minimize" type="button">后台制作</button></div><p class="queueFails"></p><button type="button" class="queueRetry">只重试失败章节</button><section class="queueLater"></section><p class="muted">每次只运行选中的任务。已保存的台本与录音会保留，其他待办按顺序等待你继续。</p>',
      '',
    )
    view.get('.queueToggle').onclick = guard(() => (active ? pause() : run(true)))
    view.get('.queueOrder').onclick = guard(async () => {
      if (active) return
      const previous = queue
      await orderPanel(previous, call, async (next) => {
        if (active || previous !== queue) throw Error('任务已变化，请重新调整。')
        activate(next)
        try {
          await checkpoint()
        } catch (e) {
          activate(previous)
          throw e
        }
      })
    })
    view.get('.minimize').onclick = view.close
    if (monitor) view.get('.panelBody').append(textButton('后台制作与诊断', guard(monitor.open)))
    view.get('.queueLimit').onclick = () => {
      const edit = panel(
        '调整本批费用上限',
        '<label>上限（元）<input type="number" name="limit" min="0" max="10000" step="0.000001" required></label><p class="muted">填写 0 不设单批上限，已预留额度不会重置。每日上限仍然有效。</p>',
      )
      edit.get('input').value = queue.limit || 0
      edit.submit(async (v) => {
        if (active) return false
        queue.limit = Number(v.limit)
        if (!queue.limit) delete queue.batchApproval
        await checkpoint()
        sync()
      })
    }
    view.get('.queueRetry').onclick = guard(async () => {
      if (active) return
      const failed = currentOrder.filter((n) => queue.failed?.[n])
      if (!failed.length) return
      const rest = currentOrder
        .slice(currentOrder.indexOf(queue.chapter))
        .filter((n) => !failed.includes(n))
      if (rest.length) {
        if (!(await ask('只重试失败章节？', '其余未完成章节继续保留在待办中。', '重试'))) return
        const other = {
          ...persistable(queue),
          first: Math.min(...rest),
          last: Math.max(...rest),
          chapter: rest[0],
          ranges: intervals(rest),
          skipped: [],
          failed: {},
        }
        waiting.unshift(other)
      }
      Object.assign(queue, {
        first: Math.min(...failed),
        last: Math.max(...failed),
        chapter: failed[0],
        ranges: intervals(failed),
        skipped: [],
        analyzedLines: [],
      })
      currentOrder = failed
      drawWaiting()
      await checkpoint()
      await run(true)
    })
    view.get('.queueClear').onclick = guard(async () => {
      if (active || !(await ask('移除制作任务？', '本书已完成的录音和台本不会被清除。', '移除')))
        return
      view.close()
      activate(waiting.shift())
      await checkpoint()
      if (queue) progress()
    })
    sync()
    drawWaiting()
  }
  indicator.onclick = progress
  function continueFromScript(selection) {
    const d = panel(
      '台本已就绪',
      '<p class="muted completedRange"></p><p class="muted">可以先逐句校对，或直接核对配音用量。已录句子会保留，配音时不再识别角色或翻译。稍后也可在批量制作中沿用本次范围。</p><button type="button" class="proofNow">先校对台本</button>',
      '沿用选章，查看配音用量',
    )
    d.get('.completedRange').textContent =
      '共 ' +
      selection.count +
      ' 章 · ' +
      selection.range.slice(0, 80) +
      (selection.range.length > 80 ? '…' : '')
    const valid = () => book()?.book?.id === selection.book && !active
    d.get('.proofNow').onclick = guard(async () => {
      if (!valid()) return d.error('书籍或任务已变化，请重新打开。')
      d.close()
      await openProof()
    })
    d.submit(async () => {
      if (!valid()) throw Error('书籍或任务已变化，请重新打开。')
      d.close()
      await prepare(false, null, null, selection)
    })
  }
  async function prepare(direct = false, follow = null, chapterTask = null, completed = null) {
    if (!(await flush())) return
    if (follow && (book() !== follow.data || active))
      throw Error('请先暂停当前制作任务，再从这里开始听。')
    const data = book(),
      n = data.chapters.length
    if (chapterTask && chapterTask !== data) return
    const ahead =
      chapterTask && prefs.batchAhead && prefs.batchLimit
        ? preproduction(data, prefs, (await call('readyChapters', { book: data.book.id })).chapters)
        : []
    if (data !== book()) return
    const p = panel(
      follow?.last ? '试配样片' : follow ? '边配边听' : direct ? '原文直读' : '批量制作',
      batchFields,
      null,
    )
    p.el.classList.add('batchSettings')
    // Require a deliberate action. Enter in a text or amount field must never start a task.
    const form = p.get('form')
    const blocker = p.get('.submit')
    blocker.hidden = blocker.disabled = true
    form.prepend(blocker)
    form.noValidate = true
    p.get('.batchName').textContent = data.book.title + ' · 共 ' + n + ' 章'
    const first = p.get('[name=first]'),
      last = p.get('[name=last]')
    let trial = false,
      reviewing = false
    const selected = new Set(automaticScope(data, prefs).map((c) => c.number))
    const extras = data.chapters.filter((c) => !selected.has(c.number))
    const narrator = p.get('[name=narrator]')
    const custom = p.get('[name=ranges]')
    const options = p.get('.batchOptions')
    const estimate = p.get('.batchEstimate')
    for (const detail of p.el.querySelectorAll('.panelBody > details')) {
      detail.addEventListener('toggle', () => {
        if (detail.open && p.el.open) detail.scrollIntoView({ block: 'nearest' })
      })
    }
    const recognize = p.get('[name=auto]')
    if (follow) recognize.disabled = recognize.closest('label').hidden = false
    const showVoice = productionVoice(
      narrator,
      voices,
      (!direct && prefs.productionSolo && prefs.soloVoice) || prefs.voice,
    )
    // Avoid building a large voice catalogue for script-only actions.
    if (direct || follow) {
      p.get('.batchMain').before(p.get('.batchVoice'))
      showVoice(true)
    }
    options.ontoggle = () => {
      if (options.open) showVoice(true)
    }
    const savedTargets = prefs.languages?.[data.book.id]
    const source = p.get('[name=useSource]')
    const updateLanguages = () => {
      const enabled = !p.get('[name=narration]').value && !p.get('[name=dialogue]').value
      p.get('.sourceMode').hidden = !enabled
      source.disabled = !enabled
      source.checked = enabled && !!savedTargets
      const legacy = p.get('[name=refreshLegacy]')
      legacy.disabled = legacy.closest('label').hidden = enabled
      legacy.checked = false
    }
    for (const name of ['narration', 'dialogue']) {
      const input = p.get('[name=' + name + ']')
      for (const [key, label] of Object.entries(languages)) input.add(new Option(label, key))
      input.value = savedTargets?.[name === 'narration' ? 'narrator' : 'dialogue'] || ''
      input.onchange = updateLanguages
    }
    updateLanguages()
    const deferral = p.get('[name=defer]')
    deferral.checked = !!queue
    deferral.disabled = active
    const startCue = p.get('[name=startCue]'),
      endCue = p.get('[name=endCue]')
    startCue.max = endCue.max = data.cues.length
    startCue.value = 1
    endCue.value = Math.min(10, data.cues.length)
    const limitField = p.get('[name=limit]')
    const showLimit = () => {
      const limit = limitField.valueAsNumber
      p.get('#batchLimitState').hidden = limit !== 0
      p.get('.batchLimit').textContent = limitField.validity.valid
        ? limit
          ? '本批上限 ' + limit + ' 元'
          : '本批不限额'
        : '请检查上限'
    }
    limitField.value = prefs.batchLimit || 0
    limitField.addEventListener('input', showLimit)
    showLimit()
    const drawActions = () =>
      renderActions(p, {
        direct,
        follow,
        trial: trial && !follow,
        solo: prefs.productionSolo,
        reviewed: reviewing,
        defer: deferral.checked,
        recognize: recognize.checked,
      })
    deferral.onchange = recognize.onchange = drawActions
    const skip = p.get('.batchSkip')
    skip.querySelector('span').textContent = '按连播设置跳过非正文（' + extras.length + ' 章）'
    skip.title = extras.map((c) => c.title + ' · ' + c.extraReason).join('\n')
    const range = (preset, chapterList = '') => {
      first.value = preset === 'whole' ? 1 : data.chapter
      last.value = preset === 'whole' ? n : data.chapter
      custom.value = chapterList
      skip.hidden = preset !== 'whole' || !extras.length
      trial = preset === 'trial'
      reviewing = preset === 'reviewed'
      for (const button of p.el.querySelectorAll('.rangeChoices button'))
        button.setAttribute(
          'aria-pressed',
          String(button.classList.contains(reviewing ? 'batchList' : preset)),
        )
      p.get('.trialSelection').hidden = !trial || !!follow
      p.get('.batchConsent').hidden = p.get('.batchConsentNote').hidden = trial
      p.get('[name=batchApproval]').disabled = trial
      if (trial) p.get('[name=batchApproval]').checked = false
      p.get('.batchMore').open = false
      estimate.open = false
      drawActions()
      form.dispatchEvent(new Event('input'))
    }
    p.get('.trial').onclick = () => range('trial')
    p.get('.whole').onclick = () => range('whole')
    p.get('.only').onclick = () => range('only')
    if (follow) {
      startCue.value = follow.first
      endCue.value = follow.last ?? data.cues.length
      deferral.checked = false
      deferral.disabled = true
      deferral.closest('label').hidden = true
      p.get('.rangeChoices').hidden = true
      p.get('.batchRange').hidden = true
      p.get('.batchName').textContent =
        data.book.title +
        ' · 第 ' +
        data.chapter +
        ' 章 · 第 ' +
        follow.first +
        (follow.last ? '–' + follow.last + ' 句 · 仅试配此段' : ' 句至章末')
      range('trial')
    } else if (direct) range('whole')
    else if (ahead.length > 1) {
      range('batchList', ahead.join('，'))
      p.get('.batchName').textContent =
        data.book.title + ' · 本章及后续 ' + (ahead.length - 1) + ' 章待配正文'
    } else range('only')
    let status
    const selectedNumbers = () => {
      const ranges = chapterRanges(custom.value, n)
      const task = {
        book: data.book.id,
        first: ranges[0]?.[0] ?? Number(first.value),
        last: ranges.at(-1)?.[1] ?? Number(last.value),
        ranges,
        skipped:
          !ranges.length && !p.get('.batchSkip').hidden && p.get('[name=skip]').checked
            ? extras.map((c) => c.number)
            : [],
      }
      if (task.last > n) throw Error('结束章超出目录，请调整范围。')
      return chapterNumbers(task)
    }
    const summary = () => {
      try {
        const numbers = selectedNumbers()
        const selection = p.get('.batchRange')
        selection.title = selectedSummary(numbers, status)
        selection.textContent = trial
          ? '第 ' + data.chapter + ' 章 · 仅试配所选句子'
          : selectedSummary(numbers, status, true)
      } catch (e) {
        p.get('.batchRange').textContent = e.message
      }
    }
    summary()
    if (!follow)
      call('bookOverview', { book: data.book.id })
        .then((result) => {
          if (!p.el.open || result?.chapters?.length !== n) return
          status = result.chapters
          summary()
        })
        .catch(() => {})
    p.get('.batchList').onclick = () => {
      p.error('')
      try {
        chooseChapters(
          data.chapters,
          selectedNumbers(),
          (value) => range('batchList', value),
          status,
          data.chapter,
        )
      } catch (e) {
        p.error(e.message)
      }
    }
    function buildTask(values) {
      if (values.mode === 'direct' || values.mode === 'solo') {
        showVoice(true)
        values.narrator = narrator.value
      }
      if (
        follow &&
        (book() !== data ||
          active ||
          +values.first !== data.chapter ||
          +values.last !== data.chapter ||
          +values.startCue !== follow.first ||
          +values.endCue !== (follow.last ?? data.cues.length) ||
          values.ranges ||
          !['direct', 'script', 'solo'].includes(values.mode))
      )
        throw Error('收听范围或制作状态已变化，请重新选择。')
      const ranges = chapterRanges(values.ranges, n)
      const from = ranges[0]?.[0] ?? +values.first
      const to = ranges.at(-1)?.[1] ?? +values.last
      if (!Number.isInteger(from) || !Number.isInteger(to) || from < 1 || to > n || to < from)
        throw new Error('请核对起始章和结束章。')
      const skipped =
        !ranges.length && !p.get('.batchSkip').hidden && values.skip
          ? extras.map((c) => c.number)
          : []
      if (skipped.length >= n) throw new Error('没有可制作的正文，请取消跳过非正文。')
      const simple = values.mode === 'direct'
      const solo = values.mode === 'solo'
      const reviewed = values.mode === 'reviewed'
      if ((simple || solo) && !values.narrator) {
        if (options.contains(narrator)) options.open = true
        throw new Error('请选择旁白音色。没有可用音色时，请先配置朗读服务。')
      }
      const targets =
        !simple && !reviewed && (values.narration || values.dialogue || values.useSource)
          ? { narrator: values.narration, dialogue: values.dialogue }
          : undefined
      if (
        (solo && targets && targets.narrator !== targets.dialogue) ||
        (values.mode === 'translate' && !targets)
      ) {
        options.open = p.get('.batchLanguages').open = true
        requestAnimationFrame(() => p.get('[name=narration]').focus())
        throw Error(
          solo
            ? '单音色配音请为旁白和对白选择同一语言。'
            : '请选择配音语言，或勾选「已有自动译稿切回原文」。',
        )
      }
      const excerpt = trial && values.mode !== 'analyze'
      if (
        excerpt &&
        (!Number.isInteger(+values.startCue) ||
          +values.startCue < 1 ||
          !Number.isInteger(+values.endCue) ||
          +values.endCue < +values.startCue ||
          +values.endCue > data.cues.length)
      )
        throw new Error('请核对选段的起止句。')
      if (!limitField.validity.valid || (values.batchApproval && !(+values.limit > 0))) {
        options.open = true
        requestAnimationFrame(() => limitField.focus())
        throw Error(
          !limitField.validity.valid
            ? '请填写有效上限，0 表示不限额。'
            : '一次确认需要设置大于零的本批上限。',
        )
      }
      return {
        book: data.book.id,
        title: data.book.title,
        first: from,
        last: to,
        chapter: from,
        ranges,
        scriptOnly: values.mode === 'analyze' || values.mode === 'translate',
        auto:
          values.mode === 'analyze' ||
          values.mode === 'automatic' ||
          (values.mode === 'script' && !!values.auto),
        ...(reviewed ? { reviewed: true } : {}),
        ...(values.batchApproval && !trial ? { batchApproval: true } : {}),
        cast: ['script', 'automatic'].includes(values.mode) && !!values.cast,
        skipped,
        directVoice: simple ? values.narrator : '',
        soloVoice: solo ? values.narrator : '',
        trial: excerpt,
        ...(follow ? { streaming: true } : {}),
        startCue: excerpt ? +values.startCue : undefined,
        endCue: excerpt ? +values.endCue : undefined,
        targets,
        ...(targets && values.refreshLegacy ? { refreshLegacy: true } : {}),
        limit: +values.limit,
      }
    }
    const result = p.get('.batchAmount')
    let serial = 0
    form.addEventListener('input', () => {
      p.error('')
      summary()
      serial++
      result.hidden = true
    })
    const showEstimate = async (mode) => {
      const id = ++serial
      p.error('')
      result.hidden = false
      result.textContent = '正在查看录音与台本…'
      try {
        const task = buildTask({ ...Object.fromEntries(new FormData(form)), mode })
        await services.refresh()
        if (id !== serial || !p.el.open) return
        const plan = await quoteBatch(task, {
          quoteSound: sound?.quote,
          getContext: director?.get,
          call,
          getSpeech,
          services,
          stopped: () => id !== serial || !p.el.open,
          progress: (n, total) => {
            if (id === serial) result.textContent = '已检查 ' + n + ' / ' + total + ' 章'
          },
        })
        if (!plan || id !== serial) return
        result.textContent =
          actionName(mode) +
          ' · ' +
          plan.chapters +
          ' 章 · 已录 ' +
          plan.ready +
          ' 句 · 待配 ' +
          plan.missing +
          ' 句（' +
          plan.textSize +
          ' 字，含 ' +
          plan.silent +
          ' 句静音） · 识别 ' +
          plan.roles +
          ' 句 · 翻译 ' +
          plan.translations +
          ' 句。按当前朗读稿和音色预估 ' +
          amount(plan.total) +
          '（文字 ' +
          amount(plan.chat / 1e6) +
          '，语音 ' +
          amount(plan.voice / 1e6) +
          '）。' +
          (plan.noVoice ? '缺少音色 ' + plan.noVoice + ' 句。' : '') +
          (task.limit && plan.total > task.limit ? '预估超过本批上限。' : '') +
          '选声、设计和注册另计。译稿与角色调整后可能变化，以服务商账单为准。'
      } catch (e) {
        if (id === serial) {
          result.hidden = true
          p.error(e.message)
        }
      } finally {
        if (id === serial && !result.hidden && estimate.open)
          result.scrollIntoView({ block: 'nearest' })
      }
    }
    p.get('.estimateActions').onclick = (event) => {
      const trigger = event.target.closest('[data-quote]')
      if (trigger) showEstimate(trigger.dataset.quote)
    }
    const recent = scriptScopes.get(data.book.id)
    if (recent && recent.last <= n && !follow && !direct && !chapterTask) {
      const resume = p.get('.batchResumeScript')
      resume.hidden = false
      resume.textContent = '沿用最近台本范围 · ' + recent.count + ' 章，按校对稿配音'
      resume.onclick = () => {
        range('reviewed', recent.range)
        estimate.open = true
        showEstimate('reviewed')
      }
      if (completed === recent) resume.click()
    }
    p.submit(async (values) => {
      if (!values.mode) return false
      serial++
      const task = buildTask(values)
      if (!task.directVoice && !task.reviewed) {
        prefs.languages ??= {}
        if (task.targets?.narrator || task.targets?.dialogue)
          prefs.languages[task.book] = task.targets
        else delete prefs.languages[task.book]
      }
      if (ahead.length > 1 && !task.limit && chapterNumbers(task).length > 1)
        throw Error('自动预制需要设置单批上限。')
      prefs.batchLimit = task.limit
      if (!task.limit) prefs.batchAhead = 0
      await savePrefs()
      const defer = deferral.checked || active
      await startTask(task, { defer, follow, panel: p })
    })
  }
  async function startTask(task, { defer, follow, panel: p, grant }) {
    const previous = queue,
      oldWaiting = structuredClone(waiting)
    if (queue && defer && !active) {
      const all = [structuredClone(queue), ...structuredClone(waiting)]
      enqueue(all, task)
      activate(all.shift())
      waiting = all
    } else if (queue && defer) enqueue(waiting, task)
    else {
      if (queue) waiting.unshift(queue)
      activate(task)
    }
    try {
      await checkpoint()
    } catch (e) {
      waiting = oldWaiting
      activate(previous)
      throw e
    }
    sync()
    p.close()
    if (defer) {
      notify('已加入制作待办')
      return
    }
    if (!follow) progress()
    guard(() => run(false, grant))()
    if (follow) guard(follow.started)()
  }

  async function startChapter(data, { edit, local }) {
    if (
      active ||
      (queue?.chapterAuto && queue.book === data.book.id && queue.chapter === data.chapter)
    )
      return progress()
    if (!(await flush()) || data !== book()) return
    const state = await services.refresh()
    if (data !== book()) return
    const missingCount = data.cues.filter((c) => !c.current).length
    const takes = state.speech ? localTakes(data, casting.resolve) : []
    if (!takes.length && !missingCount) return edit()
    const task = {
      book: data.book.id,
      title: data.book.title,
      first: data.chapter,
      last: data.chapter,
      chapter: data.chapter,
      chapterAuto: true,
      auto: true,
      limit: prefs.batchLimit || 0,
      ...(takes.length ? { localTakes: takes } : { targets: prefs.languages?.[data.book.id] }),
    }
    const preview = { ...data }
    prepareRetakes(preview, task)
    const issue = setupIssue(state, preview.cues)
    const secondary = (p, label, className, action) => {
      const button = textButton(
        label,
        guard(() => {
          p.close()
          if (book() === data) return action()
        }),
      )
      button.className = className
      p.get('footer').prepend(button)
    }
    if (issue) {
      const [reason, action] = {
        speech: [
          '请选择语音服务并同步音色。配置 MOSS 后可自动匹配角色，无需手动导入。',
          '配置语音服务',
        ],
        chat: ['需要语言模型识别旁白和对白。配置后将按角色自动选声并合成。', '配置角色识别'],
        policy: ['MOSS 自动选声已关闭。请选择公用音色或你希望使用的选声策略。', '设置角色选声'],
      }[issue]
      const p = panel('设置自动配音', '<p class="muted"></p>', action)
      p.get('p').textContent = reason
      if (!missingCount) secondary(p, '编辑已有录音', 'chapterEdit', edit)
      else if (!state.speech && prefs.voice && !prefs.voice.startsWith('在线 · '))
        secondary(p, '仅用本机音色', 'localChapter', local)
      p.submit(() => {
        p.close()
        return services.configureProduction(issue)
      })
      return
    }
    checkMode(preview, '')
    const grant = scopedApproval(task, [data.chapter], state, { chapter: true })
    const plan = await quoteBatch(task, {
      approval: grant,
      quoteSound: sound?.quote,
      call,
      getSpeech,
      services,
      getContext: director?.get,
      stopped: () => data !== book() || active,
      progress: () => {},
    })
    if (!plan || data !== book() || active) return
    const details = grant.seal(plan)
    const engine = state.speech.protocol === 'moss' ? 'MOSS' : state.speech.model
    const p = panel(
      takes.length ? '重新制作本章' : '自动制作本章',
      '<section class="chapterPlan"><strong></strong><p class="chapterSteps"></p><p class="takeNote"></p><p class="muted"></p></section>',
      takes.length ? '确认重配' : '开始制作',
    )
    p.get('.chapterPlan strong').textContent = data.chapters[data.chapter - 1].title
    p.get('.chapterSteps').textContent =
      (plan.roles ? '识别角色 → ' : '') +
      (plan.soundChapters?.length ? '编排音效 → ' : '') +
      '自动选声 → ' +
      engine +
      ' 配音 · ' +
      plan.missing +
      ' 句'
    p.get('.takeNote').textContent =
      (takes.length
        ? '将重配 ' + takes.length + ' 句本机录音。每句成功后才替换，可逐句恢复上一版。'
        : '已录好的句子和手动选声会保留。') +
      (task.targets ? '按本书设置翻译。' : '') +
      (state.speech.protocol === 'moss' && state.voicePolicy?.mode === 'public'
        ? '为未选声的角色自动绑定公用音色。'
        : '')
    p.get('.chapterPlan .muted').textContent = details
    if (!missingCount) secondary(p, '编辑已有录音', 'chapterEdit', edit)
    if (prefs.batchAhead && prefs.batchLimit && !takes.length)
      secondary(p, '同时预制后续章节', 'scheduleChapter', () => prepare(false, null, data))
    p.submit(async () => {
      if (active || book() !== data) throw Error('当前章节或制作任务已变化，请重新确认。')
      grant.check(task, await services.refresh())
      await startTask(task, { panel: p, grant })
    })
  }
  q('.batch').onclick = guard(() => prepare())
  async function recast(data, role) {
    if (prefs.productionSolo) throw Error('请先在制作设置切回多角色模式。')
    if (active || !(await flush())) {
      notify('请先暂停制作队列。')
      return false
    }
    await services.refresh()
    const { chapters } = await call('roleRecordings', { book: data.book.id, role })
    const sample = getSpeech({ role, text: '试音', mood: '自然', pause: 0 }, data)
    if (!sample.voice) throw Error('请先为角色选声。')
    const choice = {
      role,
      ...(casting.resolve(data.book, role).reader ? { independent: true } : {}),
      voice: sample.voice,
      profileId: sample.profileId || '',
      routeScope: sample.routeScope || '',
      revision: sample.serviceRevision,
    }
    const order = []
    let count = 0,
      cost = 0,
      characters = 0
    for (const chapter of chapters) {
      const read = await call('open', {
        book: data.book.id,
        chapter,
        mode: 'peek',
        compact: true,
        readOnly: true,
      })
      const lines = recastLines(read, choice)
      if (!lines.length) continue
      const quote = services.estimate(lines.map((c) => getSpeech(c, read)))
      cost += quote.cost
      characters += quote.characters
      count += lines.length
      order.push(chapter)
    }
    if (!count)
      throw Error('本角色没有可换声的录音。将跳过单音色、原文直读、相同配置和来源未知的录音。')
    if (
      !(await ask(
        '重配「' + role + '」的旧录音？',
        '改用 ' +
          voiceLabel(sample.voice) +
          '，共 ' +
          order.length +
          ' 章、' +
          count +
          ' 句，预估 ' +
          amount(cost) +
          '。' +
          (characters ? '在线提交前将逐章确认。' : '') +
          (choice.independent
            ? '按独立朗读模型替换本角色的录音，可能跨服务。保留单音色、原文直读及每句的上一版。'
            : '仅替换同一服务的其他音色，每句保留上一版。'),
        '加入重配任务',
      ))
    )
      return false
    const task = {
      book: data.book.id,
      title: data.book.title,
      first: order[0],
      last: order.at(-1),
      chapter: order[0],
      ranges: intervals(order),
      skipped: [],
      recast: choice,
      limit: prefs.batchLimit || 0,
    }
    if (queue) waiting.unshift(queue)
    activate(task)
    await checkpoint()
    progress()
    guard(run)()
    return true
  }
  q('.cast').onclick = guard(() => casting.open())
  async function settle() {
    pause()
    await currentTask
  }
  return {
    restore,
    settle,
    recast,
    contains: (id) => [queue, ...waiting].some((item) => item?.book === id),
    authorize,
    prepare,
    startChapter,
    openChapter: (data) => prepare(false, null, data),
    follow: (data, first, started, last) => prepare(false, { data, first, started, last }),
    making: (data, id) => inProduction(queue, active && !pausing, data, id),
    get running() {
      return active
    },
  }
}
