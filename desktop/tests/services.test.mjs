import assert from 'node:assert/strict'
import test from 'node:test'
import { randomUUID } from 'node:crypto'
import { mkdir, mkdtemp, readFile, rmdir, unlink, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'
import { setTimeout as wait } from 'node:timers/promises'
import { Services, serviceTransport } from '../shell/services.cjs'
import { readLinkedKey } from '../shell/services-key.cjs'
import { decodeSpeech, speechRequest } from '../shell/services-audio.cjs'
import { waveInfo } from '../shell/recordings.cjs'
import { encodeWave } from '../ui/pcm.mjs'
import { reviewChanges, reviewEdits } from '../ui/services-review.mjs'
import { referenceWave, validateReferences } from '../ui/services-fish.mjs'

const wav = Buffer.from(encodeWave({ sampleRate: 24000, channels: [new Float32Array(2400)] }))
test('service transport respects proxy exclusions and never forwards local HTTP engines', () => {
  let selected
  const configure = (options) => {
    selected = options
  }
  assert.equal(serviceTransport({}, configure), globalThis.fetch)
  assert.equal(selected, undefined)
  const env = Object.freeze({ HTTPS_PROXY: 'http://127.0.0.1:8888', NO_PROXY: 'example.invalid' })
  assert.equal(serviceTransport(env, configure), globalThis.fetch)
  assert.equal(selected.https_proxy, env.HTTPS_PROXY)
  assert.equal(selected.http_proxy, undefined)
  assert.deepEqual(selected.no_proxy.split(','), [
    'example.invalid',
    'localhost',
    '127.0.0.1',
    '[::1]',
    '::1',
  ])
  const rejected = serviceTransport({ https_proxy: 'broken-settings' }, configure)
  assert.throws(() => rejected('https://example.invalid'), /代理配置/)
})
const fakeStorage = {
  isEncryptionAvailable: () => true,
  getSelectedStorageBackend: () => 'gnome_libsecret',
  encryptString: (s) => Buffer.from(s),
  decryptString: (bytes) => bytes.toString(),
}
const speech = {
  url: 'https://tts.example.invalid/v1/audio/speech',
  protocol: 'openai',
  model: 'fixture',
  voices: ['mist', 'rain'],
  auth: 'Bearer',
  price: 10,
  format: 'wav',
}
const line = { voice: '在线 · mist', text: '窗外𠀀。', rate: 1, volume: 100 }
const chat = {
  url: 'https://chat.example.invalid/v1/chat/completions',
  protocol: 'openai',
  model: 'test',
  auth: 'x-api-key',
  price: 2,
  outputPrice: 8,
}
const raw = [
  { id: 8, text: '小雨抬头说，', role: '旁白' },
  { id: 9, text: '“云散了！”', role: '对白' },
]
const roles = [
  { id: 8, role: '旁白', mood: '自然' },
  { id: 9, role: '小雨', mood: '温柔' },
]

const fishAccess = { protocol: 'fish', revision: 0, key: 'fish-example', confirmed: true }
const design = {
  ...fishAccess,
  op: 'fishDesign',
  brief: '温暖沉静的旁白',
  sample: '雨停了。',
  amount: 0.1,
}
const privateVoice = { _id: '1'.repeat(32), type: 'tts', visibility: 'private', state: 'trained' }

test('Fish design returns only preview audio; consent and the original account are required to save a signed private candidate', async (t) => {
  const { api, requests, state, file } = await fixture(t, ({ body }) => {
    if (body instanceof FormData) return Response.json({ ...privateVoice, state: 'training' })
    if (!body) return Response.json(privateVoice)
    return Response.json({
      candidates: ['signature-a', 'signature-b'].map((signature) => ({
        signature,
        audio_base64: wav.toString('base64'),
      })),
    })
  })
  await assert.rejects(api.call({ ...design, confirmed: false }), /确认/)
  await assert.rejects(api.call({ ...design, sample: '字'.repeat(151) }), /检查/)
  await assert.rejects(api.call({ ...design, brief: fishAccess.key }), /密钥/)
  await assert.rejects(api.call({ ...design, protocol: 'moss' }), /Fish/)
  await assert.rejects(api.call({ ...design, amount: 11 }), /上限/)
  assert.equal(requests.length, 0)
  const samples = await api.call(design)
  assert.deepEqual(Object.keys(samples).sort(), ['clips', 'ticket'])
  assert.deepEqual(samples.clips, [wav, wav])
  const first = requests[0]
  assert.ok(first.url === 'https://api.fish.audio/v1/voice-design')
  assert.ok(
    first.headers.model === 'voice-design-1' &&
      first.headers.Authorization === 'Bearer ' + fishAccess.key,
  )
  assert.equal(first.redirect, 'error')
  assert.deepEqual(first.body, { instruction: design.brief, reference_text: design.sample, n: 2 })
  const save = {
    ...fishAccess,
    op: 'fishCreate',
    mode: 'design',
    choice: 1,
    design: samples.ticket,
    submission: randomUUID(),
    title: '雨后',
    amount: 0.02,
  }
  await assert.rejects(api.call({ ...save, confirmed: false }), /确认/)
  await assert.rejects(api.call({ ...save, key: 'other-account' }), /账户/)
  await assert.rejects(api.call({ ...save, choice: 2 }), /候选/)
  assert.equal(requests.length, 1)
  assert.deepEqual(await api.call(save), { ready: false, id: privateVoice._id })
  const upload = requests[1]
  assert.ok(upload.url === 'https://api.fish.audio/model')
  assert.equal(upload.method, 'POST')
  assert.equal(upload.headers['Content-Type'], undefined)
  const body = upload.body
  assert.equal(body.get('title'), '雨后')
  assert.equal(body.get('visibility'), 'private')
  assert.equal(body.get('type'), 'tts')
  assert.equal(body.get('train_mode'), 'fast')
  assert.deepEqual(body.getAll('voice_design_signatures'), ['signature-b'])
  assert.deepEqual(Buffer.from(await body.get('voices').arrayBuffer()), wav)
  await assert.rejects(api.call(save), /重复/)
  assert.deepEqual(
    await api.call({ ...fishAccess, op: 'fishCheck', submission: save.submission }),
    { ready: true, id: privateVoice._id },
  )
  assert.ok(requests[2].method === 'GET' && requests[2].url.endsWith('/model/' + privateVoice._id))
  assert.equal(requests.length, 3)
  assert.equal((await state()).usage.spend, 0.12)
  assert.equal((await state()).usage.calls, 2)
  const stored = await readFile(file, 'utf8')
  assert.ok(
    ![fishAccess.key, save.title, design.sample, 'signature-b'].some((text) =>
      stored.includes(text),
    ),
  )
  await api.call({ op: 'fishDiscard', design: samples.ticket })
  await assert.rejects(api.call({ ...save, submission: randomUUID() }), /候选/)
})

test('Fish cloning enforces rights and exact PCM duration; a dropped POST can be checked by receipt without another upload', async (t) => {
  let receipt
  const { api, requests, state } = await fixture(t, ({ body }) => {
    if (body) {
      receipt = body.get('description')
      throw new Error('mock connection drop')
    }
    return Response.json({
      items: [
        { ...privateVoice, description: 'not-mine' },
        { ...privateVoice, description: receipt },
      ],
    })
  })
  const clone = {
    ...fishAccess,
    op: 'fishCreate',
    mode: 'clone',
    authorized: true,
    submission: randomUUID(),
    title: '晨曦',
    amount: 0,
    clips: [wav, wav],
  }
  await assert.rejects(api.call({ ...clone, authorized: false }), /授权/)
  await assert.rejects(api.call({ ...clone, clips: Array(21).fill(wav) }), /20/)
  await assert.rejects(api.call({ ...clone, clips: [new Uint8Array(1440046)] }), /30/)
  await assert.rejects(api.call({ ...clone, clips: [wav.subarray(0, 100)] }), /WAV/)
  await assert.rejects(
    api.call({
      ...clone,
      clips: [encodeWave({ sampleRate: 44100, channels: [new Float32Array(44100)] })],
    }),
    /格式/,
  )
  assert.equal(requests.length, 0)
  assert.deepEqual(await api.call(clone), { ready: false, uncertain: true })
  const body = requests[0].body
  assert.equal(body.get('visibility'), 'private')
  assert.deepEqual(
    body.getAll('voices').map((v) => [v.name, v.type]),
    [
      ['voice-0.wav', 'audio/wav'],
      ['voice-1.wav', 'audio/wav'],
    ],
  )
  assert.ok(!body.has('voice_design_signatures'))
  await assert.rejects(api.call(clone), /重复/)
  const check = { ...fishAccess, op: 'fishCheck', submission: clone.submission }
  await assert.rejects(api.call({ ...check, key: 'other-account' }), /账户/)
  assert.deepEqual(await api.call(check), { ready: true, id: privateVoice._id })
  assert.equal(requests.length, 2)
  assert.ok(
    requests[1].method === 'GET' && new URL(requests[1].url).searchParams.get('self') === 'true',
  )
  assert.equal((await state()).usage.calls, 1)
})

test('Fish rejects broken candidates and cannot bind a public or unconfirmed upload', async (t) => {
  const { api, requests } = await fixture(t, ({ body }) =>
    Response.json(
      body instanceof FormData
        ? { ...privateVoice, visibility: 'public' }
        : { candidates: [{ audio_base64: 'invalid' }] },
    ),
  )
  await assert.rejects(api.call(design), /样音/)
  const result = await api.call({
    ...fishAccess,
    op: 'fishCreate',
    mode: 'clone',
    authorized: true,
    submission: randomUUID(),
    title: '试音',
    amount: 0,
    clips: [wav],
  })
  assert.deepEqual(result, { ready: false, uncertain: true })
  assert.equal(requests.length, 2)
})

test('local reference conversion accepts bounded WAV and MP3 selections and strips metadata', () => {
  validateReferences([
    { name: 'one.MP3', size: 2000 },
    { name: 'two.wav', size: 1024 },
  ])
  for (const files of [
    [{ name: 'video.mp4', size: 2 }],
    [
      { name: 'large.wav', size: 32 * 1024 * 1024 },
      { name: 'one.mp3', size: 1 },
    ],
    Array(21).fill({ name: 'short.wav', size: 2 }),
  ])
    assert.throws(() => validateReferences(files), /WAV/)
  const audio = {
    length: 24000,
    numberOfChannels: 2,
    sampleRate: 24000,
    getChannelData: (ch) => new Float32Array(24000).fill(ch ? -0.25 : 0.75),
  }
  const preview = Buffer.from(referenceWave(audio))
  assert.deepEqual(waveInfo(preview), { frames: 24000, sampleRate: 24000 })
  assert.equal(preview.length, 48044)
  assert.equal(preview.readInt16LE(44), 8192)
  assert.throws(() => referenceWave({ ...audio, length: 30 * 24000 + 1 }), /30/)
})

test('Fish keeps a failed private submission from being repeated and never exposes response text', async (t) => {
  const { api, requests } = await fixture(
    t,
    () => new Response('provider-private-detail', { status: 403 }),
  )
  const clone = {
    ...fishAccess,
    op: 'fishCreate',
    mode: 'clone',
    authorized: true,
    submission: randomUUID(),
    title: '晨光',
    amount: 0,
    clips: [wav],
  }
  await assert.rejects(api.call({ ...clone, clear: true }), /密钥/)
  await assert.rejects(api.call({ ...clone, confirmed: false }), /确认/)
  await assert.rejects(api.call({ ...clone, amount: undefined }), /单价/)
  assert.equal(requests.length, 0)
  const result = await api.call(clone)
  assert.deepEqual(result, { failed: true, ready: false })
  await assert.rejects(api.call(clone), /重复/)
  assert.equal(requests.length, 1)
})

test('Fish design honors a linked file and refuses to send a signed clip after the account changes', async (t) => {
  const { api, example, requests } = await fixture(t, () =>
    Response.json({
      candidates: [{ audio_base64: wav.toString('base64'), signature: 'mock-sig' }],
    }),
  )
  const replace = (skey) =>
    writeFile(example, JSON.stringify({ skey_list: [{ name: 'Fish', skey }] }))
  await replace('first-test-key')
  const ticket = await api.link(example, { protocol: 'fish', revision: 0 })
  const first = await api.call({ ...design, key: '', ticket })
  await replace('second-test-key')
  await assert.rejects(
    api.call({
      ...fishAccess,
      key: '',
      ticket,
      op: 'fishCreate',
      mode: 'design',
      design: first.ticket,
      submission: randomUUID(),
      choice: 0,
      title: '晴天',
      amount: 0,
    }),
    /账户/,
  )
  assert.equal(requests.length, 1)
})

test('narration and dialogue target independent languages while existing dubs and untargeted lines stay local', async (t) => {
  const { api, save, requests } = await fixture(t, ({ body }) => {
    const { rows } = JSON.parse(body.messages[1].content)
    return Response.json({
      choices: [
        {
          message: {
            content: JSON.stringify({
              lines: rows.map(([id]) => [id, id === 8 ? 'Rain looked up.' : '晴れたね。']),
            }),
          },
        },
      ],
    })
  })
  const { revision } = await save('chat', chat)
  const cues = [
    ...raw,
    { id: 10, role: '对白', text: '原文。', speech: '已有译文' },
    { id: 12, role: '旁白', text: '……' },
  ]
  const targets = { narrator: 'English', dialogue: 'Japanese' }
  const plan = await api.call({ op: 'planTranslation', revision, cues, targets })
  assert.deepEqual(plan.ids, [8, 9])
  assert.equal(requests.length, 0)
  const result = await api.call({ op: 'translate', revision, cues, targets })
  assert.deepEqual(result, [
    { id: 8, speech: 'Rain looked up.', target: 'English' },
    { id: 9, speech: '晴れたね。', target: 'Japanese' },
  ])
  const sent = JSON.parse(requests[0].body.messages[1].content)
  assert.deepEqual(
    sent.rows.map(([id, , target]) => [id, target]),
    [
      [8, 'English'],
      [9, 'Japanese'],
    ],
  )
  const only = await api.call({
    op: 'translate',
    revision,
    cues,
    targets: { narrator: '', dialogue: 'Japanese' },
  })
  assert.deepEqual(only, [result[1]])
  const rows = JSON.parse(requests[1].body.messages[1].content).rows
  assert.deepEqual(
    rows.map(([id]) => id),
    [9],
  )
  await assert.rejects(
    api.call({ op: 'translate', revision, cues, targets: { narrator: '', dialogue: '' } }),
    /语言/,
  )
  assert.equal(requests.length, 2)
})

test('translation rejects reordered, missing, duplicated, overlong and non-text replies as a batch', async (t) => {
  let lines = []
  const { api, save } = await fixture(t, () =>
    Response.json({ choices: [{ message: { content: JSON.stringify({ lines }) } }] }),
  )
  const { revision } = await save('chat', chat)
  const targets = { narrator: 'Chinese', dialogue: 'Korean' }
  for (const bad of [
    [
      [9, '词'],
      [8, '文'],
    ],
    [[8, '词']],
    [
      [8, '词'],
      [8, '文'],
    ],
    [
      [8, '词'],
      [9, '文'.repeat(1001)],
    ],
    [
      [8, '词'],
      [9, '…'],
    ],
    [
      [8, '词'],
      [9, { text: 'wrong type' }],
    ],
    [
      [8, '词'],
      [9, '文', 'extra'],
    ],
    [
      [8, '词'],
      [9, '包含\u0000控制符'],
    ],
    [
      [8, '词'],
      [9, '文\ud800'],
    ],
  ]) {
    lines = bad
    await assert.rejects(api.call({ op: 'translate', revision, cues: raw, targets }), /译稿/)
  }
  const many = Array.from({ length: 19 }, (_, i) => ({ ...raw[0], id: i + 1 }))
  const plan = await api.call({ op: 'planTranslation', revision, cues: many, targets })
  assert.deepEqual(plan.sizes, [16, 3])
  await assert.rejects(api.call({ op: 'translate', revision, cues: many, targets }), /分批/)
})

test('review flags possible language mismatches without discarding names and only saves approved speech', () => {
  const cues = [
    { ...raw[0], checked: true },
    raw[1],
    { id: 10, text: '东京。', role: '旁白' },
    { id: 11, text: '风停了。', role: '旁白' },
    { id: 12, text: '出发！', role: '小雨' },
  ]
  const original = new Map(cues.map((cue) => [cue.id, { ...cue }]))
  const changed = reviewChanges(
    original,
    [
      { id: 8, target: 'English', speech: 'Rain looked up.' },
      { id: 9, target: 'Japanese', speech: '晴れたね。' },
      { id: 10, target: 'Japanese', speech: '東京。' },
      { id: 11, target: 'Japanese', speech: '风停了。' },
      { id: 12, target: 'English', speech: '走吧！' },
    ],
    true,
  )
  assert.deepEqual(
    changed.map((c) => c.selected),
    [false, true, false, false, false],
  )
  assert.deepEqual(
    changed.filter((c) => c.hint).map((c) => c.id),
    [10, 11, 12],
  )
  changed[2].selected = true
  changed[4].selected = true
  changed[4].speech = '  Let’s go! '
  assert.deepEqual(reviewEdits(original, cues, changed, true), [
    { id: 9, speech: '晴れたね。' },
    { id: 10, speech: '東京。' },
    { id: 12, speech: 'Let’s go!' },
  ])
  assert.equal(cues[2].text, '东京。')
  assert.equal(cues[2].speech, undefined)
  for (const edit of [
    { text: '新原文' },
    { speech: '新录音稿' },
    { role: '小雨' },
    { checked: true },
  ])
    assert.throws(
      () =>
        reviewEdits(
          original,
          cues.map((c) => (c.id === 9 ? { ...c, ...edit } : c)),
          changed,
          true,
        ),
      /台词已更改/,
    )
  const named = reviewChanges(original, roles, false)
  assert.deepEqual(reviewEdits(original, cues, named, false), [roles[1]])
})

test('AudioCppHub uses a matching ready instance, decodes stereo safely and never follows arbitrary task IDs', async (t) => {
  const model = 'qwen3_tts_customvoice'
  const cfg = {
    ...speech,
    protocol: 'hub',
    model,
    url: 'http://127.0.0.1:8010',
    voices: ['Vivian'],
    price: 0,
  }
  const stereo = Buffer.from(
    encodeWave({
      sampleRate: 44100,
      channels: [new Float32Array(2400).fill(0.5), new Float32Array(2400)],
    }),
  )
  let id = 'fixture-1'
  const { api, save, requests, state } = await fixture(t, ({ url, method }) => {
    const path = new URL(url).pathname
    if (path === '/api/instances')
      return Response.json([
        { id: 'not-ready', modelId: model, status: 'OFF' },
        { id: 'ready', modelId: model, status: 'READY' },
      ])
    if (path === '/api/tasks' && method === 'POST')
      return Response.json({ id, instanceId: 'ready', modelId: model })
    if (path === '/api/tasks/fixture-1')
      return Response.json({ id, status: 'DONE', modelId: model })
    if (path === '/api/history/' + model + '/fixture-1/audio') return new Response(stereo)
    throw new Error('Unexpected Hub operation')
  })
  await assert.rejects(save('speech', cfg, 'sample'), /密钥/)
  await assert.rejects(save('speech', { ...cfg, model: 'unsupported' }), /模型/)
  await assert.rejects(save('speech', { ...cfg, url: cfg.url + '/api' }), /路径/)
  const { revision } = await save('speech', cfg)
  const s = { ...line, voice: '在线 · Vivian', serviceRevision: revision }
  const result = await api.render(s)
  assert.equal(result.readInt16LE(44), 8192)
  assert.deepEqual(waveInfo(result), { sampleRate: 44100, frames: 2400 })
  assert.equal(requests[1].body.request.speaker, 'Vivian')
  assert.equal(requests[1].body.instanceId, 'ready')
  assert.equal(requests.length, 4)
  assert.ok(requests.every((r) => !r.headers.Authorization))
  id = '../unsafe'
  await assert.rejects(api.render(s), /不匹配/)
  assert.equal(requests.length, 6)
  for (const entry of (await state()).hubModels) {
    const body = speechRequest(
      { ...cfg, model: entry.id, voices: entry.voices },
      { ...line, voice: '在线 · ' + entry.voices[0] },
    ).body
    assert.ok(body.text.includes(line.text))
    assert.ok(!Object.hasOwn(body, 'voice_ref'))
  }
})

test('custom HTTP expands typed JSON fields once and resolves only a configured Base64 response path', async (t) => {
  const { api, save, requests } = await fixture(t, () =>
    Response.json({
      data: [{ audio: 'data:audio/wav;base64,' + wav.toString('base64') }],
    }),
  )
  const custom = {
    ...speech,
    protocol: 'custom',
    template: JSON.stringify({
      model: '{{model}}',
      speed: '{{speed}}',
      payload: [{ line: '{{input}}', actor: '{{role}} · {{mood}}', speaker: '{{voice_id}}' }],
    }),
    response: 'data.0.audio',
  }
  const preview = await api.call({ op: 'preview', config: custom })
  assert.equal(preview.payload[0].speaker, 'mist')
  assert.equal(requests.length, 0)
  for (const template of [
    '{}',
    '{"text":"{{a}}"}',
    '{"x":"{{text}}","y":"{{input}}"}',
    '{"authorization":"{{input}}"}',
    '{"x":{"api_key":"{{text}}"}}',
  ]) {
    await assert.rejects(save('speech', { ...custom, template }), /模板/)
  }
  await assert.rejects(save('speech', { ...custom, response: 'data..audio' }), /Base64/)
  await assert.rejects(
    save('speech', { ...custom, model: 'contains-duplicate' }, 'duplicate'),
    /密钥/,
  )
  const { revision } = await save('speech', custom)
  const text = '本句带有 "{{model}}" 和换行\n。'
  assert.deepEqual(
    await api.render({ ...line, text, role: '林夏', mood: '温柔', serviceRevision: revision }),
    wav,
  )
  assert.equal(requests[0].body.speed, 1.07)
  assert.equal(requests[0].body.payload[0].line, text)
  assert.equal(requests[0].body.payload[0].actor, '林夏 · 温柔')
  assert.throws(() => decodeSpeech(custom, { bytes: Buffer.from('{"data":[]}') }), /无效/)
})

test('preset DeepSeek and MiMo chat pick the right token limit field and reject truncated completions', async (t) => {
  let stop = 'stop'
  const { api, save, requests } = await fixture(t, () =>
    Response.json({
      choices: [
        {
          finish_reason: stop,
          message: { content: [{ type: 'text', text: JSON.stringify({ lines: roles }) }] },
        },
      ],
    }),
  )
  for (const [protocol, url, model, field] of [
    ['deepseek', 'https://api.deepseek.com/chat/completions', 'deepseek-flash', 'max_tokens'],
    [
      'mimo-chat',
      'https://api.xiaomimimo.com/v1/chat/completions',
      'mimo-v2.6-flash',
      'max_completion_tokens',
    ],
  ]) {
    const { revision } = await save(
      'chat',
      { ...chat, auth: 'Bearer', protocol, url, model },
      'mock',
    )
    stop = 'stop'
    assert.deepEqual(await api.call({ op: 'analyze', revision, cues: raw }), roles)
    assert.equal(requests.at(-1).body[field], 512)
    assert.equal(requests.at(-1).body.thinking.type, 'disabled')
    stop = 'length'
    await assert.rejects(api.call({ op: 'analyze', revision, cues: raw }), /标注在中途截断/)
  }
})

test('only a valid consecutive prefix signals incomplete marking, never a refusal or a missing first line', async (t) => {
  let reply
  const { api, save } = await fixture(t, () => Response.json({ choices: [reply] }))
  const { revision } = await save('chat', chat, 'mock')
  const analyze = () => api.call({ op: 'analyze', revision, cues: raw })
  reply = { message: { content: JSON.stringify({ lines: roles.slice(0, 1) }) } }
  await assert.rejects(analyze(), /标注在中途截断/)
  reply = { message: { content: JSON.stringify({ lines: roles.slice(1) }) } }
  await assert.rejects(analyze(), /台词编号/)
  reply = { finish_reason: 'length', message: { refusal: 'blocked' } }
  await assert.rejects(
    analyze(),
    (e) => e.message.includes('无法解析') && !e.message.includes('截断'),
  )
})

async function fixture(t, response = () => new Response(wav)) {
  const output = fileURLToPath(new URL('../build/', import.meta.url))
  await mkdir(output, { recursive: true })
  const dir = await mkdtemp(join(output, 'test-services-'))
  const file = join(dir, 'services.json')
  const example = join(dir, 'fixture.json')
  t.after(async () => {
    for (const item of [file, example])
      await unlink(item).catch((e) => {
        if (e.code !== 'ENOENT') throw e
      })
    // Some filesystems take a moment to release a deleted file's directory entry.
    for (let n = 0; ; n++) {
      try {
        await rmdir(dir)
        break
      } catch (e) {
        if (n === 5 || !['ENOTEMPTY', 'EBUSY'].includes(e.code)) throw e
        await wait(50 * (n + 1))
      }
    }
  })
  const requests = []
  const fetch = async (url, options) => {
    const req = {
      url,
      ...options,
      body:
        options.body === undefined || options.body instanceof FormData
          ? options.body
          : JSON.parse(options.body),
    }
    requests.push(req)
    return response(req)
  }
  const open = (storage = fakeStorage) =>
    new Services(dir, storage, { render: async (s, force) => ({ s, force }) }, fetch)
  const api = open()
  const state = () => api.call({ op: 'state' })
  const save = async (kind, config, key = '') =>
    api.call({ op: 'save', kind, config, key, revision: (await state()).revision })
  return { open, api, state, save, requests, file, example }
}

test('switching providers restores only the last committed endpoint and sealed key, even across restart', async (t) => {
  const { api, open, state, requests } = await fixture(t)
  const first = randomUUID(),
    second = randomUUID()
  const modern = {
    ...chat,
    protocol: 'modern',
    url: 'https://next.example.invalid/other',
    model: 'other',
  }
  const save = async (config, key, options = {}) =>
    api.call({
      op: 'save',
      kind: 'chat',
      remember: true,
      revision: (await state()).revision,
      config,
      key,
      ...options,
    })
  await save(chat, first)
  const changed = await save(modern, second)
  assert.equal(changed.providers.length, 1)
  assert.equal(changed.providers[0].value.hasKey, true)
  assert.ok(!JSON.stringify(changed).includes(first))
  assert.ok(!JSON.stringify(changed).includes('secret'))
  assert.equal(changed.profiles.length, 0)
  assert.equal(changed.routes.length, 0)
  await assert.rejects(save({ ...chat, url: modern.url }), /重新填写/)
  await assert.rejects(save({ ...chat, auth: 'Bearer' }), /重新填写/)
  await assert.rejects(save(chat, undefined, { imported: true }), /继承/)
  assert.equal((await state()).revision, changed.revision)
  const reopened = open()
  const original = await reopened.call({
    op: 'save',
    kind: 'chat',
    remember: true,
    config: chat,
    revision: changed.revision,
  })
  assert.equal(original.providers[0].value.protocol, 'modern')
  assert.equal((await reopened.headers((await reopened.read()).chat))['x-api-key'], first)
  const forget = {
    op: 'forgetProvider',
    kind: 'chat',
    confirmed: true,
    protocol: 'modern',
    revision: original.revision,
  }
  await assert.rejects(reopened.call({ ...forget, confirmed: false }), /移除/)
  await assert.rejects(reopened.call({ ...forget, protocol: 'openai' }), /移除/)
  const forgotten = await reopened.call(forget)
  assert.equal(forgotten.providers.length, 0)
  assert.equal(
    (
      await reopened.call({
        op: 'save',
        kind: 'chat',
        config: modern,
        remember: true,
        revision: forgotten.revision,
      })
    ).chat.hasKey,
    false,
  )
  assert.equal(requests.length, 0)
})

const mimoUrl = 'https://api.xiaomimimo.com/v1/chat/completions'
const mimoSpeech = {
  ...speech,
  protocol: 'mimo',
  url: mimoUrl,
  model: 'mimo-v2.5-tts',
  voices: ['冰糖'],
}
const mimoText = {
  ...chat,
  auth: 'Bearer',
  protocol: 'mimo-chat',
  url: mimoUrl,
  model: 'mimo-v2.6-flash',
}
test('MiMo sharing re-seals only approved text, voice and sample profiles, with no network or renderer disclosure', async (t) => {
  const { api, open, save, requests, state } = await fixture(t)
  await save('speech', mimoSpeech, 'one-fixture')
  await api.call({ op: 'profileSave', kind: 'speech', revision: 1, confirmed: true, name: '制样' })
  const id = (await state()).profiles[0].id
  const choice = { source: 'speech', targets: [], confirmed: true }
  const first = await api.save({ kind: 'chat', config: mimoText, revision: 2, mimoShare: choice })
  assert.equal(first.chat.hasKey, true)
  assert.equal(JSON.stringify(first).includes('one-fixture'), false)
  const d = await api.read()
  assert.notEqual(d.chat.secret, d.speech.secret)
  assert.equal((await api.headers(d.chat)).Authorization, 'Bearer one-fixture')
  const update = {
    kind: 'chat',
    config: mimoText,
    key: 'two-fixture',
    revision: 3,
    mimoShare: { source: '', targets: [id], confirmed: true },
  }
  await api.save(update)
  await assert.rejects(api.save(update), /已更改/)
  const after = await open().read()
  assert.equal((await api.headers(after.profiles[0].value)).Authorization, 'Bearer two-fixture')
  assert.equal((await api.headers(after.speech)).Authorization, 'Bearer one-fixture')
  assert.equal(requests.length, 0)
})
test('MiMo sharing never converts a file reference to a stored key and rejects a mixed or altered scope atomically', async (t) => {
  const { api, save, state, example, file } = await fixture(t)
  const rotate = (value) =>
    writeFile(example, JSON.stringify({ skey_list: [{ name: 'MiMo', skey: value }] }))
  await rotate('old-example')
  const ticket = await api.link(example, { protocol: 'mimo-chat', revision: 0 })
  await api.save({ kind: 'chat', config: mimoText, revision: 0, ticket })
  const current = {
    kind: 'speech',
    config: mimoSpeech,
    revision: 1,
    mimoShare: { source: 'chat', targets: [], confirmed: true },
  }
  await assert.rejects(api.save({ ...current, config: speech }), /共用/)
  await assert.rejects(api.save({ ...current, key: 'invalid' }), /密钥来源/)
  await assert.rejects(
    api.save({ ...current, mimoShare: { ...current.mimoShare, confirmed: false } }),
    /共用/,
  )
  assert.equal((await state()).revision, 1)
  await api.save(current)
  await rotate('new-example')
  const data = await api.read()
  assert.equal(data.speech.linked, true)
  assert.equal((await api.headers(data.speech)).Authorization, 'Bearer new-example')
  assert.equal((await readFile(file, 'utf8')).includes('example'), false)
  await save('speech', speech, 'new-illustrative-value')
  await assert.rejects(
    api.save({
      kind: 'chat',
      config: mimoText,
      key: 'replacement',
      revision: 3,
      mimoShare: { source: '', targets: ['speech'], confirmed: true },
    }),
    /共用/,
  )
  assert.equal((await state()).revision, 3)
})
test('file association stores only a sealed scope and path, reloads on every use and can be removed', async (t) => {
  const { api, open, file, example, requests } = await fixture(t, () =>
    Response.json({
      choices: [{ message: { content: JSON.stringify({ lines: roles }) } }],
    }),
  )
  const write = (skey) =>
    writeFile(
      example,
      JSON.stringify({
        skey_list: [
          { name: 'DeepSeek', skey },
          { name: 'other', skey: 'other' },
        ],
      }),
    )
  await write('mock-one')
  const cfg = {
    ...chat,
    protocol: 'deepseek',
    auth: 'Bearer',
    url: 'https://api.deepseek.com/chat/completions',
    model: 'deepseek-flash',
  }
  const ticket = await api.link(example, { protocol: 'deepseek', revision: 0 })
  assert.match(ticket, /^[a-f0-9-]+$/)
  await assert.rejects(api.link(example, { protocol: 'openai', revision: 0 }), /内置/)
  await assert.rejects(
    api.call({ op: 'save', kind: 'chat', config: chat, revision: 0, ticket }),
    /来源/,
  )
  const result = await api.call({ op: 'save', kind: 'chat', config: cfg, revision: 0, ticket })
  assert.equal(result.chat.linked, true)
  const response = JSON.stringify(result)
  assert.ok(
    !response.includes('mock-one') &&
      !response.includes('fixture.json') &&
      !response.includes(ticket),
  )
  const config = JSON.parse(await readFile(file, 'utf8'))
  const sealed = JSON.parse(fakeStorage.decryptString(Buffer.from(config.chat.secret, 'base64')))
  assert.deepEqual(Object.keys(sealed).sort(), ['path', 'scope'])
  assert.ok(!JSON.stringify(config).includes('fixture.json'))
  const analyze = { op: 'analyze', revision: result.revision, cues: raw }
  await api.call(analyze)
  assert.equal(requests[0].headers.Authorization, 'Bearer mock-one')
  await write('mock-two')
  const reopened = open()
  await reopened.call(analyze)
  assert.equal(requests[1].headers.Authorization, 'Bearer mock-two')
  await writeFile(example, 'malformed')
  await assert.rejects(
    reopened.call(analyze),
    (e) => !e.message.includes('fixture.json') && !e.message.includes('malformed'),
  )
  const cleared = await reopened.call({
    op: 'save',
    kind: 'chat',
    config: cfg,
    revision: result.revision,
    clear: true,
  })
  assert.equal(cleared.chat.hasKey, false)
  await assert.rejects(reopened.call({ ...analyze, revision: cleared.revision }), /密钥/)
  assert.equal(requests.length, 2)
  assert.equal(await readFile(example, 'utf8'), 'malformed')
})

test('file lookup accepts only an unambiguous matching built-in provider and bounded keys', async (t) => {
  const { api, example } = await fixture(t)
  const items = ['MOSS_TTS-1', 'MossKeyWords', 'MIMO', 'fish', 'DEEPSEEK'].map((name, i) => ({
    name,
    skey: 'fake' + i,
  }))
  const write = () => writeFile(example, JSON.stringify({ skey_list: items }))
  await write()
  for (const [provider, id] of [
    ['moss', 0],
    ['mimo-chat', 2],
    ['mimo', 2],
    ['fish', 3],
    ['deepseek', 4],
  ]) {
    assert.equal(await readLinkedKey(example, provider), 'fake' + id)
  }
  const ticket = await api.link(example, { protocol: 'moss', revision: 0 })
  await assert.rejects(api.call({ op: 'voices', protocol: 'fish', ticket, revision: 0 }), /失效/)
  await api.call({ op: 'dropLink', ticket })
  await assert.rejects(api.call({ op: 'voices', protocol: 'moss', ticket, revision: 0 }), /失效/)
  items.push({ name: 'MoSS API KEY', skey: 'fake' })
  items[3].skey = 'x'.repeat(4097)
  await write()
  await assert.rejects(readLinkedKey(example, 'moss'), /唯一/)
  await assert.rejects(readLinkedKey(example, 'fish'), /格式/)
  await assert.rejects(readLinkedKey(example, 'custom'), /内置/)
})

test('local voices stay local and secrets remain bound to the saved destination', async (t) => {
  const { open, api, state, save, requests, file } = await fixture(t)
  const local = { ...line, voice: 'test' }
  assert.deepEqual(await api.render(local, true), { s: local, force: true })
  const initial = await save('speech', speech, 'fake-credential')
  assert.equal(initial.speech.hasKey, true)
  assert.ok(!JSON.stringify(initial).includes('fake-credential'))
  assert.ok(!(await readFile(file, 'utf8')).includes('fake-credential'))
  const { revision } = await save('speech', { ...speech, price: 3 })
  await assert.rejects(
    save('speech', { ...speech, url: 'https://elsewhere.example.invalid/v1' }),
    /密钥/,
  )
  await assert.rejects(save('speech', { ...speech, auth: 'api-key' }), /密钥/)
  await assert.rejects(api.render({ ...line, serviceRevision: initial.revision }), /重新确认/)
  assert.equal(requests.length, 0)
  await assert.rejects(api.render(line), /重新确认/)
  assert.deepEqual(await open().render({ ...line, serviceRevision: revision }), wav)
  assert.equal(requests[0].headers.Authorization, 'Bearer fake-credential')
  assert.equal(requests[0].redirect, 'error')
  assert.deepEqual(requests[0].body, {
    model: 'fixture',
    voice: 'mist',
    input: line.text,
    response_format: 'wav',
    speed: 1.07,
  })
  const persisted = JSON.parse(await readFile(file, 'utf8'))
  persisted.speech.url = 'https://changed.example.invalid/v1'
  await writeFile(file, JSON.stringify(persisted))
  await assert.rejects(open().render({ ...line, serviceRevision: revision }), /解锁/)
  assert.equal(requests.length, 1)
  assert.equal((await state()).speech.url, speech.url)
})

test('explicit voice lookup stays on the selected provider and only returns active voice IDs and names', async (t) => {
  const id = 'a'.repeat(32)
  const { api, save, requests } = await fixture(t, ({ url }) =>
    url.startsWith('https://api.moss.cn/')
      ? Response.json({
          data: [
            {
              id: 'ring',
              status: 'ACTIVE',
              name: '铃声',
              preview_audio_url: 'https://assets.example.invalid/',
            },
            { id: 'hidden', status: 'DISABLED' },
            { id: 'ring', status: 'ACTIVE', name: '铃声' },
          ],
          has_more: true,
          next_cursor: 'after +1',
        })
      : Response.json({
          items: [
            { _id: id, title: '海鸥', visibility: 'public', state: 'trained', type: 'tts' },
            { _id: 'b'.repeat(32), visibility: 'private', state: 'trained', type: 'tts' },
            {
              _id: 'c'.repeat(32),
              visibility: 'public',
              state: 'trained',
              type: 'tts',
              dmca_taken_down: true,
            },
          ],
        }),
  )
  const { revision } = await save(
    'speech',
    {
      ...speech,
      protocol: 'moss',
      url: 'https://api.moss.cn/v1/audio/speech',
      model: 'moss-tts-2.0-pro-preview',
    },
    'mock',
  )
  const first = await api.call({
    op: 'voices',
    protocol: 'moss',
    revision,
    personal: true,
    query: '海 & 风',
  })
  assert.deepEqual(first, { voices: [{ id: 'ring', name: '铃声' }], next: 'after +1' })
  const url = new URL(requests[0].url)
  assert.equal(url.pathname, '/v1/audio/voices/private')
  assert.equal(url.searchParams.get('keyword'), '海 & 风')
  assert.equal(requests[0].headers.Authorization, 'Bearer mock')
  assert.equal(requests[0].method, 'GET')
  await assert.rejects(api.call({ op: 'voices', protocol: 'fish', revision }), /密钥/)
  const fish = await api.call({ op: 'voices', protocol: 'fish', revision, key: 'sample' })
  assert.deepEqual(fish.voices, [{ id, name: '海鸥' }])
  assert.equal(requests[1].headers.Authorization, 'Bearer sample')
  assert.equal(requests[1].redirect, 'error')
  assert.equal(requests.length, 2)
})

test('invalid endpoints, credentials, prices and unavailable system storage never trigger network', async (t) => {
  const { open, save, requests } = await fixture(t)
  for (const url of [
    'http://tts.example.invalid',
    'file:///tmp/speech',
    'https://host/path?key=bad',
    'https://a:b@host/path',
    'https://url/#abc',
  ]) {
    await assert.rejects(save('speech', { ...speech, url }), /HTTPS/)
  }
  await assert.rejects(save('speech', { ...speech, price: NaN }), /单价/)
  await assert.rejects(save('speech', speech, 'key\ninjection'), /格式/)
  await assert.rejects(
    open(null).call({ op: 'save', kind: 'speech', config: speech, key: 'fake', revision: 0 }),
    /密钥保护/,
  )
  const local = await save('speech', { ...speech, url: 'http://127.0.0.1:8080/v1/audio/speech' })
  assert.equal(local.speech.hasKey, false)
  assert.equal(requests.length, 0)
})

test('daily cap survives simultaneous calls and a restart and counts Unicode code points', async (t) => {
  const { open, api, state, save, requests } = await fixture(t)
  await save('speech', speech)
  const { revision } = await save('budget', { limit: 0.004 })
  const s = { ...line, serviceRevision: revision }
  const attempts = await Promise.allSettled([api.render(s), api.render(s)])
  assert.deepEqual(
    attempts.map((r) => r.status),
    ['fulfilled', 'rejected'],
  )
  assert.match(attempts[1].reason.message, /上限/)
  assert.equal((await state()).usage.characters, 4)
  assert.equal((await state()).usage.spend, 0.004)
  await assert.rejects(open().render(s), /上限/)
  assert.equal(requests.length, 1)
})

test('failed requests are reserved without disclosing server errors or triggering retries', async (t) => {
  const { api, state, save, requests } = await fixture(
    t,
    () => new Response('private text', { status: 401 }),
  )
  const { revision } = await save('speech', speech)
  await assert.rejects(
    api.render({ ...line, serviceRevision: revision }),
    (e) => e.message.includes('密钥') && !e.message.includes('private text'),
  )
  assert.equal(requests.length, 1)
  assert.equal((await state()).usage.spend, 0.004)
})

test('raw PCM, Fish ID, MiMo and completed stereo MOSS SSE normalize to validated mono PCM WAV', () => {
  const bytes = wav.subarray(44)
  const info = waveInfo(wav)
  const pcm = { ...speech, format: 'pcm' }
  assert.deepEqual(waveInfo(decodeSpeech(pcm, { bytes, mime: 'audio/pcm' })), info)
  assert.throws(() => decodeSpeech(pcm, { bytes: bytes.subarray(1), mime: 'audio/pcm' }), /格式/)
  assert.throws(() => decodeSpeech(pcm, { bytes, mime: 'application/json' }), /格式/)
  assert.throws(() => decodeSpeech(speech, { bytes: wav.subarray(0, 90) }), /格式/)
  const fish = speechRequest({ ...speech, protocol: 'fish' }, line)
  assert.equal(fish.body.reference_id, 'mist')
  assert.equal(fish.units, Buffer.byteLength(line.text))
  assert.equal(fish.headers.model, speech.model)
  const mimo = Buffer.from(
    JSON.stringify({ choices: [{ message: { audio: { data: wav.toString('base64') } } }] }),
  )
  assert.deepEqual(decodeSpeech({ protocol: 'mimo' }, { bytes: mimo }), wav)
  const stereo = Buffer.alloc(bytes.length * 2)
  stereo.writeInt16LE(2000, 0)
  stereo.writeInt16LE(-1000, 2)
  const parts = [
    { type: 'speech.created', bit_depth: 16, format: 'pcm', sample_rate: 24000, channels: 2 },
    { type: 'speech.audio.delta', audio: stereo.toString('base64') },
    { type: 'speech.audio.done' },
  ]
  const sse = (events) =>
    decodeSpeech(
      { protocol: 'moss' },
      {
        bytes: Buffer.from(
          events.map((e) => 'data: ' + JSON.stringify(e) + '\n').join('') + 'data: [DONE]\n',
        ),
      },
    )
  assert.equal(sse(parts).readInt16LE(44), 500)
  assert.deepEqual(waveInfo(sse(parts)), info)
  assert.throws(() => sse(parts.slice(0, 2)), /不完整/)
})

test('role plan is local, usage settles, output is ordered by original IDs and limited to editable fields', async (t) => {
  const output = [...roles]
    .reverse()
    .map((item) => ({ ...item, speech: 'tampered', start: 42, checked: true }))
  const { api, state, save, requests } = await fixture(t, () =>
    Response.json({
      choices: [{ message: { content: JSON.stringify({ lines: output }) } }],
      usage: { prompt_tokens: 150, completion_tokens: 30 },
    }),
  )
  const { revision } = await save('chat', chat, 'fake-chat')
  const plan = await api.call({ op: 'plan', revision, cues: raw })
  assert.deepEqual(plan.sizes, [2])
  assert.equal(requests.length, 0)
  assert.deepEqual(await api.call({ op: 'analyze', revision, cues: raw }), roles)
  const { usage } = await state()
  assert.equal(usage.input, 150)
  assert.equal(usage.spend, (150 * 2 + 30 * 8) / 1e6)
  assert.ok(plan.cost > usage.spend)
  assert.equal(requests[0].headers['x-api-key'], 'fake-chat')
  assert.deepEqual(JSON.parse(requests[0].body.messages[1].content), raw)
})

test('strict role IDs reject duplicates and unknown lines, modern and Anthropic payloads match protocol', async (t) => {
  const { api, save, requests } = await fixture(t, ({ body }) =>
    body.system
      ? Response.json({ content: [{ type: 'text', text: JSON.stringify(roles) }] })
      : Response.json({
          choices: [{ message: { content: JSON.stringify([roles[0], roles[0]]) } }],
        }),
  )
  const { revision } = await save('chat', { ...chat, protocol: 'modern' })
  await assert.rejects(api.call({ op: 'analyze', revision, cues: raw }), /不匹配/)
  assert.equal(requests[0].body.max_completion_tokens, 512)
  await assert.rejects(api.call({ op: 'analyze', revision, cues: [raw[0], raw[0]] }), /无效/)
  const many = Array.from({ length: 45 }, (_, i) => ({ ...raw[0], id: i + 1 }))
  assert.deepEqual((await api.call({ op: 'plan', revision, cues: many })).sizes, [45])
  const plan = async (items) => (await api.call({ op: 'plan', revision, cues: items })).sizes
  const group = (length, n) =>
    Array.from({ length }, (_, i) => ({ ...raw[0], text: '雨'.repeat(n), id: i + 1 }))
  assert.deepEqual(await plan(group(108, 12)), [108])
  assert.deepEqual(await plan(group(109, 12)), [64, 45])
  assert.deepEqual(await plan(group(85, 100)), [85])
  assert.deepEqual(await plan(group(86, 100)), [28, 28, 28, 2])
  await assert.rejects(api.call({ op: 'analyze', revision, cues: group(109, 12) }), /分批/)
  const changed = await save('chat', { ...chat, protocol: 'anthropic' })
  assert.deepEqual(await api.call({ op: 'analyze', revision: changed.revision, cues: raw }), roles)
  assert.equal(requests[1].headers['anthropic-version'], '2023-06-01')
  assert.equal(requests[1].body.messages[0].role, 'user')
})
