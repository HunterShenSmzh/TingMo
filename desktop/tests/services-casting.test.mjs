import { test } from 'node:test'
import assert from 'node:assert/strict'
import { serviceFixture } from './services-fixture.mjs'
import { matchVoices, describeActor, assignPublic, voiceContext } from '../ui/services-casting.mjs'
import { briefRequest, briefs, policy } from '../shell/services-casting.cjs'

const speech = {
  url: 'https://api.moss.cn/v1/audio/speech',
  auth: 'Bearer',
  protocol: 'moss',
  model: 'moss-tts-2.0-pro-preview',
  price: 0.2,
  designPrice: 1,
  voices: ['preset'],
}
const chat = {
  url: 'https://language.example.invalid/v1/chat/completions',
  auth: 'Bearer',
  protocol: 'openai',
  model: 'fixture',
  price: 1,
  outputPrice: 2,
}
const description = '标准普通话，音调自然，吐字清晰，音色干净，语速适中。'
const book = { id: 23, series: '虚构系列' }
const role = '读者甲'
const cue = { id: 801, text: '一段仅用于拟写声线的场景文字。', role, language: 'Chinese' }
const people = [
  {
    id: 'public1',
    characteristics: { name: '清澈', gender: 'female', age_range: 'adult', tone: '清亮' },
  },
  {
    id: 'public2',
    name: '沉稳',
    gender: 'male',
    age_range: 'middle',
    voice_tags: [{ label_zh: '磁性' }],
  },
  { id: 'ignore', personal: true },
  { id: 'pending', status: 'PENDING' },
]
async function setup(
  t,
  { strategy = {}, reply, profiles = [], cues = [cue], withChat = true } = {},
) {
  let count = 0
  const { api, requests, open } = await serviceFixture(t, (req) => {
    if (reply) return reply(req)
    if (req.path.endsWith('/public')) return Response.json({ data: people })
    if (req.path.endsWith('/completions')) {
      const roles = JSON.parse(req.body.messages.at(-1).content).roles
      return Response.json({
        choices: [
          {
            message: { content: JSON.stringify({ voices: roles.map((r) => [r.id, description]) }) },
          },
        ],
        usage: { prompt_tokens: 10, completion_tokens: 8 },
      })
    }
    if (req.path.endsWith('/generations'))
      return Response.json({ status: 'SUCCESS', voice_id: 'private' + ++count })
    throw new Error()
  })
  const call = (op, params = {}) => api.call({ op, ...params })
  const refresh = () => call('state')
  const select = async (config) =>
    call('voicePolicy', {
      revision: (await refresh()).revision,
      config: { ...policy(), mode: 'design', ...config },
    })
  await call('save', { kind: 'speech', config: speech, key: 'mock-voice', revision: 0 })
  if (withChat) await call('save', { kind: 'chat', config: chat, key: 'mock-chat', revision: 1 })
  await select(strategy)
  const data = { book, cues, chapter: 1 }
  const holds = [],
    actors = [...profiles]
  const task = { batchId: 'batch-A', auto: true }
  const deps = { refresh, call, ask: async () => true, yuan: String, review: async () => true }
  const options = {
    data,
    task,
    actors,
    resolve: (b, name) =>
      actors.find((a) => a.role === name || a.aliases?.includes(name)) || { role: name },
    bind: async (b, name, binding) => {
      const prior = actors.find((a) => a.role === name)
      if (prior) Object.assign(prior, binding)
      else actors.push({ role: name, ...binding })
    },
    reserve: async (n) => {
      holds.push(n)
    },
    checkpoint: async () => {},
    stopped: () => false,
  }
  const run = (changes = {}) => matchVoices({ ...deps, ...changes }, options)
  return { requests, open, call, refresh, select, data, deps, options, run, actors, holds, task }
}
test('voice contexts sample at most four neighboring passages and strictly reject invalid IDs or model-selected voices', () => {
  const roleInfo = { role, priority: '配角', aliases: ['甲'] }
  const cues = Array.from({ length: 11 }, (_, i) => ({
    ...cue,
    id: i + 1,
    role: i % 2 ? '甲' : role,
    language: i < 4 ? 'Chinese' : 'Japanese',
  }))
  const row = voiceContext(roleInfo, cues)
  assert.equal(row.part, '配角')
  assert.equal(row.language, 'Japanese')
  assert.equal(row.excerpts.length, 4)
  const { roles } = briefRequest(chat, { roles: [row, { ...row, name: '另一个角色' }] })
  for (const result of [
    [1, description],
    [[1, description]],
    [
      [1, description],
      [1, description],
    ],
    [
      [1, description],
      [3, description],
    ],
    [
      [1, '太短'],
      [2, description],
    ],
    [
      [1, description, 'id'],
      [2, description],
    ],
  ])
    assert.throws(() => briefs(JSON.stringify({ voices: result }), roles))
  assert.deepEqual(
    briefs(
      JSON.stringify({
        voices: [
          [2, description],
          [1, description],
        ],
      }),
      roles,
    ),
    [
      { id: 1, brief: description },
      { id: 2, brief: description },
    ],
  )
  assert.throws(() => briefRequest(chat, { roles: Array(7).fill(row) }))
  assert.throws(() => policy({ ...policy(), limit: 51 }))
})
test('manual voice writing requires consent, transmits no route or accounting fields, and debits returned usage only', async (t) => {
  const { data, deps, requests, call } = await setup(t)
  const actor = { role, voice: 'blockedVoice', profileId: 'blockedAccount', identity: '档案' }
  assert.equal(await describeActor({ ...deps, ask: async () => false }, { data, role, actor }), '')
  assert.equal(requests.length, 0)
  assert.equal(await describeActor(deps, { data, role, actor }), description)
  assert.equal(requests.length, 1)
  const body = JSON.stringify(requests[0].body)
  assert.ok(body.includes(cue.text) && !body.includes('blocked') && !body.includes(book.series))
  const usage = await call('usage', { kind: 'brief' })
  assert.equal(usage.totals.input, 10)
  assert.equal(usage.totals.output, 8)
  assert.equal(usage.rows[0].book, 23)
})
test('MOSS selection skips existing or recorded roles, uses aliases, and excludes private and reserved voices', async (t) => {
  const { run, requests, actors, refresh } = await setup(t, {
    strategy: { mode: 'public' },
    profiles: [
      { role: '已占用', voice: '在线 · public1' },
      { role, aliases: ['甲'], style: '磁性' },
    ],
    cues: [
      cue,
      { ...cue, role: '甲' },
      { ...cue, role: '已有录音', current: 'take' },
      { ...cue, role: '已占用' },
    ],
  })
  assert.equal(await run(), true)
  assert.equal(actors[1].voice, '在线 · public2')
  assert.equal(actors.length, 2)
  assert.equal(requests.length, 1)
  assert.equal(requests[0].method, 'GET')
  assert.equal(requests[0].query.get('language'), 'zh-CN')
  assert.deepEqual((await refresh()).speech.voices, ['preset', 'public2'])
  assert.equal(await run(), true)
  assert.equal(requests.length, 1)
  assert.throws(() => assignPublic([{ role }], people, ['public1', 'public2']), /不足/)
})
test('MOSS paid role design uses reviewed briefs and stock text, preserves its batch cap and never auto-retries a completed creation', async (t) => {
  const { run, requests, actors, call, task, holds, data, options } = await setup(t, {
    strategy: { limit: 1 },
    profiles: [{ role, priority: '主角' }],
  })
  assert.equal(
    await run({
      review: async ({ batch }) => {
        batch[0].brief = description + '声音平和。'
        return true
      },
    }),
    true,
  )
  assert.equal(requests.length, 2)
  const body = requests[1].body
  assert.equal(body.instruction, description + '声音平和。')
  assert.equal(body.create_voice, true)
  assert.ok(
    !JSON.stringify(body).includes(role) &&
      !JSON.stringify(body).includes(cue.text) &&
      !JSON.stringify(body).includes('batch-A'),
  )
  assert.ok(body.input.length <= 80)
  assert.equal(actors[0].voice, '在线 · private1')
  assert.equal(actors[0].brief, body.instruction)
  assert.equal(task.voiceMatch.created, 1)
  assert.equal(holds.length, 2)
  assert.equal((await call('usage', { kind: 'design', batchId: task.batchId })).totals.calls, 1)
  actors[0].voice = ''
  assert.equal(await run(), true)
  assert.equal(requests.length, 2)
  data.chapter++
  const next = '角色乙'
  data.cues = [{ ...cue, role: next }]
  options.actors.push({ role: next, priority: '主角' })
  await assert.rejects(run(), /上限/)
  assert.equal(requests.length, 2)
})
test('disabled, manual, user cancellation, and paused queues do not start paid voice requests', async (t) => {
  const { run, select, requests, actors } = await setup(t, {
    strategy: { mode: 'off' },
    profiles: [{ role, priority: '主角', brief: description }],
  })
  assert.equal(await run(), true)
  await select({ mode: 'manual' })
  await assert.rejects(run(), /手动选声/)
  await select({ mode: 'design' })
  assert.equal(await run({ review: async () => false }), false)
  assert.equal(actors[0].voice, undefined)
  assert.equal(requests.length, 0)
})
test('reviewed manual roles use public matching while other manual work still pauses', async (t) => {
  const { run, task, actors, requests, holds } = await setup(t, { strategy: { mode: 'manual' } })
  await assert.rejects(run(), /手动选声/)
  assert.equal(requests.length, 0)
  task.reviewed = true
  const notices = []
  assert.equal(
    await run({
      ask: async (_, text) => {
        notices.push(text)
        return true
      },
    }),
    true,
  )
  assert.match(notices.join(''), /按校对稿配音/)
  assert.match(actors[0].voice, /public/)
  assert.deepEqual(holds, [])
})

