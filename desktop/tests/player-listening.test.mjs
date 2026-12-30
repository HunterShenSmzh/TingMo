import test from 'node:test'
import assert from 'node:assert/strict'
import { awaitRecording, inProduction, pagePlan } from '../ui/player-listening.mjs'

const data = {
  book: { id: 3 },
  chapter: 4,
  offset: 3,
  cues: [
    { id: 1, start: 0, end: 6, current: 'first' },
    { id: 2, start: 9, end: 14, current: 'second' },
    { id: 3, start: 14, end: 19, current: null, pendingVersion: 'beforeEdit' },
    { id: 4, start: 22, end: 30, current: 'last' },
  ],
}

test('page listening starts at the full sentence, ignores the gap and identifies contiguous cached audio', () => {
  assert.deepEqual(pagePlan(data), {
    index: 0,
    first: 1,
    available: 3,
    missing: 1,
    contiguous: 2,
    next: 0,
  })
  assert.equal(pagePlan(data, 6).first, 2)
  assert.equal(pagePlan(data, 8).first, 2)
  assert.deepEqual(pagePlan(data, 14), {
    index: 2,
    first: 3,
    available: 1,
    missing: 1,
    contiguous: 0,
    next: 3,
  })
  assert.equal(pagePlan(data, 500).first, 4)
  assert.throws(() => pagePlan({ cues: [] }), /没有/)
})

test('follow mode only waits for a running audio task covering the requested book, chapter and line', () => {
  const task = { book: 3, chapter: 4, trial: true, startCue: 2, endCue: 3 }
  assert.ok(inProduction(task, true, data, 2))
  assert.ok(inProduction({ ...task, trial: false }, true, data, 1))
  for (const other of [
    { chapter: 3 },
    { book: 2 },
    { scriptOnly: true },
    { recast: { role: '旁白' } },
  ])
    assert.equal(inProduction({ ...task, ...other }, true, data, 2), false)
  for (const id of [1, 4]) assert.equal(inProduction(task, true, data, id), false)
  assert.equal(inProduction(task, false, data, 2), false)
})

test('a later completed line cannot release the player waiting for an earlier cue', async () => {
  const cue = { current: null }
  let ticks = 0,
    reads = 0
  const result = await awaitRecording({
    cue,
    making: () => true,
    stopped: () => false,
    wait: async () => {
      if (++ticks === 3) cue.current = 'now'
    },
    read: async () => {
      reads++
      return { current: cue.current }
    },
  })
  assert.equal(ticks, 3)
  assert.equal(reads, 1)
  assert.equal(result.current, 'now')
})

test('stopping while waiting prevents playback, and a pending revision is never mistaken for its take', async () => {
  let stopped = false
  const base = {
    cue: data.cues[2],
    stopped: () => stopped,
    making: () => true,
    read: async () => {
      throw Error('unexpected read')
    },
  }
  assert.equal(
    await awaitRecording({
      ...base,
      wait: async () => {
        stopped = true
      },
    }),
    null,
  )
  stopped = false
  await assert.rejects(
    awaitRecording({ ...base, making: () => false, read: async () => ({ current: 'beforeEdit' }) }),
    /未完成/,
  )
  const ready = await awaitRecording({
    ...base,
    making: () => false,
    read: async () => ({ current: 'revised' }),
  })
  assert.equal(ready.current, 'revised')
})

test('关闭跟随并跨章浏览时只低频复查指定句，及时接播新录音', async () => {
  let ticks = 0,
    reads = 0
  const take = await awaitRecording({
    cue: { current: null, pendingVersion: 'old' },
    stopped: () => false,
    making: () => true,
    detached: () => ticks >= 6,
    read: async () => {
      reads++
      return { current: reads === 1 ? 'old' : 'new' }
    },
    wait: async () => {
      ticks++
      assert.ok(ticks < 30)
    },
  })
  assert.equal(take.current, 'new')
  assert.equal(reads, 2)
  assert.ok(ticks >= 18)
})

test('等待中的停止和最后一条写入不会被慢查询覆盖', async () => {
  const base = {
    cue: { current: null },
    detached: () => true,
    wait: async () => {},
  }
  let making = true,
    reads = 0
  const result = await awaitRecording({
    ...base,
    stopped: () => false,
    making: () => making,
    read: async () => {
      if (++reads === 1) {
        making = false
        return null
      }
      return { current: 'final' }
    },
  })
  assert.equal(reads, 2)
  assert.equal(result.current, 'final')
  let stopped = false
  assert.equal(
    await awaitRecording({
      ...base,
      stopped: () => stopped,
      making: () => true,
      read: async () => {
        stopped = true
        return { current: 'late' }
      },
    }),
    null,
  )
})
