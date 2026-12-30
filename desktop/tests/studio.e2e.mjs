import { _electron as electron } from 'playwright-core'
import { mkdir, mkdtemp, readFile, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'
import assert from 'node:assert/strict'
import { encodeWave } from '../ui/pcm.mjs'

const project = fileURLToPath(new URL('../', import.meta.url))
const output = join(project, 'build', 'ui-test')
await mkdir(output, { recursive: true })
const folder = await mkdtemp(join(output, 'session-'))
const sample = join(folder, '试读.txt')
const wav = join(folder, '本地静音.wav'),
  save = join(folder, '导出.wav')
await writeFile(wav, encodeWave({ sampleRate: 24000, channels: [new Float32Array(24000)] }))
const body =
  Array.from(
    { length: 18 },
    (_, i) =>
      '第 ' +
      (i + 1) +
      ' 段风吹过窗台。林夏说：“听见了吗？”\n树叶𠀀落在石阶上，玻璃窗里映着码头的灯。',
  ).join('\n') + '\n<script>书里的标签只是文字</script>'
await writeFile(
  sample,
  Array.from({ length: 16 }, (_, i) => '第' + (i + 1) + '章 风与海\n' + body).join('\n'),
)
const errors = []
let app, page
async function shot(key) {
  await page.screenshot({ path: join(output, key + '.png'), animations: 'disabled', scale: 'css' })
}
const click = (s) => page.locator(s).click({ timeout: 6000 })
const idle = () =>
  page.waitForFunction(() => document.querySelector('#tm-afterglow').dataset.busy !== 'true')
async function screen(name) {
  await idle()
  await click('[data-screen="' + name + '"]')
  await page.waitForSelector('[data-page="' + name + '"][data-busy=false]')
}
async function open() {
  app = await electron.launch({
    cwd: project,
    args: [
      '.',
      '--ui-test',
      '--mute-audio',
      '--disable-gpu',
      '--user-data-dir=' + join(folder, 'studio'),
      '--data-dir=' + folder,
    ],
    timeout: 20000,
  })
  page = await app.firstWindow({ timeout: 14000 })
  page.setDefaultTimeout(7500)
  page.on('pageerror', (e) => {
    console.log('renderer error:', e.message)
    errors.push(e.message)
  })
  page.on('console', (m) => {
    if (m.type() === 'error') {
      console.log('console:', m.text().slice(0, 500))
      errors.push(m.text())
    }
  })
  page.on('requestfailed', (r) => console.log('failed request', r.url().slice(0, 120)))
  await page.waitForSelector('[data-ready=true]', { timeout: 15500 })
}
async function close() {
  if (!app) return
  await app
    .evaluate(({ BrowserWindow }) => {
      for (const w of BrowserWindow.getAllWindows()) w.destroy()
    })
    .catch(() => {})
  await app.close().catch(() => {})
  app = null
}
async function pick(file) {
  await app.evaluate(({ dialog }, path) => {
    dialog.showOpenDialog = async () => ({ filePaths: [path], canceled: false })
  }, file)
}
try {
  await open()
  assert.equal(await page.locator('.volume').count(), 6)
  await page.waitForSelector('.jacket canvas[width="432"]')
  await shot('shelf')
  await click('.enter')
  await page.waitForFunction(() =>
    document
      .querySelector('foliate-view')
      ?.renderer?.getContents()?.[0]
      ?.doc?.querySelector('article')
      ?.textContent.includes('汽笛'),
  )
  await shot('reader')
  await click('.mark')
  await page.waitForSelector('.mark[aria-pressed=true]')
  await screen('studio')
  await click('.cliplist button:nth-child(4)')
  await page.fill('.role', '周屿')
  await page.locator('.role').blur()
  await page.fill('.speech', '林夏在岸边停下脚步。')
  await page.locator('.speech').blur()
  await click('.ok')
  await page.waitForSelector('.ok[aria-pressed=true]')
  await shot('studio')
  await screen('settings')
  await page.keyboard.press('Control+f')
  await page.waitForSelector('.settingsSearch input:focus')
  await page.keyboard.type('MOSS')
  assert.ok(await page.isVisible('[data-service=speech]'))
  assert.ok(await page.isVisible('.settingHit[data-service=speech]'))
  await page.keyboard.press('Enter')
  await page.waitForSelector('.settingHit[data-service=speech]:focus')
  assert.ok(await page.isHidden('[data-category=read]'))
  await page.fill('.settingsSearch input', 'no-such-setting')
  await page.waitForSelector('.settingsEmpty')
  await page.keyboard.press('Escape')
  await page.waitForSelector('[data-category=look]')
  await page.locator('[aria-controls=setting-look]').click()
  await page.waitForFunction(
    () => document.getElementById('setting-look').getBoundingClientRect().top < 220,
  )
  await page.selectOption('[data-pref=theme]', 'dark')
  await page.check('[data-pref=resume]')
  await shot('settings')
  const haveSpeech = await page.locator('[data-pref=voice]').inputValue()
  if (haveSpeech) {
    await screen('studio')
    const initialPosition = Number(await page.inputValue('.wave input'))
    await click('.preview')
    await page.waitForSelector('.playing')
    await page.waitForFunction(
      (start) => document.querySelector('.wave input').valueAsNumber > start + 0.02,
      initialPosition,
    )
    const held = await page.evaluate(async () => {
      const button = document.querySelector('.go')
      const seek = document.querySelector('.wave input')
      await button.onclick()
      await new Promise(requestAnimationFrame)
      const at = seek.valueAsNumber
      await new Promise(requestAnimationFrame)
      const stopped = seek.valueAsNumber === at && button.getAttribute('aria-label') === '继续播放'
      await button.onclick()
      return { stopped, at }
    })
    assert.ok(held.stopped)
    await page.waitForFunction(
      (at) => document.querySelector('.wave input').valueAsNumber > at,
      held.at,
    )
    await page.waitForFunction(() => !document.querySelector('.playing'), null, { timeout: 12000 })
    const take = () =>
      page.evaluate(async () => {
        const book = (await window.tingmo.call('library')).activeBook
        const id = Number(document.querySelector('.details h3 span').textContent.match(/\d+/)[0])
        const recording = await window.tingmo.call('speakCue', { book, chapter: 1, id, speech: {} })
        return { current: recording.current, previous: recording.previous }
      })
    const original = await take()
    await page.fill('.speech', '风停了。')
    await page.locator('.speech').blur()
    await click('.retakeCue')
    await page.waitForFunction(() =>
      document.querySelector('.toast').textContent.includes('本句重配完成'),
    )
    const changed = await take()
    assert.notEqual(changed.current, original.current)
    assert.equal(changed.previous, original.current)
    await click('.restoreCue')
    await page.waitForFunction(() =>
      document.querySelector('.toast').textContent.includes('已恢复上一版录音'),
    )
    assert.deepEqual(await take(), { current: original.current, previous: changed.current })
    assert.equal(await page.inputValue('.speech'), '林夏在岸边停下脚步。')
    await page.waitForSelector('.ok[aria-pressed=true]')
    await click('.produce')
    await page.waitForSelector('.localChapter')
    assert.equal(await page.innerText('.tmPanel .submit'), '配置语音服务')
    await click('.localChapter')
    await page.waitForSelector('.audio-page:not([hidden])', { timeout: 60000 })
    await page.waitForSelector('.toast[hidden]', { state: 'attached', timeout: 6000 })
    await shot('chapter-audio')
    console.log('PASS local chapter synthesis')
  } else console.log('SKIP no local narrator')
  await screen('audio')
  await pick(wav)
  await click('.importAudio')
  await page.waitForFunction(() =>
    document.querySelector('.trackinfo h3').textContent.includes('本地静音'),
  )
  await page.fill('.end', '0.5')
  await page.locator('.end').blur()
  await page.locator('.edgeEnd').press('ArrowLeft')
  assert.equal(await page.inputValue('.end'), '0.499')
  await page.locator('.edgeEnd').press('Shift+ArrowLeft')
  assert.equal(await page.inputValue('.end'), '0.489')
  await page.locator('.edgeEnd').press('Shift+ArrowRight')
  await page.locator('.edgeEnd').press('ArrowRight')
  assert.equal(await page.inputValue('.end'), '0.500')
  const widths = await page
    .locator('.clipTransport button:visible')
    .evaluateAll((nodes) => nodes.every((n) => n.scrollWidth <= n.clientWidth + 1))
  assert.ok(widths)
  await click('[data-op=trim]')
  await click('.undo')
  await click('.redo')
  await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].close())
  await page.waitForSelector('.confirm[open]')
  await click('.decline')
  await app.evaluate(({ dialog }, filePath) => {
    dialog.showSaveDialog = async () => ({ filePath, canceled: false })
  }, save)
  await click('.exportAudio')
  await page.waitForFunction(() => document.querySelector('.toast').textContent.includes('已导出'))
  const bytes = await readFile(save)
  assert.equal(bytes.toString('ascii', 0, 4), 'RIFF')
  assert.equal(bytes.length, 44 + bytes.readUInt32LE(24))
  assert.equal((await readFile(wav)).length, 48044)
  console.log('PASS trim, undo, redo, exit guard, WAV length and source preservation')
  await screen('settings')
  await page.selectOption('[data-pref=flow]', 'paginated')
  await screen('shelf')
  await pick(sample)
  await click('.import')
  await page.waitForSelector('.reader:not([hidden])')
  await idle()
  const article = await page.evaluate(() => {
    const doc = document.querySelector('foliate-view').renderer.getContents()[0].doc
    return [
      doc.querySelector('article').textContent.includes('<script>'),
      doc.querySelectorAll('script').length,
      doc.defaultView.getComputedStyle(doc.body).backgroundColor,
    ]
  })
  // Night paper has its own palette independent of the dark application chrome.
  assert.deepEqual(article, [true, 0, 'rgb(21, 25, 24)'])
  await click('.nextPage')
  await page.waitForFunction(() => document.querySelector('foliate-view').renderer.page > 1)
  await shot('paginated')
  await screen('settings')
  await page.selectOption('[data-pref=flow]', 'scrolled')
  await screen('read')
  await click('.navToggle')
  await page.waitForFunction(() => document.querySelectorAll('.entries button').length === 16)
  await click('.entries button:nth-child(16)')
  await page.waitForSelector('.entries button:nth-child(16)[aria-pressed=true]')
  await screen('studio')
  await click('.cliplist button:nth-child(25)')
  await click('.prevChapter')
  await page.waitForSelector('.entries button:nth-child(15)[aria-pressed=true]')
  await click('.nextChapter')
  await page.waitForSelector('.cliplist button:nth-child(25)[aria-pressed=true]')
  await screen('read')
  await shot('long-reader')
  await screen('shelf')
  await page.waitForSelector('.volume:nth-child(2)')
  const closed = page.waitForEvent('close')
  await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].close())
  await closed
  await close()
  await open()
  await page.waitForSelector('.reader:not([hidden])')
  assert.equal(await page.locator('.chapterName').textContent(), '试读')
  await screen('studio')
  await page.waitForSelector('.cliplist button:nth-child(25)[aria-pressed=true]')
  await screen('shelf')
  await page.locator('.volume').filter({ hasText: '雾港来信' }).click()
  await screen('studio')
  await page.waitForSelector('.cliplist button:nth-child(4)[aria-pressed=true]')
  assert.equal(await page.inputValue('.role'), '周屿')
  assert.equal(await page.inputValue('.speech'), '林夏在岸边停下脚步。')
  assert.equal(await page.getAttribute('.ok', 'aria-pressed'), 'true')
  await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].setSize(780, 620))
  await page.waitForFunction(() => innerWidth <= 780)
  await shot('compact')
  assert.equal(
    await page.evaluate(() =>
      ['.desk', '.details', '.cliplist', '.player'].every((s) => {
        const panel = document.querySelector(s)
        return panel.scrollWidth <= panel.clientWidth + 1
      }),
    ),
    true,
  )
  assert.equal(
    await page.evaluate(() => document.querySelector('#tm-afterglow').style.colorScheme),
    'dark',
  )
  assert.deepEqual(errors, [])
  console.log(
    'PASS native window, shelf, anchors, bookmarks, script, settings, audio, export, restart',
  )
} catch (e) {
  if (page && !page.isClosed()) {
    console.log(
      await page
        .evaluate(() => [
          document.querySelector('.toast')?.textContent,
          document.body.innerText.slice(0, 380),
        ])
        .catch(() => null),
    )
    await shot('error').catch(() => {})
  }
  throw e
} finally {
  await close()
}
