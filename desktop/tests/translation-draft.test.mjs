import test from 'node:test'
import assert from 'node:assert/strict'
import { quoteBatch, translateChapter, enqueue, kindName } from '../ui/batch-plan.mjs'
import {
  draftOf,
  draftStatus,
  speechLabel,
  manualDelivery,
  protectedSpeech,
  translatedEdit,
  translationPlan,
  checkLanguages,
} from '../ui/translation-draft.mjs'
import { prepareForListening, scriptOptions } from '../ui/continuous-script.mjs'
import { reviewChanges } from '../ui/services-review.mjs'

const language = (narrator, dialogue = '') => ({ narrator, dialogue })
const original = (id = 1) => ({
  id,
  text: '风。',
  role: '旁白',
  mood: '自然',
  checked: false,
  speech: '',
  pause: 0.3,
  delivery: { language: 'Chinese', lineRate: 95, text: '风。', pauses: [{ offset: 1, ms: 100 }] },
})
const auto = (id = 1) => {
  const first = original(id)
  const { speech, delivery } = translatedEdit(first, 'English', 'Wind.')
  return { ...first, speech, delivery }
}
const page = (...cues) => ({ book: { id: 1 }, chapter: 3, cues })

const english = language('English', 'English')
function signedCue(id = 1) {
  const line = { ...original(id), translationKey: 'a'.repeat(64), translationText: '海风。' }
  const { speech, delivery } = translatedEdit(line, 'English', 'Sea breeze.')
  return { ...line, speech, delivery }
}

test('same-language translation follows the effective source and speaker, without invalidating protected lines', () => {
  const updated = { ...signedCue(2), role: '水手' }
  const changed = {
    ...signedCue(3),
    translationKey: 'b'.repeat(64),
    translationText: '清风。',
    voiceText: '风。',
    analysisText: '海风。',
  }
  const manual = {
    ...updated,
    id: 6,
    speech: 'My text.',
    delivery: manualDelivery(updated, 'My text.'),
  }
  const data = page(
    signedCue(),
    updated,
    changed,
    { ...changed, id: 4, checked: true },
    { ...changed, id: 5, current: 'recorded' },
    manual,
    { ...changed, id: 7, pendingVersion: 'pending' },
  )
  assert.equal(draftStatus(data.cues[0]), 'current')
  assert.equal(draftStatus(changed), 'changed')
  assert.equal(draftStatus(updated), 'changed')
  assert.match(speechLabel(updated), /角色已变/)
  assert.deepEqual(translationPlan(data, english).requests, [
    { id: 2, text: '海风。', role: '水手' },
    { id: 3, text: '清风。', role: '旁白' },
  ])
  assert.equal(translationPlan(page({ ...updated, role: '旁白' }), english).requests.length, 0)
  const staleSource = { ...changed, speech: '', delivery: manualDelivery(changed, '') }
  assert.equal(translationPlan(page(staleSource), english).requests.length, 1)
  assert.throws(
    () => translationPlan(page({ ...updated, translationBlocked: true }), english),
    /净化失败/,
  )
})

test('unverified mobile and early desktop drafts stay free unless explicitly selected', () => {
  const legacy = { ...auto(), translationKey: 'a'.repeat(64) }
  const hidden = { ...legacy, speech: '', delivery: manualDelivery(legacy, '') }
  assert.equal(draftStatus(legacy), 'legacy')
  assert.match(speechLabel(legacy), /未核验/)
  assert.deepEqual(translationPlan(page(legacy), english), { cached: [], requests: [] })
  const reused = translationPlan(page(hidden), english).cached[0]
  assert.equal(reused.speech, legacy.speech)
  assert.equal(draftStatus(reused), 'legacy')
  assert.equal(translationPlan(page(legacy), english, true).requests.length, 1)
  assert.equal(translationPlan(page(hidden), english, true).requests.length, 1)
  for (const edit of [
    { checked: true },
    { current: 'take' },
    { pendingVersion: 'take' },
    { speech: 'Manual.' },
  ]) {
    assert.equal(translationPlan(page({ ...legacy, ...edit }), english, true).requests.length, 0)
  }
  const queue = []
  const task = { book: 1, first: 3, last: 3, chapter: 3, targets: english }
  enqueue(queue, { ...task })
  enqueue(queue, { ...task, refreshLegacy: true })
  assert.equal(queue.length, 2)
  assert.match(kindName(queue[1]), /旧稿重译/)
})

