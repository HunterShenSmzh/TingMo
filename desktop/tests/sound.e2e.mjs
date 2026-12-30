import { _electron as electron } from 'playwright-core'
import assert from 'node:assert/strict'
import { mkdir, mkdtemp, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { encodeWave } from '../ui/pcm.mjs'

const cwd = fileURLToPath(new URL('../', import.meta.url))
const out = join(cwd, 'build', 'ui-test')
await mkdir(out, { recursive: true })
const dir = await mkdtemp(join(out, 'sound-'))
// The normal entry point always verifies real pack files. Only this isolated
// Electron process uses the in-memory catalogue and short synthetic buffers.
const file = join(dir, 'test.cjs')
const moduleAt = (name) => JSON.stringify(join(cwd, name))
await writeFile(
  file,
  `
  const {createSoundFixture}=require(${moduleAt('tests/sound-fixture.mjs')})
  require(${moduleAt('shell/sound-packs.cjs')}).createSoundPacks=()=>createSoundFixture({installed:false,holdDownload:true})
  require(${moduleAt('shell/main.cjs')})`,
)
const app = await electron.launch({
  cwd,
  args: [
    file,
    '--ui-test',
    '--test-agreement',
    '--mute-audio',
    '--disable-gpu',
    '--user-data-dir=' + join(dir, 'studio'),
    '--data-dir=' + dir,
  ],
  timeout: 35000,
})
const page = await app.firstWindow()
page.setDefaultTimeout(25000)
const errors = []
page.on('pageerror', (e) => errors.push(e.message))
const click = (s) => page.locator(s).first().click()
const gone = (s) => page.waitForSelector(s, { state: 'detached' })
const call = (m, p = {}) => page.evaluate(([m, p]) => window.tingmo.call(m, p), [m, p])
const shot = async (name) => {
  await page.waitForTimeout(350)
  await page.screenshot({ path: join(out, name + '.png'), animations: 'disabled', scale: 'css' })
}
try {
  await click('.welcomeAgreement .readAgreement')
  await page.waitForSelector('.agreementText')
  assert.match(await page.locator('.agreementText').textContent(), /非商业/)
  await click('.agreementText .submit')
  await click('.welcomeAgreement .submit')
  await page.waitForSelector('[data-ready=true]')
  assert.equal((await call('agreement', { action: 'state' })).accepted, true)
  await click('[data-screen=settings]')
  await click('.soundSetup')
  await shot('sound-pack-empty')
  await click('.soundDownload')
  await click('.confirm .agree')
  await page.waitForFunction(() =>
    document.querySelector('.packProgress')?.textContent.includes('3.0 MB'),
  )
  await click('.soundLibrary .dismiss')
  await gone('.soundLibrary')
  await click('.soundSetup')
  assert.match(await page.locator('.packProgress').textContent(), /3\.0 MB/)
  await click('.packProgress button')
  await page.waitForSelector('.packProgress', { state: 'hidden' })
  assert.equal(await page.isEnabled('.soundLibrary .goMix'), false)
  await click('.soundImport')
  await page.waitForSelector('.soundLibrary .goMix:enabled')
  await click('.soundAI')
  await page.waitForSelector('.soundLibrary .panelError:not([hidden])')
  assert.equal(await page.isChecked('.soundAI'), false)
  await click('.goMix')
  await click('[data-track=score] [type=checkbox]')
  await click('[data-track=scene] [type=checkbox]')
  await click('[data-track=score] .soundKinds button:last-child')
  await page.fill('.soundQuery', '长配')
  assert.equal(await page.locator('.soundBrowser .soundTitle').count(), 1)
  await click('.soundBrowser .soundTitle')
  await gone('.soundBrowser')
  await shot('sound-mix')
  await click('.soundMixer .dismiss')
  const { id: book } = await call('importText', {
    title: '夜雨',
    text: '第一章 灯光\n窗外细雨绵绵。小镇没有入睡。\n第二章 清晨\n晨光透过玻璃。',
  })
  const scope = { book, chapter: 1 }
  const plan = () => call('sound', { action: 'plan', ...scope })
  const open = () => call('open', { ...scope, mode: 'peek' })
  const cues = (await open()).cues
  const wave = Buffer.from(
    encodeWave({ channels: [new Float32Array(16000 * 40)], sampleRate: 16000 }),
  ).toString('base64')
  for (const { id } of cues) {
    await page.evaluate(
      async ({ spot, wave }) => {
        const { current } = await window.tingmo.call('speakCue', {
          ...spot,
          speech: { silent: true, text: '' },
        })
        await window.tingmo.call('applyCue', {
          ...spot,
          version: current,
          bytes: Uint8Array.from(atob(wave), (c) => c.charCodeAt(0)),
        })
      },
      { spot: { ...scope, id }, wave },
    )
  }
  const recordings = (await open()).cues.map((c) => c.current)
  await page.reload()
  await page.waitForSelector('[data-ready=true]')
  await click('[data-screen=studio]')
  await page.waitForSelector('[data-page=studio][data-busy=false]')
  await click('.cliplist button:nth-child(2)')
  await click('.scoreOpen')
  await click('.addSound')
  await page.fill('.soundQuery', '指节')
  await click('.soundBrowser .soundPreview')
  await page.waitForSelector('.soundPreview[aria-pressed=true]')
  await click('.soundBrowser .soundTitle')
  await gone('.soundBrowser')
  assert.equal(await page.locator('.soundEdit [name=line]').inputValue(), '2')
  await page.locator('[name=position]').press('ArrowRight')
  await page.locator('.soundEdit [name=offset]').press('ArrowRight')
  await shot('sound-event')
  await click('.soundEdit .submit')
  await gone('.soundEdit')
  const saved = await plan()
  assert.ok(saved.manual)
  assert.ok(
    saved.events.some(
      (e) => e.line === 2 && e.id === 'md_knock' && e.offset === 50 && e.fraction > 0,
    ),
  )
  await click('.enableSounds')
  await page.waitForSelector('.enableSounds', { state: 'hidden' })
  await shot('sound-chapter')
  await click('.scorePanel .dismiss')
  await click('.go')
  await page.waitForFunction(() => document.querySelector('.mixOpen').title.includes('温情'))
  await click('.player .now')
  await page.waitForSelector('#playerFocus[open] .focusSounds')
  await shot('sound-playing')
  await page.waitForSelector('#playerFocus.quiet', { timeout: 10500 })
  await click('.focusCue[aria-current=true]')
  assert.equal(await page.locator('#playerFocus.quiet').count(), 0)
  await click('.focusCue[data-index="0"]')
  await page.waitForSelector('.focusCue[data-index="0"][aria-current=true]')
  await click('.go')
  await page.waitForSelector('.go[aria-label=继续播放]')
  await click('.mixOpen')
  await click('.pureVoice')
  await page.waitForFunction(() => document.querySelector('.focusSounds').hidden)
  await click('.pureVoice')
  await click('.soundMixer .dismiss')
  assert.equal((await call('sound', { action: 'state' })).settings.pureVoice, false)
  await click('.go')
  await page.waitForSelector('.go[aria-label=暂停播放]')
  await page.waitForFunction(() => document.querySelector('.mixOpen').title.includes('温情'))
  await click('.focusClose')
  await click('.go')
  await page.reload()
  await page.waitForSelector('[data-ready=true]')
  assert.deepEqual((await plan()).events, saved.events)
  assert.equal((await call('sound', { action: 'state' })).settings.score, 'tender')
  await app.evaluate(({ BrowserWindow }) =>
    BrowserWindow.getAllWindows()[0].setContentSize(810, 650),
  )
  await click('[data-screen=studio]')
  await page.waitForSelector('[data-page=studio][data-busy=false]')
  await shot('sound-narrow')
  await click('.scoreOpen')
  await click('.scoreEvents [data-kind=shots] .soundTitle')
  await click('.dropEvent')
  await gone('.soundEdit')
  assert.ok(!(await plan()).events.some((e) => e.kind === 'shots'))
  await click('.autoSound')
  await click('.confirm .agree')
  await page.waitForSelector('.autoSound', { state: 'hidden' })
  assert.equal((await plan()).manual, false)
  assert.deepEqual(
    (await open()).cues.map((c) => c.current),
    recordings,
  )
  assert.equal((await call('services', { op: 'usage' })).rows.length, 0)
  assert.deepEqual(errors, [])
  console.log(
    'PASS agreement, import, mix, cue editing, focus playback, pause, reset and persistence',
  )
} catch (e) {
  console.error(errors)
  await shot('sound-error').catch(() => {})
  throw e
} finally {
  await app
    .evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0]?.destroy())
    .catch(() => {})
  await app.close().catch(() => {})
}
