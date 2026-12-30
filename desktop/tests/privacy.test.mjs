import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtemp, writeFile, readFile, readdir, unlink, rmdir } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { privacyStore, privacyControl } from '../shell/privacy.cjs'

const window = { isDestroyed: () => false, isFocused: () => true }
async function fixture(enabled = true, delay = 30) {
  let saved = { enabled, delay },
    time = 0,
    protect,
    visible = !enabled,
    accept = true,
    fire
  const controller = await privacyControl({
    store: {
      load: async () => saved,
      save: async (value) => {
        saved = value
      },
    },
    verify: async () => await accept,
    protect: (value) => {
      protect = value
    },
    reveal: () => {
      visible = true
    },
    cover: () => {
      visible = false
    },
    now: () => time,
    after: (fn) => {
      fire = fn
      return 1
    },
    cancel: () => {
      fire = undefined
    },
  })
  return {
    controller,
    command: (action, extra) => controller.command({ action, ...extra }, window),
    answer: (value) => {
      accept = value
    },
    advance: (ms) => {
      time += ms
    },
    expire: () => fire?.(),
    state: () => ({ saved, visible, protect }),
  }
}
test('locked startup and interrupted or cancelled identity verification never reveal the library', async () => {
  const f = await fixture()
  assert.equal(f.controller.locked, true)
  await assert.rejects(f.command('save', { enabled: false, delay: 30 }), /解锁/)
  let resolve
  f.answer(
    new Promise((r) => {
      resolve = r
    }),
  )
  const pending = f.controller.unlock(window)
  await assert.rejects(f.controller.unlock(window), /当前/)
  f.controller.lock()
  resolve(true)
  await assert.rejects(pending, /身份验证/)
  f.answer(false)
  await assert.rejects(f.controller.unlock(window), /身份验证/)
  assert.equal(f.state().visible, false)
  f.answer(true)
  await f.controller.unlock(window)
  assert.equal(f.state().visible, true)
  assert.equal(f.state().protect, true)
})
test('lock uses elapsed time across suspended timers, protects settings when locked, and authenticates changes', async () => {
  const f = await fixture(false)
  f.answer(false)
  await assert.rejects(f.command('save', { enabled: true, delay: 30 }))
  assert.equal(f.state().saved.enabled, false)
  f.answer(true)
  await f.command('save', { enabled: true, delay: 30 })
  await f.command('page', { settings: true })
  assert.equal(f.state().protect, false)
  f.controller.background()
  f.advance(29999)
  f.controller.foreground()
  f.expire()
  assert.equal(f.controller.locked, false)
  f.controller.background()
  f.advance(30000)
  f.controller.foreground()
  assert.deepEqual(f.state(), {
    saved: { enabled: true, delay: 30 },
    visible: false,
    protect: true,
  })
  await f.controller.unlock(window)
  f.answer(false)
  await assert.rejects(f.command('save', { enabled: false, delay: 30 }))
  assert.equal(f.state().saved.enabled, true)
  f.answer(true)
  await f.command('save', { enabled: true, delay: 0 })
  f.controller.background()
  assert.equal(f.controller.locked, true)
})
test('privacy stays on this computer and a damaged preference stays locked', async (t) => {
  const root = await mkdtemp(join(tmpdir(), 'tingmo-lock-'))
  const file = join(root, 'privacy.json')
  t.after(async () => {
    await unlink(file)
    await rmdir(root)
  })
  const store = privacyStore(root)
  assert.equal((await store.load()).enabled, false)
  await store.save({ enabled: true, delay: 120, ignored: 'no' })
  assert.deepEqual(JSON.parse(await readFile(file, 'utf8')), { enabled: true, delay: 120 })
  assert.deepEqual(await readdir(root), ['privacy.json'])
  await assert.rejects(store.save({ enabled: false, delay: -1 }))
  assert.equal((await store.load()).enabled, true)
  await writeFile(file, '{')
  assert.deepEqual(await store.load(), { enabled: true, delay: 0 })
})
