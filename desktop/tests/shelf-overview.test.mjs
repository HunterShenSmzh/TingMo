import { test } from 'node:test'
import assert from 'node:assert/strict'
import { overviewFilter, listeningPoint, chapterAudio } from '../ui/shelf-overview.mjs'

const chapters = [
  { number: 1, title: '潮声', recorded: 0, total: 0 },
  { number: 2, title: '风声', recorded: 6, total: 6 },
  { number: 3, title: '潮声', recorded: 2, total: 5 },
]
test('详情查找不合并重名章节，仅提供有效录音齐全的整章播放入口', () => {
  assert.deepEqual(overviewFilter(chapters, '潮声', 'all'), [chapters[0], chapters[2]])
  assert.deepEqual(overviewFilter(chapters, ' 2 ', 'ready'), [chapters[1]])
  assert.deepEqual(overviewFilter(chapters, '', 'script'), chapters.slice(1))
  assert.deepEqual(overviewFilter(chapters, '', 'pending'), [chapters[0], chapters[2]])
  assert.deepEqual(overviewFilter(chapters, '', 'ready'), [chapters[1]])
})
test('从阅读处听优先当前句，句间空白定位下一句，末尾仍可听最后一句', () => {
  const cues = [
    { id: 1, start: 0, end: 5, current: 'v' },
    { id: 2, start: 7, end: 9 },
  ]
  assert.deepEqual(listeningPoint(cues, 3), { id: 1, ms: 0, offset: 0, version: 'v' })
  for (const offset of [5, 6, 7, 9])
    assert.deepEqual(listeningPoint(cues, offset), { id: 2, ms: 0, offset: 7, version: null })
  assert.equal(listeningPoint([], 0), undefined)
})
test('时长区分无录音、时长未知和部分可计时的章节', () => {
  assert.equal(chapterAudio({ durationMs: 0, unknown: 0 }), '')
  assert.equal(chapterAudio({ durationMs: 0, unknown: 3 }), '时长待补')
  assert.equal(chapterAudio({ durationMs: 5000, unknown: 1 }), '已知 00:05')
  assert.equal(chapterAudio({ durationMs: 3662120, unknown: 0 }), '1:01:02')
})
