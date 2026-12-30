import assert from 'node:assert/strict'
import { test } from 'node:test'
import {
  readHistory,
  readingTime,
  readingIndex,
  progressPoint,
  progressOffset,
} from '../ui/reader-navigation.mjs'
import notes from '../shell/reader-notes.cjs'

test('全书进度按原文字数定位，字数取整后落在章末时跳过连续空章', () => {
  const rows = [0, 5, 0, 0, 90, 5, 0].map((chars, i) => ({ number: i + 1, chars }))
  const index = readingIndex(rows, rows.length)
  assert.equal(index.total, 100)
  assert.deepEqual(index.target(0), { chapter: 2, point: 0 })
  assert.deepEqual(index.target(4.49), { chapter: 2, point: 4 })
  assert.deepEqual(index.target(4.5), { chapter: 5, point: 0 })
  assert.deepEqual(index.target(50), { chapter: 5, point: 45 })
  assert.deepEqual(index.target(95), { chapter: 6, point: 0 })
  assert.deepEqual(index.target(100), { chapter: 7, point: 0 })
  for (let i = 0; i <= 100; i++) {
    const { chapter, point } = index.target(i)
    assert.equal(index.percent(chapter, point), i)
  }
  for (const p of [-1, Number.NaN, 100.01, Infinity]) assert.equal(index.target(p), undefined)
  for (const rows of [
    [],
    [{ number: 1, chars: 0 }],
    [{ number: 2, chars: 1 }],
    [{ number: 1, chars: -8 }],
  ])
    assert.equal(readingIndex(rows, 1), undefined)
})
test('带补充平面字的章节在 SQLite 字数和阅读原文偏移之间无损往返', () => {
  const body = '夜🌊𠮷风。'
  for (const [point, offset] of [0, 1, 3, 5, 6, 7].entries()) {
    assert.equal(progressOffset(body, point), offset)
    assert.equal(progressPoint(body, offset), point)
  }
  assert.equal(progressPoint(body, 4), 2)
  assert.equal(progressOffset(body, 100), body.length)
})

test('阅读跳转保留本书 30 次原文偏移，连续重复点和过期返回都不会丢掉历史', () => {
  const history = readHistory()
  const point = { book: { id: 7 }, chapter: 1, offset: 5 }
  history.remember(point)
  history.remember(point)
  const first = history.latest()
  history.remember({ ...point, offset: 11 })
  history.done(first)
  assert.equal(history.latest().offset, 11)
  history.done(history.latest())
  history.done(history.latest())
  assert.equal(history.latest(), undefined)
  for (let chapter = 1; chapter <= 31; chapter++) history.remember({ ...point, chapter })
  history.reset(7)
  for (let chapter = 31; chapter >= 2; chapter--) {
    assert.equal(history.latest().chapter, chapter)
    history.done(history.latest())
  }
  assert.equal(history.latest(), undefined)
  history.remember(point)
  history.reset(8)
  assert.equal(history.latest(), undefined)
})
test('阅读时间优先显示本书总时长，仅在旧版统计只提供七日数据时注明范围', () => {
  assert.equal(readingTime({ readMs: 7320000, days: [] }), '本书累计阅读 2 小时 2 分钟')
  assert.equal(readingTime({ readMs: 0, days: [{ read: 11300 }] }), '本书累计阅读 0 秒')
  assert.equal(readingTime({ days: [{ read: 39000 }, { read: 22600 }] }), '本书近七日阅读 1 分钟')
})

const sample = {
  book: { id: 7, title: '../海声' },
  chapters: [{ title: '初见' }, { title: '风起' }],
  bookmarks: [
    { chapter: 1, offset: 9, label: '🐳 浪花', note: '沿海\n第一站' },
    { chapter: 2, offset: 0, label: '波涛' },
  ],
}
test('单书 TXT 仅取书内书签，以 UTF-8 导出章名、原偏移、原文和多行备注', async () => {
  let written
  const action = await notes.saveReaderNotes(
    {},
    {
      showSaveDialog: async (_, opts) => {
        assert.equal(opts.defaultPath, '听墨书签.txt')
        return { filePath: '摘录.txt' }
      },
    },
    async (method, p) => {
      assert.equal(method, 'open')
      assert.deepEqual(p, { book: 7, mode: 'peek', readOnly: true })
      return sample
    },
    { book: 7, body: '未获授权的文本' },
    async (path, text, opts) => {
      written = { path, text, opts }
    },
  )
  assert.equal(action.count, 2)
  assert.equal(written.path, '摘录.txt')
  assert.deepEqual(written.opts, { encoding: 'utf8', flag: 'wx' })
  assert.match(written.text, /初见 · 第 10 字\r\n🐳 浪花\r\n笔记　沿海\r\n第一站/u)
  assert.match(written.text, /风起 · 第 1 字\r\n波涛/u)
  assert.ok(!written.text.includes('未获授权'))
})
test('取消保存、扩展名错误、重名及空书签不覆盖已有内容', async () => {
  let attempts = 0
  const run = (choice, data = sample) =>
    notes.saveReaderNotes(
      {},
      { showSaveDialog: async () => choice },
      async () => data,
      { book: 7 },
      async () => {
        attempts++
        throw Object.assign(new Error('test'), { code: 'EEXIST' })
      },
    )
  assert.equal(await run({ canceled: true }), null)
  await assert.rejects(run({ filePath: 'file.md' }), /txt/)
  await assert.rejects(run({ filePath: 'file.txt' }, { ...sample, bookmarks: [] }), /书签/)
  await assert.rejects(run({ filePath: 'file.txt' }), /已存在/)
  assert.equal(attempts, 1)
})