test('quote and execution use the same doubly cleaned text and reject a rule change in flight', async () => {
  const data = page({
    ...signedCue(),
    translationKey: 'b'.repeat(64),
    translationText: '暖风。',
    analysisText: '南风。',
  })
  const revised = page({
    ...data.cues[0],
    translationKey: 'c'.repeat(64),
    translationText: '东风。',
  })
  const task = { book: 1, first: 3, last: 3, chapter: 3, targets: english, scriptOnly: true }
  const expected = [{ id: 1, text: '暖风。', role: '旁白' }]
  let latest = data
  let writes = 0
  const call = async (method, p) => {
    if (method === 'open') return latest
    if (method === 'updateCues') {
      writes++
      assert.equal(p.cues[0].delivery.translation.inputKey, 'b'.repeat(64))
      assert.equal(p.cues[0].delivery.translation.role, '旁白')
      assert.equal(p.cues[0].speech, 'Warm wind.')
      return p
    }
    if (p.op === 'state') return { revision: 1, chat: { url: 'https://text.invalid' } }
    assert.deepEqual(p.cues, expected)
    if (p.op === 'planTranslation') return { cost: 0.01, ids: [1], sizes: [1] }
    if (p.op === 'translate') return [{ id: 1, target: 'English', speech: 'Warm wind.' }]
    assert.fail()
  }
  const quote = await quoteBatch(task, { call, stopped: () => false, progress: () => {} })
  assert.equal(quote.translations, 1)
  assert.equal(quote.total, 0.01)
  const run = () =>
    translateChapter({
      data,
      request: call,
      targets: english,
      confirm: async () => true,
      stopped: () => false,
      reserve: async () => {},
      onApplied: () => {},
    })
  assert.equal(await run(), true)
  latest = revised
  await assert.rejects(run(), /配音稿已更改/)
  assert.equal(writes, 1)
})

test('only matching machine drafts are replaceable; unknown desktop speech remains manual', () => {
  const direct = original()
  const old = { ...direct, speech: 'Wind.', delivery: { language: 'English' } }
  for (const cue of [
    old,
    { ...auto(), speech: 'Edited' },
    { ...auto(), delivery: { translation: { target: 'English' } } },
  ]) {
    assert.equal(protectedSpeech(cue), true)
    assert.throws(() => translatedEdit(cue, 'French', 'Vent.'), /手写/)
    assert.deepEqual(translationPlan(page(cue), language('French')), { requests: [], cached: [] })
  }
  const edited = translatedEdit(direct, 'English', 'Wind.', 'A breeze.')
  assert.equal(draftOf(edited).use, 'manual')
  assert.equal(draftOf(edited).words, 'Wind.')
  assert.equal(protectedSpeech(edited), true)
  const manual = { ...auto(), delivery: manualDelivery(auto(), 'Wind.', undefined, 'manual') }
  assert.equal(protectedSpeech(manual), true)
  assert.equal(draftOf(manual).words, manual.speech)
  assert.equal(manualDelivery(auto(), 'Sea wind.').translation.use, 'manual')
  const source = manualDelivery(auto(), '')
  assert.equal(source.translation.use, 'source')
  assert.equal(source.language, 'Chinese')
  assert.equal(source.lineRate, 95)
  assert.equal(auto().delivery.pauses, undefined)
  assert.equal(translationPlan(page(auto()), language('English')).requests.length, 0)
})

