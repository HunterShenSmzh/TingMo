import test from 'node:test'
import assert from 'node:assert/strict'
import { serviceFixture } from './services-fixture.mjs'
import { directionFields } from '../shell/services-directions.cjs'
import { reviewChanges, reviewEdits } from '../ui/services-review.mjs'
import { suggestedEdit } from '../ui/script-hints.mjs'
import { recheck } from '../ui/script-context.mjs'
import { reconcileActors } from '../ui/cast-library.mjs'
import { serviceText } from '../ui/services-prosody.mjs'

const context = { protect: true, directions: true, pronunciation: true, rhythm: true }
const cue = { id: 8, role: '对白', mood: '自然', text: '“单于，你回来了。”', pause: 0.3 }
const marked = {
  id: 8,
  role: '柳七',
  mood: '温柔',
  actor: { gender: '女', age: '成年', aliases: ['阿柳', '小舟', '他', '小柳'], voice: 'bad' },
  readings: [
    ['单于', 'chan2 yu2'],
    ['明天', 'ming2 tian1'],
    ['单于', 'chan2'],
  ],
  pauses: [
    [4, 300],
    [2, 300],
    [20, 200],
    [7, 800],
  ],
  pauseMs: 500,
  lineRate: 95,
  language: 'Chinese',
  speech: 'ignored',
  checked: true,
}
test('directions are input-bound, validated, editable and reach both speech protocols without allowing a voice assignment', async (t) => {
  const { api, requests } = await serviceFixture(t, () =>
    Response.json({ choices: [{ message: { content: JSON.stringify({ lines: [marked] }) } }] }),
  )
  const { revision } = await api.call({
    op: 'save',
    revision: 0,
    kind: 'chat',
    config: {
      protocol: 'openai',
      model: 'demo',
      auth: 'Bearer',
      url: 'https://example.invalid/v1/chat',
      price: 1,
      outputPrice: 1,
    },
  })
  const [row] = await api.call({ op: 'analyze', cues: [cue], context, revision })
  assert.match(JSON.stringify(requests[0].body), /readings/)
  assert.deepEqual(row.delivery, {
    text: cue.text,
    language: 'Chinese',
    pauses: [{ offset: 4, ms: 300 }],
    readings: [{ word: '单于', pinyin: 'chan2 yu2' }],
    lineRate: 95,
  })
  assert.equal(row.pause, 0.5)
  assert.equal(row.speech, undefined)
  const before = new Map([[cue.id, cue]])
  const changed = reviewChanges(before, [row], false)
  const edited = reviewEdits(before, [cue], changed, false)
  const { added, cues } = reconcileActors(
    { profiles: [{ book: 1, role: '先行', aliases: ['小舟'] }] },
    { book: { id: 1 } },
    edited,
  )
  assert.deepEqual(added[0].aliases, ['阿柳', '小柳'])
  assert.equal(added[0].gender, '女')
  assert.equal(added[0].voice, undefined)
  assert.equal(cues[0].actor, undefined)
  assert.match(serviceText('moss', cues[0].delivery).text, /chan2 yu2/)
  assert.match(serviceText('fish', cues[0].delivery).text, /phoneme_start/)
  const updated = { ...cue, delivery: { lineRate: 115 } }
  assert.throws(() => reviewEdits(before, [updated], changed, false), /台词已更改/)
})
test('manual marks and prior recordings survive a role-only update, while optional hints can be disabled independently', async () => {
  const row = { ...marked, ...directionFields(marked, cue, context) }
  assert.deepEqual(directionFields(marked, cue, { directions: false }), {})
  const without = directionFields(marked, cue, { ...context, pronunciation: false, rhythm: false })
  assert.deepEqual(without.delivery, { language: 'Chinese' })
  assert.equal(without.pause, undefined)
  const existing = { delivery: { text: cue.text, readings: [{ word: '单', pinyin: 'dan1' }] } }
  assert.deepEqual(suggestedEdit({ ...cue, ...existing }, row).delivery, existing.delivery)
  for (const protectedCue of [
    { checked: true },
    { speech: '手动' },
    { current: 'recorded' },
    { analysisText: '已净化' },
  ]) {
    const change = suggestedEdit({ ...cue, ...protectedCue }, row)
    assert.equal(change.delivery, undefined)
    assert.equal(change.pause, undefined)
  }
  const [reviewed] = await recheck({
    lines: [{ ...cue, text: '柳七，你回来啦？' }],
    results: [row],
    context,
    run: async () => [{ id: 8, role: '阿霞', mood: '疑问' }],
  })
  assert.equal(reviewed.role, '阿霞')
  assert.deepEqual(reviewed.delivery, row.delivery)
  assert.equal(suggestedEdit(cue, reviewed).actor, undefined)
})
