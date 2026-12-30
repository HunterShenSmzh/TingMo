import assert from 'node:assert/strict'
import test from 'node:test'
import { automaticScope, extraReason, skipExtras, unfilteredBooks } from '../ui/player-scope.mjs'

const chapters = Object.freeze([
  { number: 1, title: '扉页', extraReason: '封面与扉页' },
  { number: 2, title: '第一章', extraReason: '' },
  { number: 3, title: '书讯', extraReason: '版权与出版信息' },
  { number: 4, title: '广告', extraReason: '' },
  { number: 5, title: '后记' },
])
const book = { id: 7, title: '夜行', series: '' }
const data = { book, chapters }

test('automatic playback and whole-book jobs keep original numbers and manual access', () => {
  const automatic = automaticScope(data, {})
  assert.deepEqual(
    automatic.map((c) => c.number),
    [2, 4, 5],
  )
  assert.equal(automatic.find((c) => c.number > 2).number, 4)
  assert.equal(automatic[0], chapters[1])
  assert.equal(extraReason(chapters[2]), '版权与出版信息')
  assert.equal(chapters[0].number, 1)
  assert.equal(chapters.length, 5)
  assert.deepEqual(automaticScope({ book, chapters: [chapters[0]] }, {}), [])
})

test('exceptions persist by standalone book or by series, without changing other scopes', () => {
  const original = { unfilteredBooks: [] }
  const a = { ...book, series: '7' }
  const b = { ...a, id: 8 }
  const prefs = { unfilteredBooks: unfilteredBooks(book, original, false) }
  assert.equal(skipExtras(book, prefs), false)
  assert.equal(skipExtras({ ...book, id: 8 }, prefs), true)
  assert.equal(skipExtras(a, prefs), true)
  assert.deepEqual(automaticScope(data, prefs), chapters)
  prefs.unfilteredBooks = unfilteredBooks(a, prefs, false)
  assert.equal(skipExtras(b, JSON.parse(JSON.stringify(prefs))), false)
  assert.equal(skipExtras({ ...b, series: '别卷' }, prefs), true)
  assert.deepEqual(unfilteredBooks(b, prefs, false), prefs.unfilteredBooks)
  prefs.unfilteredBooks = unfilteredBooks(b, prefs, true)
  assert.equal(skipExtras(a, prefs), true)
  assert.equal(skipExtras(book, prefs), false)
  assert.deepEqual(original.unfilteredBooks, [])
})

test('no classification means no exclusion even for a suspicious title', () => {
  const unknown = [
    { number: 1, title: '封面' },
    { number: 2, title: '目录', extraReason: null },
  ]
  assert.deepEqual(automaticScope({ book, chapters: unknown }, { unfilteredBooks: null }), unknown)
})
