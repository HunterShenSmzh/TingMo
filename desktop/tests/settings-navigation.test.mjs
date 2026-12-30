import assert from 'node:assert/strict'
import test from 'node:test'
import { settingMatches, suggestedControls } from '../ui/settings-navigation.mjs'

test('settings search combines terms and treats mixed-width provider names the same', () => {
  assert.ok(settingMatches(' ｍＯＳＳ  音色 ', '模型与服务 MOSS 公用音色'))
  assert.ok(!settingMatches('MOSS 压缩', 'MOSS 同步音色'))
  assert.ok(settingMatches('', '默认音色'))
})

test('settings shortcuts can highlight a safe focus target, never a credential field', () => {
  assert.deepEqual(suggestedControls('MOSS'), ['[data-service=speech]'])
  assert.deepEqual(suggestedControls('DeepSeek'), ['[data-service=chat]'])
  assert.deepEqual(suggestedControls('  '), [])
  assert.deepEqual(suggestedControls('android'), ['.restoreAndroid'])
  assert.deepEqual(suggestedControls('[name=credential]'), [])
})
