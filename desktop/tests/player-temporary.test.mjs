import assert from 'node:assert/strict'
import test from 'node:test'
import { listeningJournal } from '../ui/player-log.mjs'
import { encodeWave } from '../ui/pcm.mjs'
import { pitchWave, temporaryPitch } from '../ui/player-pitch.mjs'
import { excerpt, filteredExcerpt } from '../ui/reader-selection.mjs'
import { updateVoiceLabels } from '../ui/voice-labels.mjs'
import {
  directVoice,
  pageCues,
  readerChoices,
  selectionCues,
  moveSpoken,
  spokenStart,
  spokenStep,
  temporaryReader,
  temporarySpeed,
} from '../ui/player-temporary.mjs'

const local = '本地测试',
  online = '在线 · 测试'
function setup() {
  const prefs = { temporaryVoice: '', voice: online, rate: 2 }
  const state = { revision: 1, limit: 20, approved: true, requests: [], questions: [], plans: [] }
  const services = {
    routes: () => state.routes ?? [],
    async refresh() {},
    estimate(lines) {
      if (lines.length) state.plans.push(lines)
      return {
        revision: state.revision,
        cost: 1,
        limit: state.limit,
        used: 2,
        host: 'audio.example',
        characters: lines.reduce((n, c) => n + c.text.length, 0),
      }
    },
  }
  const read = temporaryReader({
    prefs,
    voices: () => [online, local],
    services,
    ask: async (...args) => {
      state.questions.push(args)
      return state.approved
    },
    call: async (action, params) => {
      assert.equal(action, 'speak')
      state.requests.push(params)
      if (state.render) return state.render()
      return new Uint8Array([1])
    },
  })
  const data = {
    cues: [
      { id: 1, text: '海风。', speech: '别的台词', role: '人物' },
      { id: 2, text: '夜色。', current: 'done' },
      { id: 3, text: '船笛。' },
    ],
  }
  return { data, read, state, prefs }
}

test('temporary narration defaults to an installed local voice, skips writes and reads only the original', async () => {
  const { data, read, state, prefs } = setup()
  assert.equal(directVoice(prefs, [online]), '')
  assert.equal(directVoice(prefs, [online, local]), local)
  await read(data.cues[0], data)
  assert.deepEqual(state.requests, [
    { text: '海风。', voice: local, rate: 2, volume: 100, skipCache: true },
  ])
  assert.equal(state.questions.length, 0)
  assert.equal(data.cues[0].current, undefined)
  assert.equal(data.cues[0].speech, '别的台词')
})

test('临时朗读按音色库显示公用或私有名称，保留独立档案和原始音色 ID', () => {
  const service = '在线 · sea-42'
  updateVoiceLabels({ voices: [{ id: 'sea-42', personal: true, name: '海风' }] })
  try {
    const choices = readerChoices(
      [local, service],
      [{ id: 'alt', label: '备用', voices: [service] }],
    )
    assert.deepEqual(choices.at(-1), {
      voice: service,
      profileId: 'alt',
      label: '备用 · 私有 · 海风',
    })
    assert.equal(choices[2].label, '私有 · 海风')
    assert.equal(choices[1].label, local)
  } finally {
    updateVoiceLabels(null)
  }
})

test('online consent covers only the remaining unrecorded original lines, once per cue', async () => {
  const { data, read, state, prefs } = setup()
  prefs.temporaryVoice = online
  await read(data.cues[0], data)
  await read(data.cues[2], data)
  assert.equal(state.questions.length, 1)
  assert.match(state.questions[0][1], /audio\.example/)
  assert.deepEqual(
    state.plans[0].map((c) => c.text),
    ['海风。', '船笛。'],
  )
  assert.equal(state.requests[0].serviceRevision, 1)
  await read(data.cues[0], data)
  assert.equal(state.questions.length, 1)
  assert.equal(state.requests.length, 2)
  state.revision++
  await read(data.cues[2], data)
  assert.equal(state.questions.length, 2)
  assert.equal(state.requests.at(-1).serviceRevision, 2)
  await read(data.cues[2], { ...data })
  assert.equal(state.questions.length, 3)
})

