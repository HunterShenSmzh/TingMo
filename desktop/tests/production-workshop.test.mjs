import test from 'node:test'
import assert from 'node:assert/strict'
import { scopedApproval } from '../ui/production-approval.mjs'
import { chapterDone, selectedSummary, scriptScope } from '../ui/production-picker.mjs'
import { availableActions } from '../ui/production-actions.mjs'
import { enqueue, kindName } from '../ui/batch-plan.mjs'
import { voicePage, productionVoice } from '../ui/production-voice.mjs'
import { voiceLabel, updateVoiceLabels } from '../ui/voice-labels.mjs'

const state = {
  revision: 7,
  limit: 3,
  usage: { spend: 0.1 },
  chat: { url: 'https://chat.invalid/v1' },
}
const quote = {
  revision: 7,
  limit: 3,
  hosts: ['voice.invalid'],
  referenceHosts: ['voice.invalid'],
  routes: [{ id: 'route', host: 'voice.invalid', model: 'one' }],
  characters: 98,
}
const plan = { total: 0.25, voice: 150000, chat: 100000, chapters: 2 }
const task = () => ({
  book: 7,
  first: 1,
  last: 3,
  chapter: 1,
  skipped: [2],
  limit: 1,
  spent: 10000,
  batchApproval: true,
})

test('approval states translation changes explicitly and never authorizes changing languages later', () => {
  const item = { ...task(), targets: { narrator: '', dialogue: 'Japanese' }, refreshLegacy: true }
  const grant = scopedApproval(item, [1, 3], state)
  grant.chat(state)
  assert.match(grant.seal(plan), /保留原文.+日语.+含未核验旧稿重译.+保留手写稿和录音/)
  item.targets.dialogue = 'English'
  assert.throws(() => grant.check(item, state), /变更/)
})

test('single run scope includes the exact chapter set, projected service hosts, sample destinations and rate ceiling', () => {
  const item = task()
  const grant = scopedApproval(item, [1, 3], state)
  assert.throws(() => grant.check(item, state), /变更/)
  grant.chat(state)
  grant.speech(quote)
  const notice = grant.seal(plan)
  for (const detail of [
    '1、3',
    'chat.invalid',
    'voice.invalid',
    '已绑定样音',
    '0.1 元',
    '0.15 元',
    '1 元',
  ])
    assert.ok(notice.includes(detail))
  grant.check(item, state)
  grant.chat(state)
  grant.speech(quote)
  assert.throws(() => grant.check({ ...item }, state), /变更/)
  assert.throws(() => grant.chat({ ...state, chat: { url: 'https://other.invalid' } }), /变更/)
  assert.throws(() => grant.speech({ ...quote, hosts: ['other.invalid'] }), /变更/)
  assert.throws(() => grant.speech({ ...quote, referenceHosts: ['other.invalid'] }), /变更/)
  assert.throws(
    () => grant.speech({ ...quote, routes: [{ ...quote.routes[0], model: 'two' }] }),
    /变更/,
  )
  assert.throws(() => grant.check(item, { ...state, revision: 8 }), /变更/)
  assert.throws(() => grant.check(item, { ...state, limit: 4 }), /变更/)
  item.chapter = 2
  assert.throws(() => grant.check(item, state), /变更/)
  item.chapter = 3
  grant.check(item, state)
  item.limit = 5
  assert.throws(() => grant.check(item, state), /变更/)
  item.limit = 1
  item.spent = 1000001
  assert.throws(() => grant.check(item, state), /超出/)
})

test('over-budget, unplanned text, rate and reference changes cannot use a blanket approval', () => {
  for (const limit of [0, NaN, Infinity, 0.0000001])
    assert.throws(() => scopedApproval({ ...task(), limit }, [1, 3], state), /上限/)
  assert.throws(() => scopedApproval(task(), [1, 3], state).seal({ ...plan, total: 1 }), /本批/)
  assert.throws(
    () => scopedApproval(task(), [1, 3], { ...state, usage: { spend: 2.99 } }).seal(plan),
    /今日/,
  )
  const grant = scopedApproval(task(), [1, 3], state)
  grant.speech({ ...quote, referenceHosts: [] })
  grant.seal(plan)
  assert.throws(() => grant.chat(state), /变更/)
  assert.throws(() => grant.speech(quote), /变更/)
})

