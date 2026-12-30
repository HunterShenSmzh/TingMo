import test from 'node:test'
import assert from 'node:assert/strict'
import { searchTerm, matchedExcerpt } from '../ui/reader-find.mjs'
import { readingMetrics, progressOffset, progressPoint } from '../ui/reader-navigation.mjs'
import { progressLabels } from '../ui/reader-layout.mjs'

test('新目录直接使用 UTF-16 单位，不读取概览。代理对与三万章末尾均安全定位', async () => {
  const metrics = readingMetrics(() => assert.fail('不应读取数据库'))
  const chapters = Array.from({ length: 30000 }, (_, i) => ({
    number: i + 1,
    units: i === 0 ? 5 : 1,
  }))
  const section = { book: { id: 1, title: '长篇' }, chapter: 1, body: '一🌊二三', chapters }
  const index = await metrics(section)
  assert.equal(index.utf16, true)
  assert.equal(index.total, 30004)
  assert.deepEqual(index.target(100), { chapter: 30000, point: 1 })
  assert.equal(progressOffset(section.body, 2, index.utf16), 1)
  assert.equal(progressPoint(section.body, 3, index.utf16), 3)
  assert.equal(progressLabels(section, 3, '', '', '', index).at(-1), '5 字')
  const updated = await metrics({ ...section, chapters: [{ number: 1, units: 3 }] })
  assert.equal(updated.total, 3)
})

test('选文按原始 UTF-16 长度搜索，转义正则字符，搜索词过长不拆代理对', () => {
  assert.equal(searchTerm('  İ夜𠮷  '), 'İ夜𠮷')
  assert.equal(searchTerm('夜'.repeat(255) + '𠮷'), '夜'.repeat(255))
  assert.equal(searchTerm('夜'.repeat(254) + '𠮷'), '夜'.repeat(254) + '𠮷')
  assert.deepEqual(matchedExcerpt('aB[c]+(x).行末', 'b[C]+(x).'), ['a', 'B[c]+(x).', '行末'])
  assert.deepEqual(matchedExcerpt('一 二', '一\n二'), ['', '一 二', ''])
  assert.deepEqual(matchedExcerpt('ab', '.'), ['ab'])
  assert.deepEqual(matchedExcerpt('a$|b', 'a$|'), ['', 'a$|', 'b'])
})
test('页脚和定位面板共享按书计的只读字数，换书或新增章节后重查，失败可重试', async () => {
  const log = []
  const first = Promise.withResolvers()
  const metrics = readingMetrics(async (method, p) => {
    assert.equal(method, 'bookOverview')
    log.push(p.book)
    if (log.length === 1) return first.promise
    if (log.length === 3) throw Error('busy')
    const count = log.length === 2 ? 1 : 2
    return { chapters: Array.from({ length: count }, (_, i) => ({ number: i + 1, chars: 4 })) }
  })
  const section = { book: { id: 1 }, chapters: [{}] }
  const pending = metrics(section)
  assert.equal(metrics(section), pending)
  const next = { book: { id: 2 }, chapters: [{}] }
  assert.equal((await metrics(next)).total, 4)
  first.resolve({ chapters: [{ number: 1, chars: 16 }] })
  assert.equal((await pending).total, 16)
  assert.equal((await metrics(next)).total, 4)
  next.chapters.push({})
  assert.equal(await metrics(next), undefined)
  assert.equal((await metrics(next)).total, 8)
  assert.deepEqual(log, [1, 2, 2, 2])
})
