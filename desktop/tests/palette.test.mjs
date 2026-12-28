import test from 'node:test'
import assert from 'node:assert/strict'
import { palette, styleOf, themes } from '../ui/palette.mjs'

test('cover palette ignores white, black and transparent pixels', () => {
  const colors = palette([
    255, 255, 255, 255, 0, 0, 0, 255, 5, 250, 35, 0, 200, 0, 0, 255, 255, 40, 40, 255, 20, 20, 255,
    255,
  ])
  assert.equal(colors.hue, 0)
  assert.equal(colors.secondary, 240)
  assert.ok(palette([48, 48, 48, 255]).muted)
})
test('all demo scenes have stable indices and book titles map consistently', () => {
  themes.forEach((t, i) => assert.equal(styleOf(t), i))
  const title = '星海𠀀'
  assert.equal(styleOf({ title, id: 100 }), styleOf({ title, id: 3 }))
  assert.ok(styleOf({ title }) >= 0 && styleOf({ title }) < themes.length)
})
