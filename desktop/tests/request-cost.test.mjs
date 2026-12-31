import assert from 'node:assert/strict'
import test from 'node:test'
import { setTimeout as wait } from 'node:timers/promises'
import { measure, held, settled } from '../shell/request-cost.cjs'
import { MossGate } from '../shell/services-moss-gate.cjs'
import { allowance, reconcileAllowance } from '../ui/request-cost.mjs'
import { chapterNumbers } from '../ui/batch-plan.mjs'
import { reviseOrder, remaining } from '../ui/production-order.mjs'

test('a reported charge replaces only the corresponding reservation across overlapping groups', async () => {
  const one = { cost: 120 },
    two = { cost: 60 }
  const result = await Promise.all([
    measure(async () => {
      held(one)
      await wait(4)
      settled(one, { cost: 17 })
      return { value: 3 }
    }),
    measure(async () => {
      held(two)
      settled(one, { cost: 5 })
      return { error: 'timeout' }
    }),
    measure(async () => {
      const third = { cost: 90 }
      held(third)
      settled(third, { cost: 0 })
      return { error: 'not sent' }
    }),
  ])
  assert.deepEqual(result, [
    { value: 3, costMicros: 17 },
    { error: 'timeout', costMicros: 60, outcomeUnknown: true },
    { error: 'not sent', costMicros: 0 },
  ])
})
test('a paused wave returns unsent estimates and retains outstanding costs when a paid request might have reached the vendor', async () => {
  const entry = { spent: 300 }
  const save = async () => {}
  const bill = allowance(
    null,
    async (m, n) => n,
    (delta) => reconcileAllowance(entry, delta, save),
  )
  bill.begin(150)
  assert.equal(await bill.send('speakGroup', { costMicros: 0, value: null }), null)
  await Promise.all([
    bill.send('speakCue', { costMicros: 6 }),
    bill.send('speakCue', { costMicros: 35 }),
  ])
  await bill.finish()
  assert.equal(entry.spent, 191)
  bill.begin(60)
  await assert.rejects(bill.send('services', { costMicros: 0, error: 'limit', status: 429 }), {
    httpStatus: 429,
  })
  await bill.finish()
  assert.equal(entry.spent, 131)
  bill.begin(80)
  await bill.send('services', { costMicros: 95 })
  await bill.finish()
  assert.equal(entry.spent, 146)
  bill.begin(10)
  await bill.finish()
  await bill.finish()
  assert.equal(entry.spent, 136)
  bill.begin(30)
  await assert.rejects(bill.send('services', Promise.reject(Error('interrupted'))))
  await bill.finish()
  assert.equal(entry.spent, 136)
  await assert.rejects(
    reconcileAllowance(entry, -30, async () => {
      throw Error('save')
    }),
  )
  assert.equal(entry.spent, 136)
})
test('one MOSS gate can drain two concurrent callers while preserving their independent charges', async () => {
  let now = 0
  const gate = new MossGate({
    clock: () => now,
    wait: async (n) => {
      now += n
    },
  })
  const send = (cost) =>
    measure(async () => {
      const receipt = { cost }
      await gate.run(
        'work',
        1,
        async () => wait(1),
        async () => held(receipt),
      )
      settled(receipt, { cost: cost - 1 })
      return { value: true }
    })
  assert.deepEqual(
    (await Promise.all([send(9), send(7)])).map((r) => r.costMicros),
    [8, 6],
  )
})
test('paused chapter edits preserve the completed prefix, budget and partial analysis without admitting extra chapters', () => {
  const task = {
    book: 1,
    first: 1,
    last: 8,
    chapter: 3,
    skipped: [2, 6],
    failed: { 1: 'retry' },
    analyzedLines: [2, 3],
    spent: 76,
  }
  assert.deepEqual(remaining(task), [3, 4, 5, 7, 8])
  const next = reviseOrder(task, [7, 4, 3, 8])
  assert.deepEqual(chapterNumbers(next), [1, 7, 4, 3, 8])
  assert.equal(next.chapter, 7)
  assert.deepEqual(next.chapterWork, { 3: [2, 3] })
  assert.deepEqual(next.failed, { 1: 'retry' })
  assert.equal(next.spent, 76)
  assert.equal(next.analyzedLines, undefined)
  assert.deepEqual(task.analyzedLines, [2, 3])
  for (const order of [[], [2], [1], [7, 7], [9]]) assert.throws(() => reviseOrder(task, order))
})
