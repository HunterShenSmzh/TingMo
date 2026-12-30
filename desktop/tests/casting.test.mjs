import test from 'node:test'
import assert from 'node:assert/strict'
import {
  castChapter,
  originalLines,
  planBindings,
  pronounce,
  eligibleForCasting,
} from '../ui/casting.mjs'
import { silentScript } from '../ui/services-prosody.mjs'
test('legacy punctuation anchors need no actor, credentials or billable speech', () => {
  for (const text of ['“……”', '「。」', '！', '。']) {
    assert.equal(eligibleForCasting({ text, role: '对白' }), false)
    assert.deepEqual(silentScript(text, 'v1'), {
      voice: '',
      text: '',
      pendingVersion: 'v1',
      silent: true,
      fishSilent: true,
    })
  }
  assert.equal(silentScript('“𠀀！”'), undefined)
  assert.equal(silentScript('有人手动填写的朗读稿'), undefined)
  assert.equal(silentScript(' ').fishSilent, undefined)
})
test('direct mode never mutates the saved script or drops a recording', () => {
  const cue = Object.freeze({
    id: 1,
    text: '晚安。',
    speech: 'Good night.',
    mood: '紧张',
    role: '小叶',
    current: 'wav',
  })
  const [line] = originalLines([cue])
  assert.deepEqual(line, { ...cue, role: '旁白', mood: '自然', speech: '晚安。' })
  assert.equal(cue.speech, 'Good night.')
})
test('automatic casting preserves manually corrected, locked, recorded and concurrently changed lines', async () => {
  const data = {
    book: { id: 4 },
    chapter: 2,
    cues: ['对白', '旁白', '陶陶', '对白', '对白', '对白'].map((role, i) => ({
      id: i + 1,
      role,
      text: '你好。',
      checked: i === 3,
      speech: i === 4 ? '您好。' : '',
      current: i === 5 ? 'wav' : null,
    })),
  }
  const calls = []
  const request = async (m, p) => {
    calls.push(p.op || m)
    if (p.op === 'state') return { revision: 2, chat: { url: 'https://example.invalid/chat' } }
    if (p.op === 'plan') {
      assert.deepEqual(
        p.cues.map((c) => c.id),
        [1, 2],
      )
      return { sizes: [1, 1], cost: 0.05 }
    }
    if (p.op === 'analyze') return p.cues.map((c) => ({ id: c.id, role: '小舟' }))
    if (m === 'open')
      return { cues: data.cues.map((c) => ({ ...c, checked: c.id === 1 || c.checked })) }
    if (m === 'updateCues') return { cues: p.cues }
    assert.fail()
  }
  const options = { data, request, stopped: () => false }
  assert.equal(await castChapter({ ...options, confirm: async () => false }), null)
  assert.deepEqual(calls, ['state', 'plan'])
  assert.deepEqual(await castChapter({ ...options, confirm: async () => true }), [
    { id: 2, role: '小舟' },
  ])
  assert.deepEqual(planBindings(data, [], ['在线 · 云', '本机']), [
    { book: 4, role: '陶陶', voice: '本机' },
  ])
  assert.deepEqual(planBindings(data, [{ book: 4, role: '陶陶', voice: '本机' }], ['新音色']), [])
})
test('pronunciation dictionary makes literal replacements without touching source', () => {
  const raw = '你好。你好。'
  assert.equal(pronounce(raw, [{ from: '你好', to: '$&' }]), '$&。$&。')
  assert.throws(() => pronounce('重'.repeat(5000), [{ from: '重', to: '重要' }]))
})