test('missing model skips only roles needing a generated brief and leaves room for written briefs', async (t) => {
  const second = '有描述'
  const { run, actors, task, requests, holds } = await setup(t, {
    withChat: false,
    strategy: { limit: 1 },
    profiles: [
      { role, priority: '主角' },
      { role: second, priority: '主角', brief: description },
    ],
    cues: [cue, { ...cue, id: 802, role: second }],
  })
  const notices = []
  assert.equal(
    await run({
      ask: async (_, text) => {
        notices.push(text)
        return true
      },
    }),
    true,
  )
  assert.match(notices.join(''), /未配置可用的文字模型/)
  assert.match(actors[0].voice, /public/)
  assert.match(actors[1].voice, /private/)
  assert.equal(task.voiceMatch.created, 1)
  assert.equal(task.voiceMatch.skipped || 0, 0)
  assert.equal(requests.length, 2)
  assert.equal(holds.length, 1)
})

const badReply = (req) => {
  if (req.path.endsWith('/public')) return Response.json({ data: people })
  assert.ok(req.path.endsWith('/completions'))
  return Response.json({
    choices: [{ message: { content: '{"voices":[[1,"太短"]]}' } }],
    usage: { prompt_tokens: 10, completion_tokens: 8 },
  })
}
test('invalid model content consumes its paid slot once, even when public matching is declined and resumed', async (t) => {
  const { run, task, options, requests, holds, actors, data, call } = await setup(t, {
    reply: badReply,
    strategy: { limit: 1 },
    profiles: [{ role, priority: '主角' }],
  })
  let saved
  options.checkpoint = async () => {
    saved = structuredClone(task.voiceMatch)
  }
  assert.equal(await run({ ask: async (_, text) => !text.includes('声音描述不完整') }), false)
  assert.equal(requests.length, 1)
  assert.equal(saved.skipped, 1)
  assert.equal(saved.created, 0)
  assert.equal(actors[0].voice, undefined)
  assert.equal((await call('usage', { kind: 'brief' })).totals.input, 10)
  task.voiceMatch = saved
  assert.equal(await run(), true)
  assert.match(actors[0].voice, /public/)
  assert.equal(holds.length, 1)
  assert.equal(requests.length, 2)
  assert.equal(requests[1].method, 'GET')
  data.chapter++
  actors.push({ role: '下章角色', priority: '主角' })
  data.cues = [{ ...cue, role: '下章角色' }]
  await assert.rejects(run(), /上限/)
  assert.equal(requests.length, 2)
})

