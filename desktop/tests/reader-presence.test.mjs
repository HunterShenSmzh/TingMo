import assert from 'node:assert/strict'
import test from 'node:test'
import { awakeMinutes, readingTimeout } from '../ui/reader-presence.mjs'

function fixture() {
  const timers = [],
    calls = []
  const clock = readingTimeout(
    (value) => calls.push(value),
    (run, ms) => timers.push({ run, ms }) - 1,
    (id) => {
      timers[id].cancelled = true
    },
  )
  return { timers, calls, clock }
}

test('阅读常亮可一直保持，或在 1、3、5、10 分钟无操作后交由系统管理', () => {
  for (const value of ['1', '3', '5', '10']) {
    const { clock, calls, timers } = fixture()
    clock.configure(awakeMinutes(value))
    assert.deepEqual(calls, [true])
    assert.equal(timers[0].ms, Number(value) * 60000)
    timers[0].run()
    assert.deepEqual(calls, [true, false])
    clock.configure(awakeMinutes(value))
    assert.equal(timers.length, 1, '重复应用样式不重置无操作计时')
    clock.interact()
    assert.deepEqual(calls, [true, false, true])
    assert.equal(timers.length, 2)
  }
  for (const value of ['0', null, undefined, 5, '120']) assert.equal(awakeMinutes(value), 0)
})

test('正文交互、自动翻页和离开阅读页使旧计时失效，非阅读状态不会点亮屏幕', () => {
  const { clock, calls, timers } = fixture()
  clock.interact()
  assert.deepEqual(calls, [])
  clock.configure(1)
  clock.interact()
  assert.ok(timers[0].cancelled)
  timers[0].run()
  assert.equal(calls.at(-1), true)
  clock.configure(0)
  assert.ok(timers[1].cancelled)
  timers[1].run()
  assert.equal(calls.at(-1), true)
  assert.equal(timers.length, 2)
  clock.configure(3)
  assert.equal(timers[2].ms, 180000)
  clock.configure(null)
  assert.equal(calls.at(-1), false)
  clock.interact()
  assert.equal(calls.at(-1), false)
  assert.equal(timers.length, 3)
  clock.configure(0)
  timers[2].run()
  assert.equal(calls.at(-1), true)
})
