import { test } from 'node:test'
import assert from 'node:assert/strict'
import {
  parseRules,
  dictionary,
  setProfile,
  resolveActor,
  autoVoices,
  castLibrary,
  visibleProfiles,
} from '../ui/cast-library.mjs'
import { pronounce } from '../ui/casting.mjs'

const first = { id: 2, series: '雨夜', volume: 1 },
  second = { ...first, id: 3, volume: 2 },
  other = { id: 4 }
const initial = () => ({
  profiles: [],
  bindings: [{ book: 2, role: '阿云', voice: '本机', locked: true }],
  seriesRules: [],
  lexicon: {},
  global: [],
})
const actor = { role: '云枫', aliases: ['阿云'], voice: '在线 · 风', profileId: 'route-A' }
test('book exceptions and aliases take precedence, new volumes inherit a series voice with provider', () => {
  const state = setProfile(initial(), first, actor)
  assert.equal(resolveActor(state, first, '阿云').voice, '本机')
  assert.equal(resolveActor(state, second, '阿云').profileId, 'route-A')
  assert.equal(resolveActor(state, other, '阿云').voice, undefined)
  assert.throws(() => setProfile(state, second, { role: '云海', aliases: ['阿云'] }), /多个角色/)
  const unified = setProfile(state, second, actor, [first, second], true)
  assert.equal(resolveActor(unified, first, '阿云').voice, actor.voice)
  assert.equal(state.bindings.length, 1)
})
test('volume-only actor notes override the matching series profile and remain local to this volume', () => {
  const shared = setProfile(initial(), first, actor)
  const state = setProfile(
    shared,
    { id: first.id },
    { role: '云枫', voice: '独立', identity: '少年', aliases: ['小枫'] },
  )
  assert.equal(resolveActor(state, first, '小枫').voice, '独立')
  assert.equal(resolveActor(state, second, '云枫').voice, actor.voice)
  assert.deepEqual(
    visibleProfiles(state.profiles, first).map((a) => a.identity),
    ['少年'],
  )
})
test('three dictionary layers use longest direct substitution, local precedence and a global manual override', () => {
  const state = {
    ...initial(),
    lexicon: { 2: parseRules('行舟=航舟\n柳=留') },
    seriesRules: [{ series: first.series, rules: parseRules('行舟=行船\n蓑=梭') }],
    global: parseRules('行=形\n留=六\n蓑=错'),
  }
  assert.equal(pronounce('柳蓑行舟', dictionary(state, first)), '留梭航舟')
  assert.equal(pronounce('柳蓑行舟', dictionary(state, second)), '柳梭行船')
  assert.equal(pronounce('柳蓑行舟', dictionary(state, first, true)), '柳错形舟')
  assert.throws(() => parseRules('柳=留\n柳=流'), /重复/)
  assert.throws(
    () => parseRules(Array.from({ length: 201 }, (_, i) => i + '=读音').join('\n')),
    /200/,
  )
})
test('automatic local voices avoid already assigned characters and respect series aliases', () => {
  const state = setProfile(initial(), first, { ...actor, voice: '男一', priority: '主角' })
  assert.deepEqual(
    autoVoices(
      state,
      { book: second, cues: [{ role: '阿云' }, { role: '小白' }, { role: '小白' }] },
      ['男一', '女一', '在线 · 云'],
    ),
    [{ book: 3, role: '小白', voice: '女一' }],
  )
})
test('legacy settings are migrated only after durable commit and serialized changes do not lose other roles', async () => {
  let disk = {},
    failed = true
  const prefs = { ...initial() }
  const lib = castLibrary({
    prefs,
    call: async (_, p) => {
      if (p.data) {
        if (failed) throw Error('不可写')
        disk = p.data
      }
      return disk
    },
    savePrefs: async () => {},
  })
  await assert.rejects(lib.load(), /不可写/)
  assert.equal(prefs.bindings.length, 1)
  failed = false
  await lib.load()
  assert.equal(prefs.bindings, undefined)
  await Promise.all([
    lib.bind(first, '旁白', { voice: '云' }),
    lib.bind(second, '小舟', { voice: '雨' }),
  ])
  assert.equal(disk.bindings.length, 3)
})