test('cancelled, superseded or over-budget temporary requests do not submit speech', async () => {
  const { data, read, state, prefs } = setup()
  prefs.temporaryVoice = online
  state.approved = false
  assert.equal(await read(data.cues[0], data), null)
  state.approved = true
  assert.equal(await read(data.cues[0], data, () => true), null)
  state.limit = 2
  await assert.rejects(read(data.cues[0], data), /限额/)
  assert.equal(state.requests.length, 0)
})

test('selection chunks preserve Unicode boundaries, exact requested text and one explicit online approval', async () => {
  const { read, state, prefs } = setup()
  const text = '海'.repeat(799) + '𠀀' + '风'.repeat(400) + '。' + '天'.repeat(600)
  const cues = selectionCues({ text }, '')
  assert.equal(cues.map((c) => c.text).join(''), text)
  assert.ok(cues.every((c) => c.text.length <= 800 && !/[\uD800-\uDBFF]$/.test(c.text)))
  assert.deepEqual(selectionCues({ start: 1, end: 3 }, '夜风起。'), [
    { id: 1, text: '风起', steps: [{ end: 2, offset: 1, until: 3 }] },
  ])
  assert.throws(() => selectionCues({ text: ' ' }, ''), /选择/)
  prefs.temporaryVoice = online
  const section = { selection: true, cues }
  for (const cue of cues) await read(cue, section)
  assert.equal(state.questions.length, 1)
  assert.match(state.questions[0][0], /选文/)
  assert.equal(state.requests.map((c) => c.text).join(''), text)
})

test('page narration starts at the visible offset, groups short phrases, skips annotations and uses filtered prose', async () => {
  const data = {
    body: '晨光落在潮水上。无声。远处响起汽笛。\n风起。',
    offset: 2,
    cues: [
      {
        start: 0,
        end: 8,
        text: '晨光落在潮水上。',
        speech: '不读台本',
        current: 'already recorded',
      },
      { start: 8, end: 11, text: '无声。', voiceText: '' },
      { start: 11, end: 18, text: '远处响起汽笛。', voiceText: '远方响起汽笛。' },
      { start: 19, end: 22, text: '风起。' },
    ],
  }
  const result = await pageCues(data, 200)
  assert.deepEqual(
    result.map((c) => c.text),
    ['落在潮水上。远方响起汽笛。', '风起。'],
  )
  assert.deepEqual(spokenStep(result[0], 0, 10), { index: 0, offset: 2, until: 8, end: 6 })
  assert.deepEqual(spokenStep(result[0], 9, 10), { index: 2, offset: 11, until: 18, end: 13 })
  assert.equal(spokenStep(result[0], 10, 10).offset, 11)
  assert.equal(result[1].steps[0].offset, 19)
  data.offset = 13
  const partial = await pageCues(data, 200, async (text) => {
    assert.equal(text, '响起汽笛。')
    return '响起船笛。'
  })
  assert.equal(partial[0].text, '响起船笛。')
  assert.equal(partial[0].steps[0].offset, 13)
  data.offset = data.body.length
  await assert.rejects(pageCues(data, 200), /没有可朗读/)
})

test('从本页朗读一段多句无需拆请求，句内跳转与净化对齐原文偏移', async () => {
  const body = '前文。🌊开船！到了？'
  const data = { body, offset: 0, cues: [{ text: body, start: 0, end: body.length }] }
  const [part, ...other] = await pageCues(data, 200)
  assert.equal(other.length, 0)
  assert.equal(part.steps.length, 3)
  assert.equal(spokenStep(part, spokenStart(part, 1, 10), 10), part.steps[1])
  assert.deepEqual(
    part.steps.map((s) => body.slice(s.offset, s.until)),
    ['前文。', '🌊开船！', '到了？'],
  )
  data.offset = 3
  data.cues[0].voiceText = '前文。开船！到了？'
  const [clean] = await pageCues(data, 200, async () => ({
    text: '开船！到了？',
    source: [2, 3, 4, 5, 6, 7, 8],
  }))
  assert.deepEqual(
    clean.steps.map((s) => body.slice(s.offset, s.until)),
    ['开船！', '到了？'],
  )
  assert.deepEqual(moveSpoken([clean], 0, 1, -1), { index: 0, step: 0 })
})

