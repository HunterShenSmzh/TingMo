import test from 'node:test'
import assert from 'node:assert/strict'
import { voiceLabel, updateVoiceLabels, filterVoices } from '../ui/voice-labels.mjs'

test('display names distinguish duplicate actors, keep raw IDs for search and forget the previous account', () => {
  const voices = [
    { id: 'voice-123456', name: '山雨', personal: false },
    { id: 'voice-234567', name: '山雨', personal: true },
    { id: 'other', name: '清风', personal: false },
  ]
  updateVoiceLabels({ voices })
  const rows = voices.map(({ id }) => ({ voice: '在线 · ' + id, label: voiceLabel(id) }))
  assert.equal(voiceLabel(rows[1].voice), '私有 · 山雨 · 234567')
  assert.equal(voiceLabel('other'), '公用 · 清风')
  assert.deepEqual(filterVoices(rows, ' 山雨 ', 'private'), [rows[1]])
  assert.deepEqual(filterVoices(rows, 'VOICE-123', 'public'), [rows[0]])
  assert.deepEqual(filterVoices(rows, 'no-match'), [])
  updateVoiceLabels(null)
  assert.equal(voiceLabel(rows[1].voice), rows[1].voice)
  assert.equal(voiceLabel('本机声音'), '本机声音')
})
