import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile, writeFile } from 'node:fs/promises'
import { serviceFixture } from './services-fixture.mjs'
import { portable, readSettings } from '../shell/services-transfer.cjs'
import { speechRequest } from '../shell/services-audio.cjs'
import { hubBody } from '../shell/services-hub.cjs'

const config = {
  protocol: 'custom',
  auth: 'Bearer',
  model: 'site-only-model',
  url: 'https://example.invalid/site-only-path',
  format: 'mp3',
  voices: ['not-portable'],
  price: 1.25,
  pitch: 1.2,
  speed: 1.1,
  language: 'English',
  prompt: 'local-only-style',
  template: '{"input":"{{input}}","speed":"{{speed}}","extra":"not-exported"}',
}
test('service transfer uses a native JSON picker and exports typed settings without destinations, credentials or freeform data', async (t) => {
  const { api, source, requests } = await serviceFixture(t, () => {
    throw new Error()
  })
  const key = 'fixture-only-private'
  await api.call({ op: 'save', kind: 'speech', config, revision: 0, key })
  const archived = await api.call({
    op: 'profileSave',
    kind: 'speech',
    name: 'private-label',
    confirmed: true,
    revision: 1,
  })
  api.files = {
    window: () => null,
    dialog: {
      showSaveDialog: async () => ({ filePath: source }),
      showOpenDialog: async () => ({ filePaths: [source] }),
    },
  }
  const params = { op: 'transferExport', kind: 'speech', revision: 2, id: archived.profiles[0].id }
  await assert.rejects(api.call(params), /无密钥/)
  const summary = await api.call({ ...params, confirmed: true })
  assert.equal(summary.protocol, 'custom')
  await assert.rejects(api.call({ ...params, confirmed: true }), /已存在/)
  const text = await readFile(source, 'utf8')
  assert.ok(
    ![
      key,
      'url',
      'site-only',
      'private-label',
      'not-portable',
      'not-exported',
      'local-only-style',
      'secret',
      'template',
      'profileId',
      'linked',
      'references',
    ].some((v) => text.includes(v)),
  )
  const read = await api.call({ op: 'transferRead', revision: 2 })
  assert.deepEqual(read.config, {
    protocol: 'custom',
    auth: 'Bearer',
    format: 'mp3',
    language: 'English',
    speed: 1.1,
    pitch: 1.2,
    price: 1.25,
  })
  assert.equal((await api.call({ op: 'state' })).revision, 2)
  const fresh = await api.call({
    op: 'save',
    kind: 'speech',
    config: { ...config, ...read.config },
    revision: 2,
    imported: true,
  })
  assert.equal(fresh.speech.hasKey, false)
  assert.equal(fresh.profiles[0].hasKey, true)
  for (const value of [
    { key },
    { url: 'invalid' },
    { model: 'unknown' },
    { references: [{}] },
    { autoCast: true },
    { price: -1 },
  ]) {
    const json = JSON.parse(text)
    Object.assign(json.config, value)
    await writeFile(source, JSON.stringify(json))
    await assert.rejects(api.call({ op: 'transferRead', revision: 3 }), /无密钥/)
  }
  await writeFile(source, Buffer.alloc(32769))
  await assert.rejects(api.call({ op: 'transferRead', revision: 3 }), /无密钥/)
  assert.equal(requests.length, 0)
})
test('export can retain built-in IDs, rates and supported numeric Hub fields, never arbitrary text, filenames or automatic approvals', () => {
  const portableHub = portable('speech', {
    protocol: 'hub',
    auth: 'Bearer',
    model: 'index_tts2_5',
    price: 0,
    hubExtra: '{"duration_factor":1.2,"emotion_text":"do not export"}',
    hubInstance: 'omit',
    voices: ['omit'],
    autoCast: true,
    hubDirectory: true,
    emotionId: 'omit',
    linked: true,
    secret: 'omit',
  })
  assert.deepEqual(portableHub.config, {
    protocol: 'hub',
    auth: 'Bearer',
    model: 'index_tts2_5',
    price: 0,
    hubExtra: '{"duration_factor":1.2}',
  })
  assert.deepEqual(readSettings(JSON.stringify(portableHub)), portableHub)
  assert.throws(() => readSettings(JSON.stringify({ ...portableHub, path: 'omit' })), /无密钥/)
  const mimo = portable('speech', {
    protocol: 'mimo',
    auth: 'Bearer',
    model: 'mimo-v2.5-tts',
    voices: ['冰糖', 'private'],
    price: 2.5,
  })
  assert.deepEqual(mimo.config.voices, ['冰糖'])
  const chat = portable('chat', {
    protocol: 'deepseek',
    auth: 'Bearer',
    model: 'deepseek-flash',
    price: 3,
    outputPrice: 5,
    cachedPrice: 1,
    secret: 'omit',
  })
  assert.deepEqual(chat.config, {
    protocol: 'deepseek',
    auth: 'Bearer',
    model: 'deepseek-flash',
    price: 3,
    outputPrice: 5,
    cachedPrice: 1,
  })
})
test('cue-relative speed composes with custom and Hub settings, scales Index duration inversely, and uses Android mood IDs', () => {
  const line = { text: '测试。', voice: '在线 · not-portable', mood: '低语', lineRate: 110 }
  const p = {
    ...config,
    template: '{"input":"{{input}}","speed":"{{speed}}","mood":"{{mood_id}}"}',
  }
  const req = speechRequest(p, line)
  assert.equal(req.body.speed, 1.21)
  assert.equal(req.body.mood, 6)
  assert.throws(() => speechRequest(p, { ...line, lineRate: 121 }), /语速/)
  const omni = hubBody('omnivoice', '说话自然', line.text, 1, { hubExtra: '{"speed":1.9}' }, line)
  assert.equal(omni.options.speed, 2)
  const index = hubBody(
    'index_tts2_5',
    '声线',
    line.text,
    1,
    { hubExtra: '{"duration_factor":1.1}' },
    line,
  )
  assert.equal(index.options.duration_factor, 1)
  assert.match(hubBody('irodori_tts', '自然', line.text, 1, {}, line).options.caption, /ささやく/)
})