test('选文逐句跟随，合并引号和连续标点，保留脚注和净化前的 UTF-16 锚点', () => {
  const left = '🌊风[2]起。  “雨呢？！”'
  const gap = '\n注释不读。\n'
  const right = '广告远帆。归航！'
  const body = left + gap + right
  const section = {
    book: { id: 1 },
    chapter: 2,
    body,
    cues: [
      { start: 0, end: left.length, text: left.replace('[2]', '   ') },
      { start: left.length + gap.length, end: body.length, text: right },
    ],
  }
  const value = excerpt(section, 2, body.length, true)
  assert.equal(value.spoken, '风   起。  “雨呢？！”\n' + right)
  const deleted = value.spoken.indexOf('广告')
  const text = value.spoken.replace('广告', '')
  const clean = filteredExcerpt(value, {
    text,
    source: Array.from({ length: text.length + 1 }, (_, i) => (i < deleted ? i : i + 2)),
  })
  const parts = selectionCues({ ...clean, text: clean.spoken }, body)
  assert.deepEqual(
    parts.map((cue) => cue.steps.map(({ offset, until }) => body.slice(offset, until))),
    [
      ['风[2]起。', '“雨呢？！”'],
      ['远帆。', '归航！'],
    ],
  )
  const when = spokenStart(parts[0], 1, 5)
  assert.equal(spokenStep(parts[0], when, 5).offset, body.indexOf('“'))
  assert.deepEqual(moveSpoken(parts, 1, 0, -1), { index: 0, step: 1 })
  assert.deepEqual(moveSpoken(parts, 0, 0, 1, true), { index: 1, step: 0 })
  assert.equal(filteredExcerpt(value, { text }).source, undefined)
})

test('选文分割保护代理对，英文小数点不断句，无定位依据时仍可切句', () => {
  const body = '前'.repeat(89) + '🌊末。3.5米. 已到岸。'
  const [part] = selectionCues({ start: 0, end: body.length }, body)
  assert.deepEqual(
    part.steps.map(({ offset, until }) => body.slice(offset, until)),
    ['前'.repeat(89) + '🌊', '末。', '3.5米.', '已到岸。'],
  )
  const [plain] = selectionCues({ text: '甲。乙。' }, '')
  assert.deepEqual(plain.steps, [{ end: 2 }, { end: 4 }])
  const [replaced] = selectionCues({ text: '海。', source: [1, 1, 2] }, '🌊')
  assert.deepEqual(replaced.steps, [{ end: 2, offset: 0, until: 2 }])
})

function wave(seconds = 1) {
  const sampleRate = 16000
  const channel = Float32Array.from(
    { length: sampleRate * seconds },
    (_, i) => Math.sin((2 * Math.PI * 200 * i) / sampleRate) * 0.6,
  )
  return encodeWave({ sampleRate, channels: [channel] })
}

test('本机临时音高升降保持总帧数、时长和原始波形，长文本中断后停止处理', async () => {
  const bytes = wave(2.5)
  const pristine = bytes.slice()
  for (const pitch of [0.5, 0.9, 1.2, 2]) {
    const adjusted = await pitchWave(bytes, pitch)
    assert.equal(adjusted.length, bytes.length)
    assert.deepEqual(adjusted.subarray(0, 44), bytes.subarray(0, 44))
    const samples = new Int16Array(adjusted.buffer, 44)
    const cycles = samples.reduce((n, v, i) => n + (v > 0 && samples[i - 1] <= 0 ? 1 : 0), 0)
    assert.ok(Math.abs(cycles / 2.5 - pitch * 200) <= 2)
    assert.deepEqual(bytes, pristine)
  }
  let calls = 0
  assert.equal(await pitchWave(bytes, 1.2, () => ++calls > 1), null)
  assert.equal(await pitchWave(bytes, 1), bytes)
  for (const value of [NaN, '1.5', Infinity, 0.4, 2.1]) {
    assert.equal(temporaryPitch({ temporaryPitch: value }), 1)
    assert.equal(await pitchWave(bytes, value), bytes)
  }
})