test('malformed briefs preserve written designs, exclude reserved voices and reuse one public roster', async (t) => {
  const { run, requests, task, actors, holds } = await setup(t, {
    strategy: { limit: 2 },
    reply: (req) =>
      req.path.endsWith('/generations')
        ? Response.json({ status: 'SUCCESS', voice_id: 'written1' })
        : badReply(req),
    profiles: [
      { role, priority: '主角' },
      { role: '保留设计', priority: '主角', brief: description },
      { role: '普通客串', priority: '客串' },
    ],
    cues: [cue, { ...cue, role: '保留设计', id: 802 }, { ...cue, role: '普通客串', id: 803 }],
  })
  task.reviewed = true
  let designs
  assert.equal(
    await run({
      review: async ({ batch }) => {
        designs = batch
        return true
      },
    }),
    true,
  )
  assert.deepEqual(
    designs.map((e) => e.actor.role),
    ['保留设计'],
  )
  assert.equal(actors[1].brief, description)
  assert.equal(actors[1].voice, '在线 · written1')
  assert.deepEqual(
    new Set([actors[0].voice, actors[2].voice]),
    new Set(['在线 · public1', '在线 · public2']),
  )
  assert.equal(holds.length, 2)
  assert.equal(task.voiceMatch.skipped, 1)
  assert.equal(task.voiceMatch.created, 1)
  assert.equal(requests.filter((r) => r.path.endsWith('/public')).length, 1)
  const body = requests.find((r) => r.path.endsWith('/completions')).body
  assert.equal(JSON.stringify(body).includes('allowPublicFallback'), false)
})

