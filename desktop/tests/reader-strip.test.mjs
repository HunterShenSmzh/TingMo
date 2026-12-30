import assert from 'node:assert/strict'
import test from 'node:test'
import { chapterStrip, visibleOffsets, spokenPosition } from '../ui/reader-strip.mjs'
import { paperBrightness } from '../ui/reader-presence.mjs'

test('the media clock follows a long spoken sentence without splitting surrogate pairs', () => {
  const body = '天边🌊归帆'
  const cue = { start: 1, end: body.length }
  assert.equal(spokenPosition(body, cue, 0, 4), 1)
  assert.equal(spokenPosition(body, cue, 2, 4), 2)
  assert.equal(spokenPosition(body, cue, 4, 4), body.length - 1)
  assert.equal(spokenPosition(body, cue, 2, NaN), null)
})
const center = { book: { id: 3 }, chapter: 60, chapters: Array(100), body: '本章', cues: [{}] }
const part = (chapter, length = 30) => ({ ...center, chapter, body: '潮'.repeat(length) })

test('continuous reading bounds either side by text length and chapter count', async () => {
  const short = await chapterStrip(center, true, part)
  assert.deepEqual(
    short.map((p) => p.chapter),
    Array.from({ length: 25 }, (_, i) => 48 + i),
  )
  const long = await chapterStrip(center, true, (n) => part(n, 5000))
  assert.deepEqual(
    long.map((p) => p.chapter),
    [58, 59, 60, 61, 62],
  )
  const mixed = await chapterStrip({ ...center, chapter: 2 }, true, (n) => part(n, 500))
  assert.deepEqual(
    mixed.map((p) => p.chapter),
    [1, 2, 3, 4, 5],
  )
  assert.ok(long.every((p) => p.chapters === center.chapters))
})

test('turning off continuous reading never opens an adjacent chapter', async () => {
  const parts = await chapterStrip(center, false, () => assert.fail())
  assert.deepEqual(parts, [center])
})

test('stale views, missing or wrong sections cannot form unsafe seams', async () => {
  const list = await chapterStrip(center, true, (n) =>
    n < 60 ? { ...part(n), book: { id: 2 } } : n === 61 ? part(n) : null,
  )
  assert.deepEqual(
    list.map((p) => p.chapter),
    [60, 61],
  )
  const closed = await chapterStrip(
    center,
    true,
    () => assert.fail(),
    () => false,
  )
  assert.deepEqual(closed, [center])
})

test('a viewport straddling two chapters preserves local source offsets', () => {
  const first = { chapter: 2, offset: 822 },
    last = { chapter: 3, offset: 43 }
  assert.deepEqual(visibleOffsets(2, 890, first, last), { start: 822, end: 890 })
  assert.deepEqual(visibleOffsets(3, 103, first, last), { start: 0, end: 43 })
  assert.deepEqual(visibleOffsets(2, 890, null, null), { start: 0, end: 890 })
  assert.equal(paperBrightness(83), 83)
  assert.equal(paperBrightness(-100), 10)
  assert.equal(paperBrightness(null), 100)
})
