import assert from 'node:assert/strict'
import test from 'node:test'
import { speechFraction, textAt, transcriptBlocks } from '../ui/player-transcript.mjs'

test('only contiguous fragments of one source sentence with the same speaker and mood group together', () => {
  const cue = { role: '旁白', mood: '平静', pause: 0.3 }
  const a = { ...cue, id: 1, start: 0, text: '海上的' }
  const b = { ...cue, id: 2, start: 3, text: '“第一艘船”' }
  const c = { ...cue, id: 3, start: 9, text: '准备出发。' }
  const d = { ...cue, id: 4, start: 14, text: '请登船。' }
  assert.deepEqual(transcriptBlocks([]), [])
  assert.deepEqual(transcriptBlocks([a, b, c, d]), [
    { first: 0, end: 3 },
    { first: 3, end: 4 },
  ])
  for (const change of [
    { start: 4 },
    { id: 4 },
    { role: '船长' },
    { mood: '紧张' },
    { silent: true },
  ])
    assert.equal(transcriptBlocks([a, { ...b, ...change }]).length, 2)
  for (const change of [
    { pause: 0.5 },
    { silent: true },
    { speech: '海面上，' },
    { text: '海？』' },
  ])
    assert.equal(transcriptBlocks([{ ...a, ...change }, b]).length, 2)
})

test('estimated playhead excludes measured quiet edges and tracks full duration for silent clips', () => {
  const audio = { length: 2.5, head: 500, tail: 1000 }
  assert.equal(speechFraction(audio, 0.2), 0)
  assert.equal(speechFraction(audio, 0.75), 0.25)
  assert.equal(speechFraction(audio, 1.8), 1)
  assert.equal(speechFraction({ length: 2, head: 1000, tail: 1000 }, 1), 0.5)
  assert.equal(speechFraction(null, 2), 0)
  assert.equal(speechFraction(audio, NaN), 0)
})

test('measuring the current rendered line does not split UTF-16 surrogate pairs', () => {
  const words = '风🌊船'
  assert.equal(words.slice(...textAt(words, 0)), '风')
  assert.equal(words.slice(...textAt(words, 0.25)), '🌊')
  assert.equal(words.slice(...textAt(words, 0.5)), '🌊')
  assert.equal(words.slice(...textAt(words, 1)), '船')
  assert.deepEqual(textAt('', 0), [0, 0])
})
