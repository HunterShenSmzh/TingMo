import { _electron as electron } from 'playwright-core'
import { mkdir, mkdtemp, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'
import assert from 'node:assert/strict'
import { themes } from '../ui/palette.mjs'

const project = fileURLToPath(new URL('../', import.meta.url))
const output = join(project, 'build', 'ui-test')
await mkdir(output, { recursive: true })
const dir = await mkdtemp(join(output, 'art-'))
const errors = []
let app, page
async function run() {
  app = await electron.launch({
    cwd: project,
    args: [
      '.',
      '--ui-test',
      '--mute-audio',
      '--disable-gpu',
      '--user-data-dir=' + join(dir, 'studio'),
      '--data-dir=' + dir,
    ],
    timeout: 25000,
  })
  page = await app.firstWindow()
  page.setDefaultTimeout(12000)
  page.on('pageerror', (e) => errors.push(e.message))
  page.on('console', (m) => {
    if (m.type() === 'error') errors.push(m.text())
  })
  await page.waitForSelector('[data-ready=true]', { timeout: 22000 })
}
async function end() {
  if (!app) return
  await app
    .evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0]?.destroy())
    .catch(() => {})
  await app.close().catch(() => {})
  app = null
}
const click = (selector) => page.locator(selector).click()
async function shot(name) {
  await page.screenshot({ path: join(output, name + '.png'), scale: 'css', animations: 'disabled' })
}
async function waitArt(kind) {
  await page.waitForFunction(
    (k) =>
      document.querySelector('#tm-afterglow').dataset.backdrop === k &&
      !document.querySelector('.artwork').getAnimations({ subtree: true }).length,
    kind,
  )
}
async function pick(path) {
  await app.evaluate(({ dialog }, file) => {
    dialog.showOpenDialog = async () => ({ filePaths: [file], canceled: false })
  }, path)
}
async function makePng(selector, name) {
  const data = await page.locator(selector).evaluate((c) => c.toDataURL('image/png').split(',')[1])
  const path = join(dir, name + '.png')
  await writeFile(path, Buffer.from(data, 'base64'))
  return path
}
async function screen(name) {
  await click('[data-screen="' + name + '"]')
  await page.waitForSelector('[data-page="' + name + '"][data-busy=false]')
}
try {
  await run()
  await page.waitForSelector('.volume:nth-child(6) canvas[width="432"]')
  await makePng('.volume:nth-child(3) canvas', '深林回响')
  const alt = join(dir, 'alternative.png')
  const alternateCover = await page.evaluate(async () => {
    const { cover } = await import('./art.mjs')
    const canvas = document.createElement('canvas')
    canvas.width = 432
    canvas.height = 600
    cover(canvas, 1, null, '深林回响')
    return canvas.toDataURL('image/png').split(',')[1]
  })
  await writeFile(alt, Buffer.from(alternateCover, 'base64'))
  const banner = await makePng('.artwork canvas:first-child', 'banner')
  for (const i of [1, 2, 3, 4, 5]) {
    await page.locator('.volume').nth(i).hover()
    await waitArt('scene-' + i)
    assert.equal(await page.textContent('.hero h1'), themes[i].title)
    await shot('scene-' + i)
  }
  await page.keyboard.press('Escape')
  await waitArt('scene-0')
  assert.equal((await page.evaluate(() => window.tingmo.call('library'))).books.length, 0)
  console.log('PASS six hover scenes, ESC restore and preview without import')
  const sample = join(dir, '深林回响.txt')
  await writeFile(sample, '第一章 树梢\n春天回到了河岸。')
  await pick(sample)
  await click('.import')
  await page.waitForSelector('[data-page=read][data-busy=false]')
  await waitArt('cover')
  const hue = () =>
    page.evaluate(() => document.querySelector('#tm-afterglow').style.getPropertyValue('--art-hue'))
  const before = await hue()
  await screen('studio')
  assert.equal(await hue(), before)
  await screen('shelf')
  await waitArt('cover')
  await shot('cover')
  await click('.editArt')
  await pick(alt)
  await click('[data-choose=cover]')
  await page.waitForSelector('[data-clear=cover]:enabled')
  await shot('art-options')
  await click('.artSave')
  await page.waitForSelector('.artDialog:not([open])', { state: 'attached' })
  await waitArt('cover')
  assert.notEqual(await hue(), before)
  await page.locator('.volume').first().click({ button: 'right' })
  await pick(banner)
  await click('[data-choose=banner]')
  await page.waitForSelector('[data-clear=banner]:enabled')
  await click('.artSave')
  await waitArt('banner')
  await screen('settings')
  await page.selectOption('[data-pref=backdrop]', '3')
  await waitArt('scene-3')
  await page.check('[data-pref=reduced]')
  await screen('shelf')
  await waitArt('scene-3')
  await end()
  await run()
  await waitArt('scene-3')
  await screen('settings')
  await page.selectOption('[data-pref=backdrop]', 'auto')
  await waitArt('banner')
  await screen('shelf')
  await click('.editArt')
  await click('[data-clear=banner]')
  await click('[data-clear=cover]')
  await page.waitForSelector('[data-clear=cover]:disabled')
  await click('.artSave')
  await waitArt('cover')
  assert.equal(await hue(), before)
  assert.deepEqual(errors, [])
  console.log(
    'PASS sidecar, inherited theme, custom cover and banner, fixed theme, restart, restoration',
  )
} catch (e) {
  console.log(errors)
  if (page && !page.isClosed()) await shot('art-failure').catch(() => {})
  throw e
} finally {
  await end()
}
