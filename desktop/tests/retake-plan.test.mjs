import test from 'node:test'
import assert from 'node:assert/strict'
import {
  compatibleTake,
  matchingTakes,
  selectTake,
  retakeChoices,
  retakeOne,
} from '../ui/retake-plan.mjs'
import { takeRoute, matchTakes } from '../shell/recording-route.cjs'
const speech = {
  voice: '在线 · 甲',
  profileId: 'a',
  routeScope: 'fixture',
  text: '回家',
  rate: 0,
  lineRate: 100,
  language: 'Chinese',
  pauseMs: 300,
}
const route = takeRoute(speech)
test('stable take input ignores usage identifiers and detects pronunciation, timing and voice changes', () => {
  const lines = [
    { batchId: 'new', serviceRevision: 2 },
    { text: '回家了' },
    { lineRate: 95 },
    { voice: '在线 · 乙' },
    { pauses: [{ ms: 200, offset: 1 }] },
  ]
  assert.deepEqual(
    matchTakes(lines.map((o) => ({ input: route.input, speech: { ...speech, ...o } }))),
    [true, false, false, false, false],
  )
  const cue = { route, current: 'a' }
  assert.ok(compatibleTake(cue, speech, speech))
  for (const change of [
    { direct: true },
    { language: 'English' },
    { routeScope: '' },
    { profileId: 'b' },
    { voice: '本机' },
  ])
    assert.equal(compatibleTake({ ...cue, route: { ...route, ...change } }, speech, speech), false)
  assert.equal(compatibleTake(cue, speech, {}), false)
})
test('whole phrase is optional, contiguous, selected once and never retries a rejected group as singles', async () => {
  const lines = ['他叫', '“阿晨”', '来。'].map((text, i) => ({
    speech: { ...speech, text },
    cue: {
      text,
      current: 'x' + i,
      role: '旁白',
      route,
      id: i + 1,
      chapter: 4,
      start: [0, 2, 6][i],
      end: [2, 6, 8][i],
    },
    policy: { merge: true },
    changed: i === 1,
  }))
  const choices = retakeChoices(lines)
  const visible = matchingTakes(choices, '阿晨', '旁白', 4, false)
  const joined = visible.find((c) => c.link)
  assert.equal(joined.lines.length, 3)
  const selected = new Map()
  selectTake(
    selected,
    visible.find((c) => c.changed),
    true,
  )
  selectTake(selected, joined, true)
  assert.equal(selected.size, 1)
  assert.equal(matchingTakes(choices, '', '', 4, true).length, 1)
  let calls = 0
  await assert.rejects(
    retakeOne(joined, {
      book: 3,
      getSpeech: (cue) => lines[cue.id - 1].speech,
      call: async (method, p) => {
        calls++
        assert.equal(method, 'speakGroup')
        assert.deepEqual(
          p.items.map((i) => i.speech.continuous),
          [true, true, false],
        )
        return null
      },
    }),
    /整句连读/,
  )
  assert.equal(calls, 1)
})
