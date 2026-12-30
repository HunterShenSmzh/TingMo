import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile, writeFile } from 'node:fs/promises'
import { mobileServiceDefaults } from '../shell/services.cjs'
import { mobileDrafts } from '../shell/services-mobile.cjs'
import { serviceFixture } from './services-fixture.mjs'

const marker = 'foreign-private-setting'
const hints = {
  deepseek: { active: true, model: 'deepseek-v4-flash', price: 2, key: marker, url: marker },
  moss: { active: true, concurrency: 4, merge: true, streaming: false, secret: marker },
  fish: { active: false, model: marker, voices: [marker], price: -1 },
  mimo: { active: false, mode: 'PRESET', voice: 'Mia' },
  openAi: { active: false, modern: true, auth: 'x-api-key', template: marker, model: marker },
  custom: {
    active: false,
    template: marker,
    speed: 1.3,
    language: 'Chinese',
    pitch: Infinity,
    price: 2e20,
  },
  reader: { active: false, auth: marker, price: 5, speed: '2' },
  sample: { active: marker },
  [marker]: { active: true },
}
const moss = {
  protocol: 'moss',
  url: 'https://api.moss.cn/v1/audio/speech',
  auth: 'Bearer',
  price: 1,
  designPrice: 1,
  model: 'moss-tts-2.0-pro-preview',
  voices: ['demo'],
}
const chat = {
  protocol: 'openai',
  url: 'https://language.example.invalid/chat',
  auth: 'Bearer',
  price: 1,
  outputPrice: 2,
  model: 'example',
}
async function fixture(t) {
  const f = await serviceFixture(t, () => {
    throw new Error('unexpected network request')
  })
  await writeFile(f.file, JSON.stringify(mobileServiceDefaults([], hints)))
  return f
}
test('Android service drafts only retain enums and bounded numbers and never create a bound route', async (t) => {
  const { api, file, requests } = await fixture(t)
  const data = JSON.parse(await readFile(file, 'utf8'))
  assert.ok(!JSON.stringify(data).includes(marker))
  assert.deepEqual(data.mobileServiceHints, {
    deepseek: { active: true, model: 'deepseek-v4-flash', price: 2 },
    moss: { active: true, concurrency: 4, merge: true, streaming: false },
    fish: { active: false },
    mimo: { active: false, mode: 'PRESET', voice: 'Mia' },
    openAi: { active: false, modern: true, auth: 'x-api-key' },
    custom: { active: false, speed: 1.3, language: 'Chinese' },
    reader: { active: false },
  })
  assert.equal('mobileServiceHints' in mobileServiceDefaults(), false)
  assert.deepEqual(mobileDrafts(null), [])
  assert.deepEqual(
    mobileDrafts({ mimo: { active: true, mode: 'CLONE', voice: marker } })[0].config,
    { protocol: 'mimo', model: 'mimo-v2.5-tts-voiceclone' },
  )
  assert.deepEqual(
    mobileDrafts({ moss: { active: false, streaming: '1', concurrency: 3.1, designPrice: -2 } })[0]
      .config,
    { protocol: 'moss' },
  )
  const state = await api.call({ op: 'state' })
  assert.ok(!JSON.stringify(state).includes(marker))
  assert.equal(state.chat, null)
  assert.equal(state.speech, null)
  assert.deepEqual(state.profiles, [])
  assert.deepEqual(state.routes, [])
  assert.equal(state.mobileDrafts.length, 7)
  assert.equal(state.mobileDrafts.find((v) => v.mobileDraft === 'openAi').protocol, 'modern')
  assert.equal(state.mobileDrafts.find((v) => v.mobileDraft === 'mimo').config.voices[0], 'Mia')
  assert.equal(requests.length, 0)
})
test('Completing a phone profile requires separate credentials and preserves active desktop services', async (t) => {
  const { api, open, file, requests, source } = await fixture(t)
  const original = await api.call({
    op: 'save',
    revision: 0,
    kind: 'speech',
    config: moss,
    key: 'active-mock-credential',
  })
  const save = {
    op: 'save',
    kind: 'speech',
    mobileDraft: 'moss',
    confirmed: true,
    imported: true,
    profileName: '手机配置',
    config: { ...moss, voices: ['fresh'] },
    revision: 1,
  }
  const snapshot = await readFile(file)
  for (const update of [
    { confirmed: false },
    { profileName: undefined },
    { imported: false },
    { clear: true },
    { config: null },
    { config: chat },
    { mobileDraft: 'fish' },
    { revision: 0 },
    {},
  ])
    await assert.rejects(api.call({ ...save, ...update }))
  assert.ok(snapshot.equals(await readFile(file)))
  await writeFile(
    source,
    JSON.stringify({ skey_list: [{ name: 'moss', skey: 'mock-file-value' }] }),
  )
  const ticket = await api.link(source, { protocol: 'moss', revision: 1 })
  const next = await api.call({ ...save, ticket })
  assert.equal(next.profiles.length, 1)
  assert.ok(next.profiles[0].linked && next.profiles[0].hasKey)
  assert.equal(next.mobileDrafts.length, 6)
  assert.deepEqual(next.speech, original.speech)
  const visible = JSON.stringify(next)
  for (const text of [marker, source, 'mock-file-value', 'active-mock-credential'])
    assert.ok(!visible.includes(text))
  assert.ok(!(await readFile(file, 'utf8')).includes('mock-file-value'))
  const current = await open().call({ op: 'state' })
  assert.deepEqual(current.speech, { ...original.speech, linked: false })
  assert.deepEqual(current.profiles, next.profiles)
  assert.ok(!current.mobileDrafts.some((v) => v.mobileDraft === 'moss'))
  await assert.rejects(api.call({ ...save, key: 'mock-manual', revision: 2 }))
  assert.equal(requests.length, 0)
})
test('Chat drafts never replace a same-name preset and require a second, explicit action to remove', async (t) => {
  const { api, file, requests } = await fixture(t)
  const original = await api.call({
    op: 'save',
    revision: 0,
    kind: 'chat',
    config: chat,
    key: 'mock-first',
  })
  const preset = await api.call({
    op: 'profileSave',
    kind: 'chat',
    name: '一号',
    confirmed: true,
    revision: 1,
  })
  const save = {
    op: 'save',
    kind: 'chat',
    mobileDraft: 'openAi',
    confirmed: true,
    imported: true,
    profileName: '一号',
    config: { ...chat, protocol: 'modern' },
    revision: 2,
    key: 'mock-second',
  }
  const snapshot = await readFile(file)
  await assert.rejects(api.call(save), /同名/)
  assert.ok(snapshot.equals(await readFile(file)))
  const next = await api.call({ ...save, profileName: '二号' })
  assert.deepEqual(next.chat, original.chat)
  assert.deepEqual(next.profiles[0], preset.profiles[0])
  assert.equal(next.profiles[1].hasKey, true)
  assert.equal(next.mobileDrafts.length, 6)
  const drop = { op: 'mobileDraftDrop', mobileDraft: 'custom', revision: 3 }
  await assert.rejects(api.call(drop))
  await assert.rejects(api.call({ ...drop, confirmed: true, revision: 2 }))
  await assert.rejects(api.call({ ...drop, confirmed: true, mobileDraft: '__proto__' }))
  const after = await api.call({ ...drop, confirmed: true })
  assert.deepEqual(after.profiles, next.profiles)
  assert.deepEqual(after.chat, original.chat)
  assert.equal(after.mobileDrafts.length, 5)
  assert.equal(requests.length, 0)
})
