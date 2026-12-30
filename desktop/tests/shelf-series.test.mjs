import assert from 'node:assert/strict'
import test from 'node:test'
import {
  volumeTitle,
  discoverSeries,
  mergeVolumes,
  checkedChanges,
  foldShelf,
  latestVolume,
  sortShelf,
  moveSlot,
  moveVolume,
  appendToSeries,
  placeInSeries,
} from '../ui/shelf-order.mjs'

test('跨系列插入指定卷前，保留隐藏卷和原来的空号，过期或冲突的卷序拒绝修改', () => {
  const incoming = { id: 19, series: '河', volume: 2 }
  const library = [
    incoming,
    { id: 5, series: '海', volume: 0 },
    { id: 6, series: '海', volume: 1, hidden: true },
    { id: 7, series: '海', volume: 4 },
    { id: 8, series: '海', volume: 7 },
    { id: 9, series: '海', volume: 8, hidden: true },
  ]
  assert.deepEqual(placeInSeries(incoming, library, '海', 7), [
    { book: 19, series: '海', volume: 4 },
    { book: 7, volume: 7 },
    { book: 8, series: '海', volume: 9 },
  ])
  assert.deepEqual(placeInSeries(incoming, library, '海'), [{ book: 19, series: '海', volume: 9 }])
  assert.deepEqual(placeInSeries(incoming, library, ''), [{ book: 19, series: '', volume: 0 }])
  assert.throws(() => placeInSeries(incoming, library, '海', 6), /目标卷/)
  assert.throws(
    () => placeInSeries(incoming, [...library, { id: 10, series: '海', volume: 0 }], '海', 7),
    /重复/,
  )
  assert.equal(incoming.series, '河')
  assert.equal(library[3].volume, 4)
})

const two = {
  id: 1,
  title: '《岛》第二卷',
  series: '岛',
  volume: 2,
  visited: 10,
  listening: { updated: 3 },
}
const one = {
  id: 2,
  title: '岛 Vol.1',
  series: '岛',
  volume: 1,
  visited: 2,
  listening: { updated: 4 },
}
const solo = { id: 3, title: '轻雾', pinned: true }
const hidden = { id: 4, title: '终章', series: '岛', volume: 5, hidden: true }
const visible = [two, solo, one],
  library = [...visible, hidden]

test('多选包含系列时只追加新卷，保留隐藏卷及人工卷序，禁止误并其他系列', () => {
  assert.deepEqual(mergeVolumes(visible, library), {
    name: '岛',
    first: 6,
    books: [solo],
    append: 3,
  })
  assert.match(mergeVolumes([two, { ...solo, series: '云' }], library).error, /不同系列/)
  const loose = [
    { id: 8, title: '岛 第二卷' },
    { id: 9, title: '岛 第一卷' },
  ]
  assert.deepEqual(mergeVolumes(loose, library), {
    name: '岛 (2)',
    first: 1,
    books: [loose[1], loose[0]],
  })
  const same = [loose[0], { id: 10, title: '岛 第二卷' }]
  assert.equal(discoverSeries(same).length, 0)
  assert.deepEqual(mergeVolumes(same, library).books, same)
  const manual = [{ id: 9 }, { id: 5 }, { id: 7 }, { id: 2 }]
  assert.deepEqual(
    sortShelf(manual, 'manual', [7, 2]).map((v) => v.id),
    [7, 2, 5, 9],
  )
})

test('卷标题与手机端一样兼容全角、汉字、英文、分隔数字和卷零', () => {
  for (const [title, number] of [
    ['《岛》第二百〇六卷', 206],
    ['岛 第十一册', 11],
    ['岛 第两部', 2],
    ['岛 １卷', 1],
    ['岛 Vol. 2', 2],
    ['岛 Volume9', 9],
    ['岛-003：初夏', 3],
    ['岛_00', 0],
  ])
    assert.deepEqual(volumeTitle(title), { name: '岛', number })
  for (const value of ['2025', '001', '第十六卷', '海岛2025', '岛 2025 年', '岛 Vol.1234'])
    assert.equal(volumeTitle(value), null)
})
test('发现未入系列的卷，保留原卷序与隐藏卷，不改动原数组', () => {
  const books = [
    ...library,
    { id: 5, title: '岛 第一卷' },
    { id: 6, title: '城 3' },
    { id: 7, title: '城 2' },
    { id: 8, title: '水 2' },
    { id: 9, title: '水 1', hidden: true },
  ]
  const entries = discoverSeries(books)
  assert.deepEqual(
    entries.map((g) => [g.name, g.first, g.books.map((b) => b.id)]),
    [
      ['岛', 6, [5]],
      ['城', 2, [7, 6]],
    ],
  )
  assert.equal(two.volume, 2)
})
test('系列收拢后保留第一处位置，续读与续听分别选最近一卷', () => {
  const slots = foldShelf(visible, true)
  assert.equal(slots.length, 2)
  assert.deepEqual(slots[0].members, [one, two])
  assert.equal(latestVolume(slots[0].members, 'listen'), one)
  assert.equal(latestVolume(slots[0].members, 'read'), two)
  assert.equal(foldShelf(visible, false).length, 3)
})
test('拖动整套不改变卷顺序，手动位置优先于置顶和反向', () => {
  const slots = foldShelf(visible, true)
  const order = moveSlot(slots, slots[0], slots[1], true)
  assert.deepEqual(order, [3, 2, 1])
  assert.equal(moveSlot(slots, slots[1], slots[0], true), null)
  assert.deepEqual(sortShelf([...visible], 'manual', [2, 1, 3], true), [one, two, solo])
  assert.deepEqual(sortShelf([...visible], 'recent', [], true), [solo, one, two])
  assert.deepEqual(sortShelf([...visible], 'manual', [1, 2]), [two, one, solo])
})
test('调整卷序仅重排可见槽位，带原卷号用于识别并发编辑', () => {
  const other = { id: 9, title: '岛 第十卷', series: '岛', volume: 10 }
  const edits = moveVolume([...visible.filter((b) => b.series), other], other, one)
  assert.deepEqual(checkedChanges([...library, other], edits), [
    { book: 9, volume: 1, fromSeries: '岛', fromVolume: 10 },
    { book: 2, volume: 2, fromSeries: '岛', fromVolume: 1 },
    { book: 1, volume: 10, fromSeries: '岛', fromVolume: 2 },
  ])
  assert.throws(() => moveVolume([one, two, { ...other, volume: 1 }], two, one), /重复/)
  assert.deepEqual(moveVolume([one, two], one, one), [])
})
test('追加排到隐藏卷之后，脱离系列只修改归属与卷号', () => {
  assert.deepEqual(appendToSeries([solo], library, '岛'), [{ book: 3, series: '岛', volume: 6 }])
  assert.deepEqual(appendToSeries([two], library, ''), [{ book: 1, series: '', volume: 0 }])
  assert.throws(() => appendToSeries([solo], [{ ...one, volume: 1000000 }], '岛'), /超出/)
})
