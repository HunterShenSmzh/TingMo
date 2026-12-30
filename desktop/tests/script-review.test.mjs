import test from 'node:test'
import assert from 'node:assert/strict'
import { reconcileActors, aliasConflicts, resolveActor, castLibrary } from '../ui/cast-library.mjs'
import { resetSelection, summarizeChapters, resetWarning } from '../ui/script-review.mjs'

const book = { id: 7, series: '晴川' }
const data = { book, chapter: 4, cues: [] }
const profiles = [
  { book: 7, role: '林舟', aliases: ['阿舟', '舟哥'], voice: 'A' },
  { series: '晴川', role: '陈舟', aliases: ['阿舟', '小陈'], voice: 'B' },
  { book: 8, role: '旁人', aliases: ['舟哥'], voice: 'C' },
]
const state = { version: 1, profiles, bindings: [], seriesRules: [], lexicon: {}, global: [] }
test('漏列人名在本卷补建，同批次不重复建档，明确别名复用既有规范名及音色', () => {
  const script = [
    { id: 1, role: '舟哥', mood: '轻声' },
    { id: 2, role: '小陈' },
    { id: 3, role: '海晴' },
    { id: 4, role: '海晴' },
    { id: 5, role: '旁白' },
  ]
  const { cues, added } = reconcileActors(state, data, script)
  assert.deepEqual(
    cues.map((c) => c.role),
    ['林舟', '陈舟', '海晴', '海晴', '旁白'],
  )
  assert.equal(cues[0].mood, '轻声')
  assert.equal(added.length, 1)
  assert.equal(added[0].book, 7)
  assert.equal(added[0].autoCreated, true)
  assert.equal(resolveActor(state, book, cues[0].role).voice, 'A')
  assert.equal(resolveActor(state, book, cues[1].role).voice, 'B')
  assert.equal(script[0].role, '舟哥')
  assert.equal(profiles.length, 3)
})
test('本卷与系列共用别名时禁止沿用任一音色，临时身份与场景匹配', () => {
  assert.equal(aliasConflicts(profiles, book)[0].name, '阿舟')
  assert.equal(resolveActor(state, book, '阿舟').voice, undefined)
  const edits = [
    { id: 1, role: '阿舟' },
    { id: 2, role: '她' },
    { id: 3, role: '我' },
    { id: 4, role: 'unknown' },
  ]
  const { cues, added } = reconcileActors(state, data, edits)
  assert.match(cues[0].role, /^未具名·阿舟·/)
  assert.match(cues[1].role, /^未具名·她·/)
  assert.equal(cues[2].role, '第一人称说话人')
  assert.match(cues[3].role, /^未具名·/)
  const next = { ...state, profiles: [...profiles, ...added] }
  assert.equal(resolveActor(next, book, cues[0].role).voice, undefined)
  assert.deepEqual(reconcileActors(next, data, edits).added, [])
  assert.notEqual(reconcileActors(next, { ...data, chapter: 5 }, edits).cues[0].role, cues[0].role)
})
test('自动补档与人工操作串行写入，重复的模型结果不产生额外保存', async () => {
  let stores = 0
  const call = async (method, p) => {
    assert.equal(method, 'workState')
    if (p.data) {
      stores++
      return { ok: true }
    }
    return state
  }
  const library = castLibrary({ call, prefs: {} })
  await library.load()
  const edits = [{ id: 1, role: '小江' }]
  await Promise.all([library.reconcile(data, edits), library.reconcile(data, edits)])
  assert.equal(stores, 1)
  assert.equal(library.profileList(book).filter((p) => p.role === '小江').length, 1)
})
test('重置摘要仅包含明确勾选的章节，按范围列明录音、标错和跳转影响', () => {
  const rows = [1, 2, 3, 6].map((chapter) => ({ chapter, lines: 3, recorded: 2, flags: 1 }))
  const selected = resetSelection(rows, new Set([3, 1, 6, 100]))
  assert.deepEqual(selected, { chapters: [1, 3, 6], lines: 9, recorded: 6, flags: 3 })
  assert.equal(summarizeChapters([4, 2, 3, 7, 9, 4]), '2–4、7、9')
  const warning = resetWarning({ ...selected, previous: 2, jumps: 5 })
  assert.match(warning, /6 条录音关联/)
  assert.match(warning, /2 条上一版关联/)
  assert.match(warning, /3 条标错/)
  assert.match(warning, /5 条跳转/)
})
