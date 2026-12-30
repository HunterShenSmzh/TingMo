import assert from 'node:assert/strict'
import test from 'node:test'
import { chapterOrder, listenQueue, moveChapter, queueTarget } from '../ui/player-queue.mjs'
import { retainedExceptions } from '../ui/player-scope.mjs'

test('queue order only contains completed chapters once and supports both step directions', () => {
  const order = chapterOrder([3, 2, 1, 2, 7, '4', null], [1, 2, 3, 4])
  assert.deepEqual(order, [3, 2, 1])
  assert.deepEqual(moveChapter(order, 1, 0), [2, 3, 1])
  assert.deepEqual(moveChapter(order, 1, 2), [3, 1, 2])
  assert.deepEqual(order, [3, 2, 1])
  assert.equal(queueTarget(order, 3, 1, [1, 3]), 1)
  assert.equal(queueTarget(order, 1, -1, [2, 3]), 2)
  assert.equal(queueTarget(order, 1, 1, [1, 2, 3]), null)
  assert.equal(queueTarget(order, 3, -1, [1, 2, 3]), null)
  assert.equal(queueTarget(order, 4, 1, [1, 2, 3, 4]), undefined)
})

test('book removal serializes concurrent edits and forgets only the specified queue and retired series', async () => {
  const writes = []
  const list = listenQueue({
    changed() {},
    call: async (method, params) => {
      assert.equal(method, 'workState')
      if (params.data) {
        writes.push(params.data.books)
        return { ok: true }
      }
      return { version: 1, books: { 1: [2, 3], 2: [4], 3: [1] } }
    },
  })
  await Promise.all([list.forgetBooks([1]), list.forgetBooks([3]), list.forgetBooks([5])])
  assert.deepEqual(writes, [{ 2: [4], 3: [1] }, { 2: [4] }])
  assert.deepEqual(list.order({ book: { id: 1 } }), [])
  assert.deepEqual(list.order({ book: { id: 2 } }), [4])
  const prefs = { unfilteredBooks: ['book:1', 'series:月', 'series:水', 'book:2'] }
  assert.deepEqual(retainedExceptions(prefs, [1], ['月']), ['series:水', 'book:2'])
})

test('per-book queues load once but recheck current ready chapters for every handoff', async () => {
  let loaded = 0,
    reads = 0
  const data = {
    book: { id: 2 },
    chapter: 3,
    chapters: [1, 2, 3].map((number) => ({ number })),
    cues: [{ current: 'recorded' }],
  }
  const list = listenQueue({
    changed() {},
    call: async (action, params) => {
      if (action === 'workState') {
        loaded++
        assert.equal(params.name, 'listenQueue')
        return { version: 1, books: { 1: [2, 3], 2: [3, 1, 2] } }
      }
      assert.equal(action, 'readyChapters')
      assert.equal(params.book, 2)
      reads++
      return { chapters: reads === 1 ? [1, 2, 3] : [2, 3] }
    },
  })
  await Promise.all([list.load(), list.load()])
  assert.equal(loaded, 1)
  assert.deepEqual(list.order({ ...data, book: { id: 1 } }), [2, 3])
  assert.deepEqual(list.order({ ...data, book: { id: 3 } }), [])
  assert.equal(await list.target(data, 1), 1)
  assert.equal(await list.target(data, 1), 2)
  data.cues[0].current = null
  assert.equal(await list.target(data, 1), undefined)
  assert.equal(reads, 2)
})

test('在书架查看其他书的队列不切换当前音频，关闭目录后不再打开过期弹窗', async () => {
  const current = { book: { id: 1 }, chapter: 2, cues: [{ current: 'v' }] }
  const inspected = { book: { id: 2 }, chapter: 1, chapters: [{ number: 1 }] }
  const requests = []
  let open = true
  const queue = listenQueue({
    book: () => current,
    changed: () => {},
    call: async (method, payload) => {
      requests.push([method, payload])
      if (method === 'workState') return { version: 1, books: { 1: [2, 3], 2: [1] } }
      if (method === 'readyChapters') {
        open = false
        return { chapters: [1] }
      }
      assert.fail('不应切换章节或写入队列')
    },
  })
  await queue.openFor(
    inspected,
    () => assert.fail('不应播放'),
    () => open,
  )
  assert.deepEqual(requests, [
    ['readyChapters', { book: 2 }],
    ['workState', { name: 'listenQueue' }],
  ])
  assert.deepEqual(queue.order(current), [2, 3])
  assert.deepEqual(queue.order(inspected), [1])
  assert.equal(queue.active(current), true)
})