test('only invalid automatic brief content can fall back, never manual writing, cancellation, budgets or transport failures', async (t) => {
  const { run, requests, options, task, data, deps } = await setup(t, {
    reply: badReply,
    profiles: [{ role, priority: '主角' }],
  })
  await assert.rejects(describeActor(deps, { data, role, actor: { role } }), /声音描述缺失/)
  assert.equal(await run({ ask: async () => false }), false)
  options.reserve = async () => {
    throw Error('预算不足')
  }
  await assert.rejects(run(), /预算不足/)
  assert.equal(requests.length, 1)
  assert.equal(task.voiceMatch.skipped, undefined)
  const offline = await setup(t, {
    reply: () => new Response('声音描述缺失', { status: 503 }),
    profiles: [{ role, priority: '主角' }],
  })
  await assert.rejects(offline.run())
  assert.equal(offline.requests.length, 1)
  assert.equal(offline.task.voiceMatch.skipped, undefined)
  assert.equal(offline.actors[0].voice, undefined)
})

test('an uncertain design blocks fallback and duplicate creation for the same series in another volume', async (t) => {
  const { run, requests, data, select } = await setup(t, {
    profiles: [{ role, priority: '主角', brief: description }],
    reply: () => new Response('do not disclose', { status: 503 }),
  })
  await assert.rejects(run(), /待确认/)
  data.book = { ...book, id: 24 }
  await select({ mode: 'public' })
  await assert.rejects(run(), /待核对/)
  assert.equal(requests.length, 1)
})
test('voice tiers prefer manual rank, split groups above six, and can send excess roles to the public pool', async (t) => {
  const names = Array.from({ length: 8 }, (_, i) => '配音' + i)
  const { run, requests, actors } = await setup(t, {
    strategy: { limit: 7, overflow: 'public' },
    profiles: names.map((role) => ({ role, priority: '主角' })),
    cues: names.map((role, i) => ({ ...cue, role, id: i + 1 })),
  })
  assert.equal(await run(), true)
  const sizes = requests
    .filter((r) => r.path.endsWith('/completions'))
    .map((r) => JSON.parse(r.body.messages.at(-1).content).roles.length)
  assert.deepEqual(sizes, [6, 1])
  assert.equal(requests.filter((r) => r.path.endsWith('/generations')).length, 7)
  assert.ok(actors.at(-1).voice.includes('public'))
  assert.equal(new Set(actors.map((a) => a.voice)).size, 8)
})
