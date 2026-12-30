import test from 'node:test'
import assert from 'node:assert/strict'
import { ruleSeed } from '../ui/reader-rules.mjs'
import { textEncodings } from '../ui/library-encodings.mjs'

test('用选文创建规则默认仅影响显示、台本和语音，保留换行与特殊字符', () => {
  assert.deepEqual(ruleSeed('段落\n(原文) $1'), {
    pattern: '段落\n(原文) $1',
    replacement: '',
    flags: 7,
  })
  assert.equal(ruleSeed('海'.repeat(159) + '🌊').pattern, '海'.repeat(159))
  assert.equal(ruleSeed('海'.repeat(158) + '🌊').pattern.length, 160)
  assert.equal(ruleSeed().flags, 7)
})
test('导入、比较版本、重分章使用同一组受限 TXT 编码，自动识别优先', () => {
  assert.equal(textEncodings[0], '自动')
  assert.ok(textEncodings.includes('Shift_JIS'))
  assert.equal(textEncodings.includes('UTF-7'), false)
})
