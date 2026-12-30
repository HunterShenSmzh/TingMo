import { intervals, languages } from './batch-plan.mjs'

// A persisted task can request this dialog but can never store a grant.
// Endpoints and the chapter set are sealed only for the current foreground run.
const valid = (condition) => {
  if (!condition) throw Error('服务、费用上限或制作范围已变更，请重新确认本批用量。')
}
const money = (micro) => Number((micro / 1e6).toFixed(6)) + ' 元'
const chatHost = (state) => (state.chat && !state.chat.disabled ? new URL(state.chat.url).host : '')
const routeKey = ({ id, host, model }) => JSON.stringify([id, host, model])
const actionKey = ({
  auto,
  cast,
  reviewed,
  scriptOnly,
  targets,
  refreshLegacy,
  directVoice,
  soloVoice,
  chapterAuto,
  localTakes,
}) =>
  JSON.stringify([
    auto,
    cast,
    reviewed,
    scriptOnly,
    targets,
    refreshLegacy,
    directVoice,
    soloVoice,
    chapterAuto,
    localTakes,
  ])

export function scopedApproval(task, order, state, { chapter = false } = {}) {
  const chapters = new Set(order)
  const { book } = task
  let limit = task.limit
  const quoteLimit = chapter && limit === 0
  if (chapter) valid(task.chapterAuto && task.auto && chapters.size === 1 && !task.scriptOnly)
  const action = actionKey(task)
  const ranges = intervals(order)
  const scope =
    ranges
      .slice(0, 8)
      .map(([a, b]) => (a === b ? a : a + '–' + b))
      .join('、') + (ranges.length > 8 ? ' 等' : '')
  const revision = state.revision
  const daily = state.limit || 0
  let cap = Math.round(limit * 1e6)
  if (
    !quoteLimit &&
    (!Number.isFinite(limit) ||
      limit <= 0 ||
      !Number.isSafeInteger(cap) ||
      cap < 1 ||
      limit > 10000)
  )
    throw Error('本批统一确认必须设置大于零的单批费用上限。')
  valid(revision != null && chapters.size && chapters.has(task.chapter))
  const hosts = new Set(),
    soundChapters = new Set(),
    references = new Set(),
    routes = new Set()
  let text = '',
    sealed = false
  const config = (actual) => valid(actual.revision === revision && (actual.limit || 0) === daily)
  function check(current, actual) {
    valid(
      sealed &&
        current === task &&
        current.book === book &&
        actionKey(current) === action &&
        current.limit === limit &&
        chapters.has(current.chapter),
    )
    config(actual)
    if ((current.spent || 0) > cap)
      throw Error('本批实际用量已超出预估上限，后续请求已停止。请核对服务账单。')
  }
  const chat = (actual) => {
    config(actual)
    const host = chatHost(actual)
    valid(host && (sealed ? host === text : host === chatHost(state)))
    text = host
  }
  const speech = (quote) => {
    config(quote)
    const include = (set, value) => {
      if (sealed) valid(set.has(value))
      else set.add(value)
    }
    const targets = quote.hosts || (quote.host ? quote.host.split('、') : [])
    if (quote.characters) valid(targets.length)
    for (const host of targets) include(hosts, host)
    for (const host of quote.referenceHosts || []) include(references, host)
    for (const route of quote.routes || []) include(routes, routeKey(route))
  }
  return {
    chat,
    includesSound: (number) => sealed && soundChapters.has(number),
    speech,
    check,
    seal(plan) {
      valid(!sealed && actionKey(task) === action)
      const total = Math.round(plan.total * 1e6)
      valid(Number.isSafeInteger(total) && total >= 0 && plan.chapters === chapters.size)
      // A one-click chapter gets a finite, visible ceiling even if the user
      // has no saved batch limit. Leave room for one script review and round
      // up to cents. Never change the user's settings or an explicit limit.
      if (quoteLimit) {
        valid(Number.isSafeInteger(plan.chat) && plan.chat >= 0 && task.limit === 0)
        cap = Math.max(1, Math.ceil(((task.spent || 0) + total + plan.chat) / 10000)) * 10000
        valid(Number.isSafeInteger(cap) && cap <= 1e10)
        task.limit = limit = cap / 1e6
      }
      if ((task.spent || 0) + total > cap)
        throw Error('剩余制作预估超过本批费用上限，请缩小范围或调整上限。')
      if (daily && (state.usage?.spend || 0) + plan.total > daily)
        throw Error('剩余制作预估超过今日用量上限，请缩小范围或调整设置。')
      for (const number of plan.soundChapters || []) {
        valid(chapters.has(number) && text)
        soundChapters.add(number)
      }
      const mix = soundChapters.size
        ? '含 ' +
          soundChapters.size +
          ' 章 AI 编排。过滤后的台本、候选音效与有关前情编号发往 ' +
          text +
          '，每章另计一次请求。'
        : ''
      sealed = true
      if (chapter)
        return [
          text && plan.roles ? '原文、角色和上下文发往 ' + text + ' 识别角色。' : '沿用本章台本。',
          mix,
          hosts.size ? '朗读稿和角色资料发往 ' + [...hosts].join('、') + ' 合成。' : '',
          references.size ? '已绑定样音会发往 ' + [...references].join('、') + '。' : '',
          '预计新增 ' +
            money(total) +
            '，本章上限 ' +
            money(cap) +
            '。超限暂停，实际费用以服务商为准。',
        ].join('')
      return [
        '仅授权本次启动所选的 ' +
          chapters.size +
          ' 章（第 ' +
          scope +
          ' 章）。暂停或更换服务后需再次确认。',
        mix,
        task.targets
          ? '旁白 · ' +
            languages[task.targets.narrator || ''] +
            '，对白 · ' +
            languages[task.targets.dialogue || ''] +
            '。按需切回原文、复用或更新自动译稿。' +
            (task.refreshLegacy ? '含未核验旧稿重译。' : '沿用未核验的同语种旧译稿。') +
            '保留手写稿和录音。'
          : '',
        text
          ? '正文、角色、术语、导演偏好及前文会发往 ' +
            text +
            ' 进行识别、复核或翻译，结果写入台本。'
          : '',
        hosts.size ? '朗读稿和角色资料会发往 ' + [...hosts].join('、') + '。' : '',
        references.size ? '已绑定样音会随请求发往 ' + [...references].join('、') + '。' : '',
        '文字预估 ' +
          money(plan.chat) +
          '，配音预估 ' +
          money(plan.voice) +
          '。本批上限 ' +
          money(cap) +
          '。选声、样音、标注重试和复核可能另计。空标注重试一次，截断时最多重试三次。创建音色仍单独确认。',
        '预留超过上限会在发送前暂停。已发请求可能继续结算，实际费用以服务商账单为准。',
      ].join('')
    },
  }
}
