import { stamp } from './pcm.mjs'
import { continuationMode } from './player-route.mjs'
import { automaticScope, skipExtras } from './player-scope.mjs'

const message = (text, detail = text) => ({ text, detail })

// Timer counts include the current chapter. Manual queues skip removed audio
// and do not cross into another volume, matching queueTarget().
export function nextChapters(data, prefs, { order, preview, intent, chapters, plan = prefs }) {
  if (preview) return message('试听结束后停止')
  if (intent === 'cache') return message('播完已缓存片段停止')
  if (!continuationMode({ intent, preview, continuous: plan.continuous, chapters }))
    return message('播完本章停止')
  const index = order?.indexOf(data.chapter) ?? -1
  if (index >= 0) {
    if (index === order.length - 1) return message('队列末章')
    return { queued: true, numbers: order.slice(index + 1) }
  }
  const numbers = automaticScope(data, prefs)
    .filter((ch) => ch.number > data.chapter)
    .map((ch) => ch.number)
  if (!numbers.length)
    return message(
      data.book.series && plan.seriesContinuous ? '本卷末章 · 按卷序查找下卷' : '最后一章',
    )
  return { queued: false, numbers }
}

function length(rows, speed) {
  if (rows.some((row) => row.unknown || !row.durationMs)) return '时长待补'
  const ms = rows.reduce((sum, row) => sum + row.durationMs, 0)
  return '约 ' + stamp(Math.ceil(ms / 1000 / (Number(speed) || 1)))
}

export function nextStatus(data, plan, overview, { speed, chapters, making, automatic }) {
  const ready = []
  for (const n of plan.numbers) {
    const row = overview[n - 1]
    if (row?.number !== n) {
      if (plan.queued) continue
      if (ready.length) break
      return message('暂无缓存信息')
    }
    if (!row.total || row.recorded !== row.total) {
      if (plan.queued) continue
      if (ready.length) break
      const status = making?.(n)
        ? '制作中'
        : row.recorded
          ? '已录 ' + row.recorded + ' / ' + row.total + ' 句'
          : '未缓存'
      return message(
        '下一章 · ' + status + (automatic ? ' · 自动合成已开' : ''),
        data.chapters[n - 1].title + ' · ' + status,
      )
    }
    ready.push(row)
    if (chapters && ready.length >= chapters - 1) break
  }
  if (!ready.length) return message(plan.queued ? '队列末章' : '暂无缓存信息')
  const first = ready[0]
  const name = plan.queued ? '队列接播第 ' + first.number + ' 章' : '下一章'
  const next = name + ' · 已缓存 · ' + length([first], speed)
  const extra =
    ready.length > 1 ? '后续已缓存 ' + ready.length + ' 章 · ' + length(ready, speed) : ''
  const title = data.chapters[first.number - 1].title
  return { text: next, extra, detail: title + ' · 按基础倍速估算，不含额外停顿和静音跳过。' }
}

// Only the visible full player asks for a local, read-only overview. Reuse the
// same query while speed and queue controls change; ignore obsolete replies.
export function playbackOutlook(call, publish, now = Date.now) {
  let source,
    snapshot,
    checked = 0,
    last,
    order,
    busy,
    token = 0
  function clear() {
    source = snapshot = last = order = undefined
    token++
  }
  function update(data, prefs, options) {
    if (data !== source) {
      clear()
      source = data
    }
    const { chapters, preview, intent, automatic, producing } = options
    const key = [
      (options.plan ?? prefs).continuous,
      (options.plan ?? prefs).seriesContinuous,
      skipExtras(data.book, prefs),
      prefs.speed,
      chapters,
      preview,
      intent,
      automatic,
      producing,
    ].join('/')
    const expired = snapshot && now() - checked >= 30000
    if (key === last && order === options.order && !expired) return
    const id = ++token
    if (expired || (last && producing !== busy)) snapshot = null
    busy = producing
    last = key
    order = options.order
    const plan = nextChapters(data, prefs, options)
    if (!plan.numbers) return publish(plan)
    if (!snapshot) {
      publish(message('正在检查本机录音…'))
      checked = now()
      snapshot = call('bookOverview', { book: data.book.id })
    }
    return snapshot
      .then(({ chapters: rows }) => {
        if (token === id) publish(nextStatus(data, plan, rows, { ...options, speed: prefs.speed }))
      })
      .catch(() => {
        if (token === id) publish(message('缓存信息暂不可用'))
      })
  }
  return { clear, update }
}
