import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import test from 'node:test'
import vault from '../shell/services-vault.cjs'
import { Services, mobileServiceDefaults } from '../shell/services.cjs'

function fixture(t) {
  const key = randomUUID()
  const passphrase = randomUUID()
  const storage = {
    isEncryptionAvailable: () => true,
    getSelectedStorageBackend: () => 'gnome_libsecret',
    encryptString: (text) => Buffer.from(text),
    decryptString: (bytes) => bytes.toString(),
  }
  const services = new Services('.', storage, null, () => {
    throw Error('Unexpected request')
  })
  const chat = {
    protocol: 'openai',
    url: 'https://example.invalid/',
    auth: 'Bearer',
    model: 'test',
    price: 1,
    outputPrice: 2,
  }
  chat.secret = services.seal(chat, { key })
  const state = { ...mobileServiceDefaults(), chat }
  state.speech = { ...chat, secret: services.seal(chat, { path: 'unused' }), linked: true }
  services.transaction = async (fn) => {
    const snapshot = structuredClone(state)
    fn?.(snapshot)
    Object.assign(state, snapshot)
    return snapshot
  }
  const messages = []
  const dialog = {
    showMessageBox: async (_, options) => {
      messages.push(options)
      return { response: 1 }
    },
    showOpenDialog: async () => ({ filePaths: ['memory.tmvault'] }),
    showSaveDialog: async () => ({ filePath: 'memory.tmvault' }),
  }
  services.files = { dialog, window: () => null }
  let payload
  const memory = {
    readArchive: async () => Buffer.from(payload),
    saveArchive: async (_, bytes) => {
      payload = bytes
    },
  }
  const transfer = vault.transfer
  t.mock.method(vault, 'transfer', (s, p, v) => transfer(s, p, v, memory))
  const request = (op, extra = {}) =>
    services.call({
      op,
      revision: state.revision,
      confirmed: true,
      passphrase,
      ids: ['chat'],
      ...extra,
    })
  return { request, state, services, dialog, messages, key, passphrase, bytes: () => payload }
}

test('inactive providers are individually selectable in the encrypted vault, and linked files stay local', async (t) => {
  const { request, state, services, key, bytes } = fixture(t)
  state.providers = [
    { kind: 'chat', value: structuredClone(state.chat) },
    { kind: 'speech', value: structuredClone(state.speech) },
  ]
  state.chat = null
  await assert.rejects(request('vaultExport', { ids: ['provider/speech/openai'] }))
  assert.deepEqual(await request('vaultExport', { ids: ['provider/chat/openai'] }), { count: 1 })
  assert.equal(bytes().includes(key), false)
  await request('vaultImport')
  assert.equal(state.chat, null)
  assert.equal(state.profiles.length, 1)
  assert.equal(services.openCredential(state.profiles[0].value).key, key)
})
test('portable credentials stay out of plain data and require two independent confirmations', async (t) => {
  const { request, state, messages, key, passphrase, bytes, services } = fixture(t)
  const prior = structuredClone(state)
  const result = await request('vaultExport')
  assert.deepEqual(result, { count: 1 })
  for (const needle of [passphrase, key, 'example.invalid', 'unused'])
    assert.equal(bytes().includes(needle), false)
  assert.deepEqual(state, prior)
  assert.deepEqual(await request('vaultImport'), { count: 1 })
  assert.deepEqual(state.chat, prior.chat)
  assert.equal(state.profiles.length, 1)
  assert.equal(state.revision, 1)
  const imported = state.profiles[0].value
  assert.equal(
    JSON.parse(services.storage.decryptString(Buffer.from(imported.secret, 'base64'))).key === key,
    true,
  )
  assert.equal(imported.url, prior.chat.url)
  assert.equal(messages.length, 2)
  assert.ok(
    messages.every((m) => m.defaultId === 0 && m.detail.includes('https://example.invalid')),
  )
  assert.equal(JSON.stringify(messages).includes(key), false)
  await request('vaultImport')
  assert.notEqual(state.profiles[0].name, state.profiles[1].name)
})

test('wrong password, damaged archive, stale revision and refusal leave existing accounts intact', async (t) => {
  const { request, state, dialog, bytes } = fixture(t)
  const before = structuredClone(state)
  await request('vaultExport')
  await assert.rejects(request('vaultImport', { passphrase: randomUUID() }), /导入未完成/)
  bytes()[bytes().length - 1] ^= 1
  await assert.rejects(request('vaultImport'), /导入未完成/)
  await assert.rejects(request('vaultImport', { revision: 4 }), /导入未完成/)
  bytes()[bytes().length - 1] ^= 1
  dialog.showMessageBox = async () => ({ response: 0 })
  assert.equal(await request('vaultImport'), null)
  assert.deepEqual(state, before)
})

test('excludes linked sources even with a forged flag, altered endpoints and conflicting requests', async (t) => {
  const { request, state, bytes } = fixture(t)
  await assert.rejects(request('vaultExport', { confirmed: false }), /确认范围/)
  await assert.rejects(request('vaultExport', { passphrase: 'short' }), /密码/)
  await assert.rejects(request('vaultExport', { ids: ['speech'] }), /导出未完成/)
  const first = request('vaultExport')
  await assert.rejects(request('vaultExport'), /正在进行/)
  await first
  assert.ok(bytes())
  state.chat.url = 'https://changed.invalid/'
  await assert.rejects(request('vaultExport'), /导出未完成/)
  state.chat.url = 'https://example.invalid/'
  state.chat.secret = state.speech.secret
  await assert.rejects(request('vaultExport'), /导出未完成/)
  await assert.rejects(vault.saveArchive('never-create.tmvault', Buffer.alloc(0)))
})
