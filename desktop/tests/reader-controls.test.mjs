import test from 'node:test'
import assert from 'node:assert/strict'
import { boundAction, controlPrefs, tapZone } from '../ui/reader-controls.mjs'

test('桌面默认点按选句，手机九宫格中央固定菜单，过滤越界偏好', () => {
  assert.deepEqual(controlPrefs(), {
    enabled: false,
    interval: 14,
    edge: 22,
    zones: [0, 2, 2, 0, 1, 2, 0, 2, 2],
    bindings: {},
  })
  const controls = controlPrefs({
    enabled: true,
    interval: 200,
    edge: 40,
    zones: [4, 0, -1, 30, 10, 8],
    bindings: { Escape: 1, KeyQ: 2, PageDown: 12, Tab: 8 },
  })
  assert.deepEqual(controls.zones, [4, 0, 2, 0, 1, 8, 0, 2, 2])
  assert.equal(controls.interval, 14)
  assert.equal(controls.edge, 40)
  assert.deepEqual(controls.bindings, { KeyQ: 2 })
  assert.equal(controlPrefs({ select: false }).select, false)
  assert.equal(controlPrefs({ select: 'false' }).select, undefined)
})
test('阅读器相对坐标正确映射全部区域，视口外不触发', () => {
  const bounds = { left: 15, top: 100, width: 300, height: 600 }
  for (let i = 0; i < 9; i++)
    assert.equal(tapZone({ x: 65 + (i % 3) * 100, y: 200 + Math.floor(i / 3) * 200 }, bounds), i)
  assert.equal(tapZone({ x: 315, y: 500 }, bounds), null)
  assert.equal(tapZone({ x: 20, y: 50 }, bounds), null)
})
test('可按方向、空格和翻页器按键翻页，保留输入、系统组合键与既有事件', () => {
  const prefs = controlPrefs({ bindings: { KeyW: 0, Space: 9, PageUp: 10 } })
  assert.equal(boundAction({ code: 'KeyW' }, prefs), 0)
  assert.equal(boundAction({ code: 'Space' }, prefs), 9)
  assert.equal(boundAction({ code: 'PageUp' }, prefs), 10)
  for (const flags of [
    { shiftKey: true },
    { ctrlKey: true },
    { metaKey: true },
    { altKey: true },
    { defaultPrevented: true },
    { isComposing: true },
    { target: { closest: () => true } },
  ])
    assert.equal(boundAction({ code: 'KeyW', ...flags }, prefs), null)
  assert.equal(boundAction({ code: 'ArrowLeft' }, prefs), null)
})