test('改变本机音高时重用原始朗读，不发起新请求或改变线上音频', async () => {
  const { data, read, prefs, state } = setup()
  const bytes = wave()
  state.render = () => bytes
  const cue = data.cues[0]
  assert.equal(await read(cue, data), bytes)
  prefs.temporaryPitch = 1.5
  assert.notDeepEqual(await read(cue, data), bytes)
  prefs.temporaryPitch = 1
  assert.equal(await read(cue, data), bytes)
  assert.equal(state.requests.length, 1)
  prefs.temporaryVoice = online
  prefs.temporaryPitch = 0.5
  assert.equal(await read(cue, data), bytes)
  assert.equal(state.requests.length, 2)
  assert.ok(state.requests.every((p) => p.skipCache && !('pitch' in p)))
})

test('page chunks and selections respect the requested UTF-16 length without splitting a surrogate pair', async () => {
  const text = '风'.repeat(39) + '𠀀' + '水'.repeat(50)
  const result = await pageCues(
    { body: text, offset: 0, cues: [{ start: 0, end: text.length, text }] },
    40,
  )
  assert.deepEqual(
    result.map((c) => c.steps[0].offset),
    [0, 39, 79],
  )
  assert.equal(result.map((c) => c.text).join(''), text)
  assert.deepEqual(
    selectionCues({ text }, '', 40).map((c) => c.text),
    result.map((c) => c.text),
  )
  assert.equal(temporarySpeed({ temporarySpeed: 1.75 }), 1.75)
  assert.equal(temporarySpeed({ temporarySpeed: Infinity }), 1)
})

test('temporary HTTP profile is pinned independently and its approval cannot be reused by a different endpoint', async () => {
  const { read, state, prefs, data } = setup()
  state.routes = [{ id: 'desk', label: '书桌', voices: [online], scope: 'v1' }]
  const choices = readerChoices([local, online], state.routes)
  assert.equal(choices.filter((c) => c.voice === online).length, 2)
  prefs.temporaryVoice = online
  prefs.temporaryProfile = 'desk'
  data.cues[0].voiceText = '风声。'
  await read(data.cues[0], data)
  assert.equal(state.requests[0].profileId, 'desk')
  assert.equal(state.requests[0].routeScope, 'v1')
  assert.equal(state.requests[0].text, '风声。')
  assert.equal(state.plans[0][0].profileId, 'desk')
  state.routes[0].scope = 'v2'
  await read(data.cues[2], data)
  assert.equal(state.requests[1].routeScope, 'v2')
  assert.equal(state.questions.length, 2)
  state.routes = []
  await assert.rejects(read(data.cues[0], data), /重新选择/)
  assert.equal(state.requests.length, 2)
})

test('clearing the grant requires fresh approval even for an unsent line, while silent references need no network', async () => {
  const { data, read, state, prefs } = setup()
  prefs.temporaryVoice = online
  await read(data.cues[0], data)
  read.revoke()
  await read(data.cues[2], data)
  assert.equal(state.questions.length, 2)
  const audio = await read({ text: '脚注', voiceText: '' }, data)
  assert.ok(audio.byteLength > 44)
  assert.equal(state.requests.length, 2)
})

