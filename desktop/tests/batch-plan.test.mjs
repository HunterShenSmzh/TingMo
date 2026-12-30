import test from 'node:test'
import assert from 'node:assert/strict'
import {
  chapterNumbers,
  enqueue,
  quoteBatch,
  recastLines,
  translateChapter,
  bill,
  persistable,
} from '../ui/batch-plan.mjs'
import { formatChapters } from '../ui/production-picker.mjs'
import { chapterLanguage } from '../ui/translation-draft.mjs'
test('chapter selection, silent lines, and existing and planned languages are distinct', async () => {
  assert.equal(formatChapters([1, 2, 4, 8, 9]), '1-2，4，8-9')
  assert.equal(
    chapterLanguage(
      [
        { current: 'old' },
        { current: 'a', route: { language: 'English' } },
        { route: { language: 'French' } },
      ],
      { narrator: 'Chinese', dialogue: 'Japanese' },
    ),
    '已有录音 · 未标注、英语　下次配音 · 旁白 中文 / 对白 日语',
  )
  const result = await quoteBatch(task(1, 1), {
    call: async () => ({
      cues: [
        { text: '甲𠮷', voice: '晴' },
        { silent: true, text: '略' },
      ],
    }),
    services: { estimate: () => ({ characters: 0, cost: 0 }) },
    getSpeech: (c) => c,
    stopped: () => false,
    progress: () => {},
  })
  assert.equal(result.textSize, 2)
  assert.equal(result.silent, 1)
  assert.equal(result.noVoice, 0)
})
const task = (first = 1, last = 5) => ({
  book: 1,
  first,
  last,
  chapter: first,
  scriptOnly: false,
  skipped: [],
})
test('recasting replaces matching old takes only, keeping direct, other profiles and prior previews intact', () => {
  const choice = { role: '小青', voice: '在线 · 新', profileId: 'a', routeScope: 'c'.repeat(64) }
  const line = {
    role: '小青',
    text: '回家。',
    current: 'old',
    route: { voice: '在线 · 旧', profileId: 'a', routeScope: choice.routeScope },
  }
  const lines = [
    line,
    { ...line, role: '旁白' },
    { ...line, current: null },
    { ...line, route: { ...line.route, direct: true } },
    { ...line, route: choice },
    { ...line, route: { ...line.route, profileId: 'b' } },
    { ...line, route: null },
  ]
  assert.deepEqual(recastLines({ cues: lines }, choice), [
    { ...line, current: null, replaces: 'old' },
  ])
  assert.equal(line.current, 'old')
  const changed = { ...line, route: { ...choice, routeScope: 'a'.repeat(64) } }
  const skip = [
    { ...line, route: { ...line.route, solo: true } },
    { ...line, route: { ...line.route, mobileSolo: true } },
  ]
  assert.deepEqual(
    recastLines({ cues: [...lines, changed, ...skip] }, { ...choice, independent: true }).map(
      (c) => c.route,
    ),
    [line.route, lines[5].route, changed.route],
  )
  assert.equal(
    recastLines({ cues: lines }, { ...choice, independent: true, routeScope: '' }).length,
    0,
  )
  assert.deepEqual(recastLines({ cues: lines }, { ...choice, routeScope: 'a'.repeat(64) }), [])
  assert.deepEqual(recastLines({ cues: lines }, { ...choice, routeScope: '' }), [])
})
test('compatible pending jobs keep the original chapter order and de-duplicate the new range', () => {
  const pending = []
  enqueue(pending, task(4, 6))
  enqueue(pending, task(2, 5))
  assert.equal(pending.length, 1)
  assert.deepEqual(chapterNumbers(pending[0]), [4, 5, 6, 2, 3])
  enqueue(pending, { ...task(1, 6), directVoice: '听雨' })
  enqueue(pending, { ...task(1, 6), book: 2 })
  assert.equal(pending.length, 3)
  assert.throws(() => chapterNumbers(task(0, 2)))
})
test('batch fee ceiling persists after a pause and does not consume rejected estimates', () => {
  const work = { ...task(), limit: 0.3 }
  bill(work, 0.1)
  const next = persistable(work)
  bill(next, 0.2)
  assert.throws(() => bill(next, 0.000001), /本批/)
  assert.equal(next.spent, 300000)
  assert.throws(() => bill(next, NaN))
})
test('usage preview is read only, estimates only the trial excerpt and never synthesizes', async () => {
  const calls = []
  const plan = await quoteBatch(
    { ...task(1, 2), trial: true, startCue: 2, endCue: 3 },
    {
      call: async (method, p) => {
        calls.push([method, p.readOnly])
        return { cues: [{ id: 1 }, { id: 2, current: 'wav' }, { id: 3, text: '你好。' }] }
      },
      services: { estimate: (lines) => ({ characters: lines.length * 3, cost: 0.2 }) },
      getSpeech: (c) => ({ text: c.text, voice: '在线 · 旁白' }),
      stopped: () => false,
      progress: () => {},
    },
  )
  assert.deepEqual(calls, [
    ['open', true],
    ['open', true],
  ])
  assert.equal(plan.ready, 2)
  assert.equal(plan.missing, 2)
  assert.equal(plan.characters, 6)
  assert.equal(plan.total, 0.4)
})
test('translation leaves reviewed, recorded and manually written lines intact; questionable language stops speech', async () => {
  const data = {
    book: { id: 10 },
    chapter: 2,
    cues: ['旁白', '小树', '对白', '旁白', '旁白'].map((role, i) => ({
      id: i + 1,
      text: '门开了。',
      role,
      checked: i === 1,
      current: i === 2 ? 'wav' : null,
      speech: i === 3 ? '翻译稿。' : '',
    })),
  }
  const edits = [],
    cost = []
  const request = async (m, p) => {
    if (m === 'open') return data
    if (m === 'updateCues') {
      edits.push(...p.cues)
      return p
    }
    if (p.op === 'state') return { revision: 1, chat: { url: 'https://example.invalid' } }
    assert.deepEqual(
      p.cues.map((c) => c.id),
      [1, 5],
    )
    if (p.op === 'planTranslation') return { cost: 0.01, sizes: [2], ids: [1, 5] }
    if (p.op === 'translate')
      return [
        { id: 1, speech: '扉が開いた。', target: 'Japanese' },
        { id: 5, speech: '他来了。', target: 'Japanese' },
      ]
    assert.fail()
  }
  await assert.rejects(
    translateChapter({
      data,
      request,
      confirm: async () => true,
      stopped: () => false,
      reserve: async (n) => cost.push(n),
      targets: { narrator: 'Japanese', dialogue: '' },
      onApplied: () => {},
    }),
    /语种/,
  )
  assert.equal(edits.length, 1)
  assert.equal(edits[0].id, 1)
  assert.equal(edits[0].speech, '扉が開いた。')
  assert.deepEqual(edits[0].delivery, {
    language: 'Japanese',
    translation: { target: 'Japanese', words: '扉が開いた。', sourceLanguage: '', use: 'auto' },
  })
  assert.equal(edits[0].expectedDraft.speech, '')
  assert.deepEqual(cost, [0.01])
})
