import { test } from 'node:test'
import assert from 'node:assert/strict'
import {
  bookChanges,
  selectVisible,
  selectRange,
  orderVolumes,
  shelfColumns,
} from '../ui/shelf-actions.mjs'

const books = [
  {
    id: 1,
    title: '群岛10',
    group: '小说',
    series: '远航',
    volume: 7,
    pinned: false,
    hidden: false,
  },
  { id: 2, title: '群岛2', group: '书单', series: '远航', volume: 8, pinned: true, hidden: false },
  { id: 3, title: '群岛3', group: '书单', series: '远航', volume: 9, pinned: false, hidden: true },
]
const visible = books.slice(0, 2)

test('全选与取消只作用于当前筛选的已入库书籍', () => {
  const ids = new Set([3])
  const page = [...visible, { title: '样书' }]
  selectVisible(ids, page)
  assert.deepEqual([...ids], [3, 1, 2])
  selectVisible(ids, page, true)
  assert.deepEqual([...ids], [3, 1, 2])
  selectVisible(ids, page)
  assert.deepEqual([...ids], [3])
})
test('按书架顺序双向连选，筛选后失效的锚点不会误选', () => {
  const ids = new Set()
  assert.equal(selectRange(ids, books, 3, 1), true)
  assert.deepEqual([...ids], [1, 2, 3])
  ids.clear()
  assert.equal(selectRange(ids, visible, 3, 1), false)
  assert.equal(selectRange(ids, visible, 1, 2), true)
  assert.deepEqual([...ids], [1, 2])
})
test('置顶、取消置顶、隐藏与恢复不改动其他资料且跳过未变化行', () => {
  assert.deepEqual(bookChanges(visible, books, { pinned: '1' }), [{ book: 1, pinned: true }])
  assert.deepEqual(bookChanges(visible, books, { pinned: '0' }), [{ book: 2, pinned: false }])
  assert.deepEqual(bookChanges(visible, books, { hidden: '1' }), [
    { book: 1, hidden: true },
    { book: 2, hidden: true },
  ])
  assert.deepEqual(bookChanges(books, books, { hidden: '0' }), [{ book: 3, hidden: false }])
})
test('批量编辑空值保持原样，显式移出分组或系列才清空', () => {
  assert.deepEqual(
    bookChanges(visible, books, {
      pinned: 'keep',
      hidden: 'keep',
      group: '',
      series: '',
      volume: '',
    }),
    [],
  )
  assert.deepEqual(bookChanges(visible, books, { group: ' 小说 ' }), [{ book: 2, group: '小说' }])
  assert.deepEqual(bookChanges(visible, books, { group: '', clear: 'group' }), [
    { book: 1, group: '' },
    { book: 2, group: '' },
  ])
  assert.deepEqual(bookChanges(visible, books, { series: '', clear: 'series' }), [
    { book: 1, series: '', volume: 0 },
    { book: 2, series: '', volume: 0 },
  ])
})
test('按书名自然排序或反转后连续编号，不修改原书架', () => {
  const ordered = orderVolumes(visible, 'name')
  assert.deepEqual(ordered, orderVolumes(visible, 'reverse'))
  assert.deepEqual(bookChanges(ordered, books, { series: '归途', volume: '10' }), [
    { book: 2, series: '归途', volume: 10 },
    { book: 1, series: '归途', volume: 11 },
  ])
  assert.equal(visible[0].id, 1)
  assert.deepEqual(bookChanges(visible, books, { series: '远航', volume: '7' }), [])
})
test('提交前校验卷号范围与已隐藏书籍冲突，既有重号不阻止无关编辑', () => {
  assert.throws(() => bookChanges(visible, books, { series: '远航', volume: '8' }), /群岛3/)
  assert.throws(() => bookChanges(visible, books, { series: '长夜', volume: '1000000' }), /范围/)
  assert.throws(() => bookChanges(visible, books, { series: '', volume: '3' }), /系列名称/)
  assert.throws(() => bookChanges([books[0]], books, { title: ' ' }), /书名/)
  const imported = [...books, { ...books[0], id: 4 }]
  assert.deepEqual(
    bookChanges([books[0]], imported, { series: '远航', volume: '7', author: '匿名' }),
    [{ book: 1, series: '远航', volume: 7, author: '匿名' }],
  )
})
test('列数可保存为数字或字符串，非法设置退回自动布局', () => {
  assert.equal(shelfColumns(2), '2')
  assert.equal(shelfColumns(3), '3')
  assert.equal(shelfColumns(4), '4')
  assert.equal(shelfColumns('10'), '10')
  for (const value of [null, 'auto', 1, 11, '4fr', 5.5]) assert.equal(shelfColumns(value), 'auto')
})
