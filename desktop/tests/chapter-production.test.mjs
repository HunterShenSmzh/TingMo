import test from 'node:test'
import assert from 'node:assert/strict'
import { castChapter } from '../ui/casting.mjs'
import { enqueue, quoteBatch, bill } from '../ui/batch-plan.mjs'
import { scopedApproval } from '../ui/production-approval.mjs'
import { localTakes, prepareRetakes, setupIssue, studioVoice } from '../ui/chapter-production.mjs'

const state = {
  revision: 4,
  chat: { url: 'https://example.invalid/chat' },
  speech: { protocol: 'moss', voices: ['晨光', '星夜'] },
  mossCatalogue: {},
  voicePolicy: { mode: 'public' },
}
const local = { voice: 'Microsoft Huihui Desktop' }
const cue = {
  id: 1,
  text: '车来了。',
  current: 'version-a',
  route: local,
  role: '对白',
  checked: false,
  speech: '',
  mood: '自然',
  pause: 0.3,
}
const source = { book: { id: 11 }, chapter: 2, cues: [cue] }
const task = {
  book: 11,
  chapter: 2,
  first: 2,
  last: 2,
  chapterAuto: true,
  auto: true,
  limit: 0,
  localTakes: [[1, 'version-a', '对白']],
}
const fresh = { ...cue, current: null, route: null }

test('automatic chapter consent includes only quoted sound work within its spending ceiling', async () => {
  const job = structuredClone(task)
  const approval = scopedApproval(job, [2], state, { chapter: true })
  const plan = await quoteBatch(job, {
    call: async (method, p) => {
      if (method === 'open') return structuredClone(source)
      if (p.op === 'state') return state
      if (p.op === 'plan') return { cost: 0.002 }
      assert.fail(method)
    },
    getSpeech: (c) => ({ text: c.text, voice: '在线 · 晨光' }),
    services: {
      estimate: () => ({ revision: 4, host: 'voice.invalid', characters: 4, cost: 0.006 }),
    },
    progress: () => {},
    stopped: () => false,
    approval,
    quoteSound: async (data) => {
      assert.equal(data.chapter, 2)
      return { cost: 0.014, state }
    },
  })
  assert.equal(approval.includesSound(2), false)
  assert.equal(plan.chat, 16000)
  assert.equal(plan.total, 0.022)
  assert.match(approval.seal(plan), /1 章 AI 编排/)
  assert.equal(job.limit, 0.04)
  assert.equal(approval.includesSound(2), true)
  assert.equal(approval.includesSound(3), false)
  assert.throws(() => bill(job, 0.041), /超出/)
  assert.doesNotMatch(JSON.stringify(job), /soundChapters|includesSound/)
})

test('production uses synced voices independently of system narration and requires an active service', () => {
  assert.equal(studioVoice(state, local.voice), '在线 · 晨光')
  assert.equal(studioVoice(state, '在线 · 星夜'), '在线 · 星夜')
  assert.equal(studioVoice(state, '在线 · 旧服务'), '在线 · 晨光')
  assert.equal(studioVoice({}, local.voice), local.voice)
  for (const flags of [{ disabled: true }, { needsSync: true }, { voices: [] }]) {
    const broken = { ...state, speech: { ...state.speech, ...flags } }
    assert.equal(studioVoice(broken, local.voice), '')
    assert.equal(setupIssue(broken, [fresh]), 'speech')
  }
  assert.equal(setupIssue({}, [fresh]), 'speech')
  assert.equal(setupIssue({ ...state, chat: null }, [fresh]), 'chat')
  assert.equal(setupIssue({ ...state, chat: null }, [{ ...fresh, role: '林夏' }]), '')
  assert.equal(setupIssue({ ...state, voicePolicy: { mode: 'off' } }, [fresh]), 'policy')
})

