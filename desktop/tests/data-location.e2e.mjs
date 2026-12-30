import { _electron as electron } from 'playwright-core'
import assert from 'node:assert/strict'
import { mkdir, mkdtemp, readFile, stat, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { encodeWave } from '../ui/pcm.mjs'

const cwd = fileURLToPath(new URL('../', import.meta.url))
const out = join(cwd, 'build', 'ui-test')
await mkdir(out, { recursive: true })
const root = await mkdtemp(join(out, 'location-'))
const home = join(root, 'original'),
  destination = join(root, '新位置')
await mkdir(destination)
const appData = join(destination, '听墨数据')
let app, page
const errors = []
async function launch() {
  app = await electron.launch({
    cwd,
    args: [
      '.',
      '--ui-test',
      '--disable-gpu',
      '--mute-audio',
      '--user-data-dir=' + join(home, 'studio'),
      '--data-dir=' + home,
    ],
  })
  page = await app.firstWindow()
  page.on('pageerror', (e) => errors.push(e.message))
  page.setDefaultTimeout(18000)
  await page.waitForSelector('[data-ready=true]')
}
const call = (m, p = {}) => page.evaluate(([m, p]) => window.tingmo.call(m, p), [m, p])
const click = (s) => page.locator(s).first().click()
const choose = (path) =>
  app.evaluate(({ dialog }, path) => {
    dialog.showOpenDialog = async () => ({ canceled: false, filePaths: [path] })
  }, path)
const confirm = (choice) =>
  app.evaluate(({ dialog }, response) => {
    dialog.showMessageBox = async (_win, options) => {
      if (options.defaultId !== 0 || !options.detail.includes('所有原文件都会保留'))
        throw Error('移出提示错误')
      return { response }
    }
  }, choice)
const shot = async (name) => {
  await page.waitForTimeout(300)
  await page.screenshot({ path: join(out, name + '.png'), animations: 'disabled', scale: 'css' })
}
const clip = (dir, id) => join(dir, 'recordings', id + '.wav')
const open = async (book) => {
  const point = { book, chapter: 1, id: 1 }
  await call('open', { ...point, mode: 'studio' })
  return point
}
const fill = (point) => call('speakCue', { ...point, speech: { text: '', silent: true } })
try {
  await launch()
  const original = join(root, '海上来信.txt')
  const text = '第一章 甲板\n今天收到了海边寄来的信。'
  await writeFile(original, text)
  await choose(original)
  await click('.import')
  await page.waitForSelector('[data-page=read][data-busy=false]')
  const removed = (await call('library')).books.find((b) => b.title === '海上来信')
  const kept = await call('importText', { title: '留在书架', text: '云朵跟着风向东飘。' })
  const first = await open(removed.id),
    second = await open(kept.id)
  const shared = (await fill(first)).current
  assert.equal((await fill(second)).current, shared)
  const wave = encodeWave({ sampleRate: 24000, channels: [new Float32Array(12000).fill(0.1)] })
  const take = await page.evaluate(
    ({ first, shared, wave }) =>
      window.tingmo.call('applyCue', {
        ...first,
        version: shared,
        bytes: Uint8Array.from(wave),
      }),
    { first, shared, wave: Array.from(new Uint8Array(wave)) },
  )
  assert.equal(take.previous, shared)
  await click('[data-screen=shelf]')
  await page.waitForSelector('[data-page=shelf][data-busy=false]')
  await page.fill('.librarySearch input', removed.title)
  await page.waitForFunction(
    (title) => document.querySelector('.hero h1').textContent === title,
    removed.title,
  )
  await click('.bookInfo')
  await click('.bookShortcuts .removeBook')
  const toggle = page.locator('.removeBooks [name=cleanAudio]')
  await page.waitForSelector('.removeBooks .submit:enabled')
  assert.ok(await toggle.isChecked())
  assert.equal(await page.locator('.removeBooks [name=trash]').count(), 0)
  assert.match(await page.textContent('.audioEstimate'), /1 个独占文件/)
  await toggle.uncheck()
  assert.match(await page.textContent('.audioEstimate'), /预计释放 0 B/)
  await toggle.check()
  await shot('remove-audio')
  await confirm(1)
  await click('.removeBooks .submit')
  await page.waitForSelector('.removeBooks', { state: 'detached' })
  assert.equal(await readFile(original, 'utf8'), text)
  await assert.rejects(stat(clip(home, take.current)), { code: 'ENOENT' })
  assert.equal((await call('readCue', second)).current, shared)
  console.log('PASS shelf removal preserves original and shared audio, removes exclusive version')
  await click('[data-screen=settings]')
  await page.waitForSelector('[data-page=settings][data-busy=false]')
  await click('[aria-controls=setting-audio]')
  assert.equal(await page.textContent('.dataPath'), home)
  await shot('data-location')
  await choose(destination)
  await click('.changeLocation')
  await page.waitForSelector('.locationReview')
  assert.equal(await page.textContent('.locationTarget'), appData)
  await shot('data-location-review')
  await click('.tmPanel .cancelPanel')
  await assert.rejects(stat(appData), { code: 'ENOENT' })
  await click('.changeLocation')
  await page.waitForSelector('.locationReview')
  const stopped = app.waitForEvent('close', { timeout: 18000 })
  await click('.tmPanel .submit')
  try {
    await stopped
  } catch (e) {
    console.log(await page.textContent('.panelError', { timeout: 600 }).catch(() => ''))
    throw e
  }
  app = null
  assert.deepEqual(await readFile(clip(appData, shared)), await readFile(clip(home, shared)))
  await launch()
  assert.equal((await call('dataLocation', { action: 'current' })).directory, appData)
  const library = await call('library')
  assert.ok(library.books.some((b) => b.id === kept.id))
  assert.ok(!library.books.some((b) => b.id === removed.id))
  assert.equal((await call('readCue', second)).current, shared)
  assert.equal(await readFile(original, 'utf8'), text)
  const books = [kept.id]
  const preview = await call('removeBooks', { action: 'inspect', books })
  assert.equal(preview.audio.files, 1)
  await confirm(1)
  await call('removeBooks', { action: 'remove', books, token: preview.token, cleanAudio: false })
  assert.deepEqual(await readFile(clip(appData, shared)), await readFile(clip(home, shared)))
  assert.equal((await call('library')).books.length, 0)
  assert.deepEqual(errors, [])
  console.log(
    'PASS location cancel, verified copy, reopening relocated book and playing from its recording store',
  )
} finally {
  if (app) {
    await app
      .evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0]?.destroy())
      .catch(() => {})
    await app.close().catch(() => {})
  }
}