test('batch actions keep every mode reachable once, with three direct choices by default', () => {
  const modes = ['analyze', 'automatic', 'direct', 'script', 'reviewed', 'solo', 'translate']
  const normal = availableActions({})
  assert.deepEqual(normal.main, modes.slice(0, 3))
  assert.deepEqual(normal.more, modes.slice(3))
  assert.deepEqual(availableActions({ reviewed: true }).main, ['reviewed'])
  assert.deepEqual(availableActions({ direct: true }).main, ['direct'])
  assert.ok(availableActions({ solo: true }).main.includes('solo'))
  for (const solo of [false, true]) {
    for (const trial of [false, true]) {
      for (const direct of [false, true]) {
        const { main, more } = availableActions({ solo, trial, direct })
        assert.deepEqual(
          [...main, ...more].sort(),
          modes.filter((key) => !trial || key !== 'analyze').sort(),
        )
      }
    }
    const listen = availableActions({ follow: true, solo })
    assert.deepEqual(listen.main.sort(), ['direct', 'script', 'solo'])
    assert.equal(listen.more.length, 0)
  }
})

test('proofreading carries only selected chapters, without crossing samples or failed jobs', () => {
  assert.deepEqual(scriptScope({ ...task(), scriptOnly: true }), {
    book: 7,
    count: 2,
    range: '1，3',
    last: 3,
  })
  assert.equal(scriptScope({ ...task(), scriptOnly: true, trial: true }), null)
  assert.equal(scriptScope({ ...task(), scriptOnly: true, failed: { 1: 'failure' } }), null)
  assert.equal(scriptScope(task()), null)
  const statuses = [
    { total: 4, recorded: 4 },
    { total: 0, recorded: 0 },
    { total: 6, recorded: 1 },
  ]
  assert.equal(chapterDone(statuses[1]), false)
  assert.equal(selectedSummary([2], statuses, true), '第 2 章 · 保留已有录音')
  assert.equal(selectedSummary([1, 2], statuses, true), '第 1–2 章 · 已配齐 1 章 · 保留已有录音')
  assert.equal(selectedSummary([1, 3], statuses, true), '已选 2 章 · 已配齐 1 章 · 保留已有录音')
  assert.equal(
    selectedSummary([1, 3], statuses),
    '已选 2 章 · 已分句 2 章 · 已配齐 1 章 · 待配 1 章',
  )
  const queue = []
  for (const extra of [{ reviewed: true }, { batchApproval: false }, {}])
    enqueue(queue, { ...task(), spent: 0, ...extra })
  assert.equal(queue.length, 3)
  assert.equal(kindName(queue[0]), '按校对稿配音')
})

test('a 1350-voice catalogue is lazy, paged, searchable by name or id, and never changes an ID on filtering', () => {
  const voices = Array.from({ length: 1350 }, (_, i) => ({
    id: 'ID' + i,
    name: '演员' + i,
    personal: i % 2 === 1,
  }))
  updateVoiceLabels({ voices })
  const rows = voices.map((v) => ({ voice: '在线 · ' + v.id, label: voiceLabel(v.id) }))
  const id = rows.at(-1).voice
  const first = voicePage(rows, id)
  assert.equal(first.choices.length, 49)
  assert.equal(first.choices[0].voice, id)
  assert.equal(first.pages, 29)
  assert.equal(voicePage(rows, id, '演员1349').total, 1)
  assert.equal(voicePage(rows, id, 'id1349').total, 1)
  assert.equal(voicePage(rows, id, '', 0, 'public').total, 675)
  assert.equal(voicePage(rows, id, '', 0, 'private').total, 675)
  assert.equal(voicePage(rows, id, '不存在').choices[0].voice, id)
  let builds = 0
  const label = { before() {} }
  const select = {
    closest: () => label,
    replaceChildren(...items) {
      this.options = items
    },
  }
  const controls = { children: Array.from({ length: 5 }, () => ({ value: '' })) }
  const old = globalThis.document,
    Option = globalThis.Option
  try {
    globalThis.document = { createElement: () => controls }
    globalThis.Option = class {
      constructor(text, value) {
        this.text = text
        this.value = value
      }
    }
    const show = productionVoice(
      select,
      () => {
        builds++
        return rows.map((v) => v.voice)
      },
      id,
    )
    show(false)
    assert.equal(builds, 0)
    show(true)
    assert.equal(select.value, id)
    assert.equal(select.options.length, 49)
    show(false)
    show(true)
    assert.equal(builds, 1)
    controls.children[0].value = '演员1210'
    controls.children[0].oninput()
    assert.equal(select.options.length, 2)
    assert.equal(select.value, id)
    assert.equal(select.options[1].value, '在线 · ID1210')
  } finally {
    globalThis.document = old
    globalThis.Option = Option
    updateVoiceLabels({})
  }
})
