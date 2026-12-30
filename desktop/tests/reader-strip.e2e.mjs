import assert from 'node:assert/strict'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { encodeWave } from '../ui/pcm.mjs'

export async function verifyReaderStrip(app, page, root) {
  const sandbox = resolve(fileURLToPath(new URL('../build/ui-test/', import.meta.url)))
  assert.equal(dirname(resolve(root)), sandbox)
  const runner = await app.evaluate(({ app }) => ({
    dir: app.getPath('userData'),
    testing: process.argv.includes('--ui-test'),
  }))
  assert.ok(runner.testing)
  assert.equal(resolve(runner.dir), resolve(root, 'active', 'studio'))
  const call = (method, params = {}) =>
    page.evaluate(([m, p]) => window.tingmo.call(m, p), [method, params])
  const click = (s) => page.locator(s).click()
  const wait = (s) => page.waitForSelector(s)
  const screen = async (name) => {
    await click('[data-screen=' + name + ']')
    await wait('[data-page=' + name + '][data-busy=false]')
  }
  const title = '书灯下的航线'
  const { id: book } = await call('importText', {
    title,
    text:
      '第一章 潮声\n潮声入夜。\n第二章 长街\n' +
      '🌊远处的灯光落在街面。\n'.repeat(90) +
      '第三章 清晨\n风又一次吹来。',
  })
  const before = await call('open', { book, chapter: 1, mode: 'peek' })
  const scope = { book, chapter: 1, id: before.cues[0].id }
  const bytes = Buffer.from(
    encodeWave({ sampleRate: 24000, channels: [new Float32Array(360000).fill(0.02)] }),
  ).toString('base64')
  await page.evaluate(
    async ({ scope, bytes }) => {
      const { current } = await window.tingmo.call('speakCue', {
        ...scope,
        speech: { silent: true, text: '' },
      })
      await window.tingmo.call('applyCue', {
        ...scope,
        version: current,
        bytes: Uint8Array.from(atob(bytes), (c) => c.charCodeAt(0)),
      })
    },
    { scope, bytes },
  )
  await screen('settings')
  await page.selectOption('[data-pref=flow]', 'scrolled')
  await page.check('[data-pref=continuousReading]')
  await page.check('[data-pref=readerAwake]')
  await page.selectOption('[data-pref=readerAwakeMinutes]', '3')
  await page.locator('.prefs [data-pref=readerBrightness]').evaluate((el) => {
    el.value = 77
    el.dispatchEvent(new Event('change'))
  })
  await screen('shelf')
  await page.fill('.librarySearch input', title)
  await click('.covers .volume')
  const ready = '[data-page=read][data-busy=false]'
  await wait(ready + ' .chapterhead h2:has-text("潮声")')
  const initial = await page.evaluate(() => {
    const v = document.querySelector('foliate-view')
    const r = v.renderer,
      doc = r.getContents()[0].doc
    const top = doc.defaultView.frameElement.getBoundingClientRect().top
    const y = r.getBoundingClientRect()
    const parts = [...doc.querySelectorAll('article')]
    return {
      articles: parts.map((p) => p.dataset.chapter),
      visible: parts.map((p) => {
        const rect = p.getBoundingClientRect()
        return rect.bottom + top > y.top && rect.top + top < y.bottom
      }),
      light: document.querySelector('.reader').style.filter,
      starts: parts[1]?.textContent.slice(0, 30),
    }
  })
  assert.deepEqual(initial.articles, ['1', '2', '3'])
  assert.deepEqual(initial.visible.slice(0, 2), [true, true])
  assert.match(initial.starts, /🌊远处/)
  assert.equal(initial.light, 'brightness(77%)')
  const overview = await call('bookOverview', { book })
  assert.equal(overview.chapters[1].total, 0)
  await click('.go')
  await wait('.playing .readerFollow[aria-pressed=true]')
  await click('.readerFollow')
  await wait('.readerReturn')
  await click('.nextChapter')
  await wait(ready + ' .chapterhead h2:has-text("长街")')
  await wait('.playing .readerFollow[aria-pressed=false]')
  await click('.go')
  await wait('.go[aria-label=继续播放]')
  assert.match(await page.textContent('.readingSound span'), /第 1 章/)
  const pausedAt = () => page.inputValue('.player .wave input')
  await page.evaluate(
    () => new Promise((done) => requestAnimationFrame(() => requestAnimationFrame(done))),
  )
  const pausedTime = await pausedAt()
  await click('.chapterbar .directRead')
  await wait('.pageSummary:has-text("长街")')
  await page.keyboard.press('Escape')
  await wait('.readerFollow[aria-pressed=false]')
  await wait('.go[aria-label=继续播放]')
  assert.equal(await pausedAt(), pausedTime)
  await click('.readerReturn')
  await wait(ready + ' .chapterhead h2:has-text("潮声")')
  await wait('.readerFollow[aria-pressed=true]')
  await page.locator('.player .now').press('Enter')
  await click('#playerFocus .focusRead')
  await wait('.workspace .go[aria-label=继续播放]')
  await screen('settings')
  await click('.dockTitle')
  await wait(ready + ' .chapterhead h2:has-text("潮声")')
  await wait('.workspace .go[aria-label=继续播放]')
  assert.equal(await pausedAt(), pausedTime)
  await page.keyboard.press('Escape')
  await page.evaluate(async () => document.querySelector('foliate-view').renderer.next())
  await wait(ready + ' .chapterhead h2:has-text("长街")')
  await page.waitForFunction(
    async (id) => {
      const b = (await window.tingmo.call('library')).books.find((row) => row.id === id)
      return b.chapter === 2 && b.offset > 0 && b.listening?.chapter === 1
    },
    book,
    { polling: 120 },
  )
  await page.evaluate(async () => document.querySelector('foliate-view').renderer.prev())
  await wait(ready + ' .chapterhead h2:has-text("潮声")')
  await screen('settings')
  assert.equal(await page.inputValue('[data-pref=readerAwakeMinutes]'), '3')
  await page.selectOption('[data-pref=readerAwakeMinutes]', '0')
  await page.uncheck('[data-pref=readerAwake]')
  await page.waitForSelector('[data-pref=readerAwakeMinutes]:disabled')
  await page.locator('.prefs [data-pref=readerBrightness]').evaluate((el) => {
    el.value = 100
    el.dispatchEvent(new Event('change'))
  })
  console.log(
    'PASS scrolling chapter strip, local offsets, reading brightness and detaching/rejoining audio',
  )
}