test('sentence navigation seeks on the highlighting clock, including the last step of a previous paragraph', () => {
  const cues = [
    { text: '海风起。又是满月。', steps: [{ end: 4 }, { end: 9 }] },
    { text: '灯。', steps: [{ end: 2 }] },
  ]
  assert.equal(moveSpoken(cues, 0, 0, -1), null)
  assert.deepEqual(moveSpoken(cues, 0, 0, 1), { index: 0, step: 1 })
  assert.deepEqual(moveSpoken(cues, 0, 1, 1), { index: 1, step: 0 })
  assert.deepEqual(moveSpoken(cues, 1, 0, -1), { index: 0, step: 1 })
  assert.deepEqual(moveSpoken(cues, 1, 0, -1, true), { index: 0, step: 0 })
  assert.deepEqual(moveSpoken(cues, 0, 0, 1, true), { index: 1, step: 0 })
  assert.equal(moveSpoken(cues, 1, 0, 1), null)
  assert.deepEqual(moveSpoken([{ text: '风' }, { text: '雨' }], 1, 0, -1), { index: 0, step: 0 })
  const at = spokenStart(cues[0], 1, 10)
  assert.equal(at, 4.445)
  assert.equal(spokenStep(cues[0], at, 10), cues[0].steps[1])
  assert.equal(spokenStep(cues[0], at - 0.001, 10), cues[0].steps[0])
  assert.equal(spokenStart(cues[0], 0, 10), 0)
  assert.equal(spokenStart(cues[0], 1, NaN), 0)
})

test('temporary replay reuses a submitted request and a late response cannot repopulate a stopped session', async () => {
  const { data, read, state, prefs } = setup()
  prefs.temporaryVoice = online
  const first = data.cues[0]
  const bytes = new Uint8Array([5])
  let stale = false
  for (const stop of [false, true]) {
    read.revoke()
    stale = false
    const sent = Promise.withResolvers()
    const reply = Promise.withResolvers()
    state.render = () => {
      sent.resolve()
      return reply.promise
    }
    const request = read(first, data, () => stale)
    await sent.promise
    stale = true
    if (stop) read.revoke()
    state.render = null
    const again = read(first, data)
    reply.resolve(bytes)
    assert.equal(await request, null)
    if (stop) assert.notEqual(await again, bytes)
    else assert.equal(await again, bytes)
  }
  assert.equal(state.requests.length, 3)
  assert.equal(state.questions.length, 3)
})

test('temporary clips expire by count, memory, rate, book, chapter and filtered text', async () => {
  const { data, read, state, prefs } = setup()
  data.book = { id: 1 }
  data.chapter = 1
  const cues = Array.from({ length: 4 }, (_, i) => ({ id: i + 1, text: '浪花' + i }))
  for (const cue of cues) await read(cue, data)
  await read(cues[1], data)
  assert.equal(state.requests.length, 4)
  await read(cues[0], data)
  assert.equal(state.requests.length, 5)
  prefs.rate++
  await read(cues[0], data)
  data.chapter++
  await read(cues[0], data)
  data.book.id++
  await read(cues[0], data)
  cues[0].voiceText = '潮声'
  await read(cues[0], data)
  assert.equal(state.requests.length, 9)
  state.render = () => new Uint8Array(9 * 1024 * 1024)
  for (const i of [1, 2, 1]) await read(cues[i], data)
  assert.equal(state.requests.length, 12)
})

test('pausing before playback preserves the first history write, removing history resets deduplication', () => {
  const writes = []
  const journal = listeningJournal((row) => writes.push(row))
  const active = {
    needsHistory: true,
    started: false,
    position: { book: 7, chapter: 2, id: 3, version: null },
    media: { currentTime: 0.025 },
  }
  journal.remember(active, true)
  assert.deepEqual(writes, [])
  active.started = true
  journal.remember(active)
  journal.remember(active, true)
  assert.deepEqual(
    writes.map((p) => p.history),
    [true, false],
  )
  assert.equal(writes[0].ms, 25)
  journal.forget(99)
  journal.remember(active, true)
  assert.equal(writes.at(-1).history, false)
  journal.forget(7)
  journal.remember(active, true)
  assert.equal(writes.at(-1).history, true)
})