test('only unmodified first local takes with no explicit binding can be offered for replacement', () => {
  const protectedCues = [
    { route: null },
    { route: { voice: '在线 · 晨光' } },
    { checked: true },
    { speech: '改稿' },
    { mood: '紧张' },
    { pause: 1 },
    { previous: 'v0' },
    { pendingVersion: 'v1' },
    { role: '秦澄' },
    { delivery: { language: 'zh' } },
    ...['solo', 'mobileSolo', 'direct', 'profileId', 'routeScope'].map((k) => ({
      route: { ...local, [k]: true },
    })),
  ].map((overrides, i) => ({ ...cue, id: 2 + i, ...overrides }))
  const data = { ...source, cues: [cue, ...protectedCues] }
  assert.deepEqual(
    localTakes(data, () => ({})),
    task.localTakes,
  )
  assert.deepEqual(
    localTakes(data, () => ({ voice: local.voice })),
    [],
  )
  prepareRetakes(data, task)
  assert.equal(data.cues[0].replaces, cue.current)
  assert.equal(data.cues[0].current, null)
  assert.deepEqual(data.cues.slice(1), protectedCues)
  assert.equal(cue.current, 'version-a')
  const changed = { ...source, cues: [{ ...cue, current: 'new' }] }
  prepareRetakes(changed, task)
  assert.equal(changed.cues[0].current, 'new')
  const waiting = [structuredClone(task)]
  enqueue(waiting, { ...task, first: 3, last: 3, chapter: 3 })
  assert.equal(waiting.length, 2)
})

test('recognition stages a replacement until TTS commits and immediately saves only genuinely missing lines', async () => {
  const original = { ...source, cues: [cue, { ...fresh, id: 2 }] }
  const data = structuredClone(original)
  prepareRetakes(data, task)
  const applied = []
  let stale = false
  const options = {
    data,
    stopped: () => false,
    confirm: async () => true,
    request: async (method, p) => {
      if (p.op === 'state') return state
      if (p.op === 'plan') return { sizes: [2], cost: 0 }
      if (p.op === 'analyze') return p.cues.map(({ id }) => ({ id, role: '林夏' }))
      if (method === 'open')
        return stale ? { ...source, cues: [{ ...cue, current: 'different' }] } : original
      if (method === 'updateCues') {
        applied.push(...p.cues)
        return { cues: p.cues }
      }
      assert.fail(method)
    },
  }
  await castChapter(options)
  assert.deepEqual(applied, [{ id: 2, role: '林夏' }])
  assert.equal(data.cues[0].role, '林夏')
  assert.equal(data.cues[0].originalScript.role, '对白')
  assert.equal(original.cues[0].role, '对白')
  assert.equal(original.cues[0].current, 'version-a')
  stale = true
  const retry = structuredClone(original)
  prepareRetakes(retry, task)
  await assert.rejects(castChapter({ ...options, data: retry }), /录音已更改/)
})

test('one chapter consent quotes the retake, fixes its scope and limits costs even without a batch limit', async () => {
  const job = structuredClone(task)
  const approval = scopedApproval(job, [2], state, { chapter: true })
  const plan = await quoteBatch(job, {
    call: async (method, p) => {
      if (method === 'open') return structuredClone(source)
      if (p.op === 'state') return state
      if (p.op === 'plan') return { cost: 0.0021 }
      assert.fail(method)
    },
    getSpeech: (c) => ({ text: c.text, voice: '在线 · 晨光' }),
    services: {
      estimate: (lines) => ({
        revision: 4,
        host: 'voice.invalid',
        characters: lines.length,
        cost: 0.006,
      }),
    },
    stopped: () => false,
    progress: () => {},
    approval,
  })
  assert.equal(plan.roles, 1)
  assert.equal(plan.missing, 1)
  assert.match(approval.seal(plan), /voice.invalid/)
  assert.equal(job.limit, 0.02)
  approval.check(job, state)
  assert.throws(() => bill(job, 0.03), /超出/)
  assert.throws(() => approval.check(job, { ...state, revision: 5 }), /变更/)
  job.localTakes = []
  assert.throws(() => approval.check(job, state), /变更/)
  assert.throws(() => scopedApproval(task, [2, 3], state, { chapter: true }), /变更/)
  assert.throws(() => scopedApproval({ ...task, chapterAuto: false }, [2], state), /上限/)
  const capped = { ...task, limit: 0.005 }
  const other = scopedApproval(capped, [2], state, { chapter: true })
  assert.throws(() => other.seal(plan), /上限/)
  assert.equal(capped.limit, 0.005)
})
