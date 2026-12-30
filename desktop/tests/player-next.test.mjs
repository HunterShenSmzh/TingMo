import assert from 'node:assert/strict'
import test from 'node:test'
import { nextChapters, nextStatus, playbackOutlook } from '../ui/player-next.mjs'

const data = {
  book: { id: 7, series: '潮声' },
  chapter: 1,
  chapters: [1, 2, 3, 4, 5, 6].map((number) => ({
    number,
    title: '章 ' + number,
    extraReason: number === 2 ? '公告' : '',
  })),
}
const rows = data.chapters.map(({ number }) => ({
  number,
  total: 3,
  recorded: number === 5 ? 1 : 3,
  durationMs: number * 10000,
  unknown: 0,
}))
const prefs = { continuous: true, speed: 2 }
const status = (from, options = {}, source = rows) => {
  const section = { ...data, chapter: from }
  const plan = nextChapters(section, prefs, options)
  return plan.text ? plan : nextStatus(section, plan, source, { ...options, speed: prefs.speed })
}

test('下一章时长和连续缓存总时长按基础倍速折算，自动章节跳过公告但不跨缺口', () => {
  const info = status(1)
  assert.equal(info.text, '下一章 · 已缓存 · 约 00:15')
  assert.equal(info.extra, '后续已缓存 2 章 · 约 00:35')
  assert.match(info.detail, /章 3/)
  assert.match(status(4).text, /已录 1 \/ 3 句/)
  assert.match(status(4, { making: (n) => n === 5 }).text, /制作中/)
  assert.match(status(4, { automatic: true }).text, /自动合成已开/)
  assert.equal(status(6).text, '最后一章')
  const incomplete = rows.map((r) => (r.number === 3 ? { ...r, unknown: 1 } : r))
  assert.match(status(1, {}, incomplete).text, /时长待补/)
  assert.match(status(1, {}, incomplete).extra, /时长待补/)
})

test('自选队列跳过已失效音频，章数定时包含当前章，手动选定的公告仍可播', () => {
  const order = [1, 5, 2, 4, 3]
  assert.equal(status(1, { order }).text, '队列接播第 2 章 · 已缓存 · 约 00:10')
  assert.equal(status(1, { order }).extra, '后续已缓存 3 章 · 约 00:45')
  assert.equal(status(1, { order, chapters: 2 }).extra, '')
  assert.equal(status(1, { order, chapters: 1 }).text, '播完本章停止')
  assert.equal(status(3, { order }).text, '队列末章')
  assert.equal(status(1, { order: [1, 5] }).text, '队列末章')
  assert.equal(status(1, { intent: 'cache' }).text, '播完已缓存片段停止')
  assert.equal(status(1, { intent: 'follow' }).text, '下一章 · 已缓存 · 约 00:15')
  assert.equal(status(1, { intent: 'follow', preview: true }).text, '试听结束后停止')
  assert.equal(status(1, { intent: 'follow', chapters: 1 }).text, '播完本章停止')
  assert.equal(status(1, { intent: 'follow', order: [1] }).text, '队列末章')
  assert.equal(status(1, { preview: true }).text, '试听结束后停止')
  assert.equal(status(1, { chapters: 3, plan: { continuous: false } }).text, '播完本章停止')
  assert.match(status(6, { plan: { continuous: true, seriesContinuous: true } }).text, /下卷/)
})

test('不连播、本卷末尾或队尾无需查询。显示状态仅按需读本书概览，不打开书籍、调服务或写入', async () => {
  const calls = [],
    shown = []
  let now = 0
  const ui = playbackOutlook(
    async (method, options) => {
      calls.push([method, options])
      return { chapters: rows }
    },
    (value) => shown.push(value),
    () => now,
  )
  await ui.update(data, { continuous: false }, {})
  assert.equal(shown.at(-1).text, '播完本章停止')
  await ui.update({ ...data, chapter: 6 }, { ...prefs, seriesContinuous: true }, {})
  assert.match(shown.at(-1).text, /查找下卷/)
  await ui.update(data, prefs, { order: [3, 1] })
  assert.equal(calls.length, 0)
  await ui.update(data, prefs, {})
  await ui.update(data, prefs, {})
  await ui.update(data, { ...prefs, speed: 1 }, {})
  assert.equal(shown.at(-1).text, '下一章 · 已缓存 · 约 00:30')
  assert.deepEqual(calls, [['bookOverview', { book: 7 }]])
  now += 30001
  await ui.update(data, prefs, {})
  assert.equal(calls.length, 2)
})

test('切换章节、关闭播放器、查询失败均不会显示陈旧或虚构的录音数据', async () => {
  let held = Promise.withResolvers()
  const shown = []
  const ui = playbackOutlook(
    () => held.promise,
    (value) => shown.push(value),
  )
  const old = ui.update(data, prefs, {})
  ui.update({ ...data, chapter: 6 }, prefs, {})
  held.resolve({ chapters: rows })
  await old
  assert.equal(shown.at(-1).text, '最后一章')
  held = Promise.withResolvers()
  const wait = ui.update(data, prefs, {})
  ui.clear()
  const count = shown.length
  held.resolve({ chapters: rows })
  await wait
  assert.equal(shown.length, count)
  held = Promise.withResolvers()
  const fail = ui.update(data, prefs, {})
  held.reject(Error('failed'))
  await fail
  assert.equal(shown.at(-1).text, '缓存信息暂不可用')
})