test('restoring original and reusing its matching draft works offline after explicit approval', async () => {
  const data = page(auto())
  let updates = 0,
    approved = false
  const dispatch = async (name, params) => {
    assert.equal(name, 'updateCues')
    updates++
    return params
  }
  const execute = (target) =>
    translateChapter({
      data,
      request: dispatch,
      targets: language(target),
      stopped: () => false,
      onApplied: ([row]) => Object.assign(data.cues[0], row),
      confirm: async () => approved,
    })
  assert.equal(await execute(''), false)
  assert.equal(updates, 0)
  approved = true
  assert.equal(await execute(''), true)
  assert.equal(data.cues[0].speech, '')
  assert.equal(draftOf(data.cues[0]).words, 'Wind.')
  assert.equal(await execute('English'), true)
  assert.equal(data.cues[0].speech, 'Wind.')
  assert.equal(draftOf(data.cues[0]).use, 'auto')
  assert.equal(updates, 2)
  assert.equal(await execute('English'), true)
  assert.equal(updates, 2)
})

test('changing language translates only eligible source text and never transmits manual speech', async () => {
  const data = page(
    auto(),
    { ...original(2), speech: 'Private.' },
    { ...original(3), role: '船长' },
  )
  const costs = []
  const ops = []
  const run = () =>
    translateChapter({
      data,
      targets: language('French'),
      stopped: () => false,
      confirm: async () => true,
      onApplied: () => {},
      reserve: async (n) => costs.push(n),
      request: async (method, p) => {
        if (method === 'open') return data
        if (method === 'updateCues') {
          assert.equal(p.cues.length, 1)
          const [next] = p.cues
          assert.equal(next.expectedDraft.speech, 'Wind.')
          assert.equal(next.delivery.translation.use, 'auto')
          assert.equal(next.delivery.translation.sourceLanguage, 'Chinese')
          assert.equal(next.delivery.lineRate, 95)
          assert.equal(next.speech, 'Vent.')
          return p
        }
        ops.push(p.op)
        if (p.op === 'state') return { revision: 1, chat: { url: 'https://text.invalid' } }
        assert.deepEqual(p.cues, [{ id: 1, text: '风。', role: '旁白' }])
        if (p.op === 'planTranslation') return { cost: 0.02, sizes: [1], ids: [1] }
        if (p.op === 'translate') return [{ id: 1, target: 'French', speech: 'Vent.' }]
        assert.fail()
      },
    })
  assert.equal(await run(), true)
  assert.deepEqual(costs, [0.02])
  for (const state of [{ current: 'old' }, { pendingVersion: 'old' }, { checked: true }]) {
    data.cues[0] = { ...auto(), ...state }
    await assert.rejects(run(), /核对|录音/)
  }
  assert.deepEqual(ops, ['state', 'planTranslation', 'planTranslation', 'translate'])
  assert.equal(
    reviewChanges(
      new Map([[1, { text: 'Lift.' }]]),
      [{ id: 1, target: 'English', speech: 'Lift.' }],
      true,
    ).length,
    1,
  )
})

test('an unchanged chapter never needs translation credentials, a recorded conflict blocks automatic setup', async () => {
  const data = page(auto())
  const task = {
    book: 1,
    first: 3,
    last: 3,
    chapter: 3,
    targets: language('English'),
    scriptOnly: true,
  }
  const plan = await quoteBatch(task, {
    call: async (method) => {
      assert.equal(method, 'open')
      return data
    },
    stopped: () => false,
    progress: () => {},
  })
  assert.equal(plan.chat, 0)
  const queue = []
  enqueue(queue, { ...task, targets: undefined })
  enqueue(queue, { ...task, targets: language('') })
  assert.equal(queue.length, 2)
  assert.equal(scriptOptions({ targets: language(''), useSource: true }).useSource, true)
  data.cues[0].current = 'v1'
  checkLanguages(data, language('English'))
  await assert.rejects(
    prepareForListening({
      data,
      entry: { targets: language('Japanese'), auto: true },
      check() {
        assert.fail('must check for conflicts before a paid step')
      },
    }),
    /冲突录音/,
  )
})
