import test from 'node:test'
import assert from 'node:assert/strict'
import { modeSettings, preproduction, checkMode } from '../ui/production-mode.mjs'
import { enqueue, quoteBatch } from '../ui/batch-plan.mjs'

test('advance preparation stays inside the confirmed five-chapter window and needs a positive budget', () => {
  const settings = modeSettings({ solo: true, voice: '甲', amount: '0.35', ahead: '5' })
  const data = {
    book: { id: 3 },
    chapter: 2,
    chapters: Array.from({ length: 12 }, (_, i) => ({
      number: i + 1,
      extraReason: i === 2 ? '引言' : '',
      chars: i === 3 ? 0 : 4,
    })),
  }
  assert.deepEqual(preproduction(data, settings, [5]), [2, 6, 7])
  assert.deepEqual(preproduction(data, { ...settings, batchLimit: 0 }, []), [2])
  assert.throws(() => modeSettings({ solo: false, amount: 0, ahead: 4 }), /单批上限/)
  assert.throws(() => modeSettings({ solo: true, amount: 2, ahead: 1 }), /选择单音色/)
})
test('prevent incompatible solo voice and unknown mobile voice mixing without blocking empty chapters', () => {
  const data = { cues: [{ current: 'saved', route: { voice: '甲', solo: true } }] }
  assert.doesNotThrow(() => checkMode(data, '甲'))
  assert.throws(() => checkMode(data, '乙'), /制作模式/)
  assert.throws(() => checkMode(data, ''), /制作模式/)
  assert.throws(
    () => checkMode({ cues: [{ pendingVersion: 'old', route: { mobileSolo: true } }] }, ''),
    /原引擎/,
  )
  assert.doesNotThrow(() => checkMode({ cues: [{ current: null }] }, '乙'))
  assert.throws(
    () => checkMode({ cues: [{ current: 'saved', route: { voice: '甲' } }] }, '甲'),
    /制作模式/,
  )
})
test('solo retains approved scripts, skips role analysis and keeps different voices in separate queued jobs', async () => {
  const task = { book: 1, first: 1, last: 1, chapter: 1, soloVoice: '甲' }
  const pending = [task]
  enqueue(pending, { ...task, soloVoice: '乙' })
  assert.equal(pending.length, 2)
  const plan = await quoteBatch(task, {
    stopped: () => false,
    progress: () => {},
    call: async (method) => {
      assert.equal(method, 'open')
      return { cues: [{ id: 1, role: '船长', text: '北上', speech: '往北出发' }] }
    },
    getSpeech: (cue, source) => ({ voice: source.soloVoice, text: cue.speech }),
    services: {
      estimate: (lines) => {
        assert.deepEqual(lines, [{ voice: '甲', text: '往北出发' }])
        return { characters: 4, cost: 0.1 }
      },
    },
  })
  assert.equal(plan.total, 0.1)
})
