import { _electron as electron } from 'playwright-core'
import { mkdir, mkdtemp, readFile, readdir, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import assert from 'node:assert/strict'
import { encodeWave } from '../ui/pcm.mjs'
import { verifyServicePanel } from './services.e2e.mjs'
import { verifyReaderArt } from './reader-art.e2e.mjs'
import { verifyEdition } from './sources-update.e2e.mjs'
import { verifyPlayerFeatures } from './player-features.e2e.mjs'
import { verifySeries } from './shelf-series.e2e.mjs'
import { verifyShelfGroups } from './shelf-groups.e2e.mjs'
import { verifyScriptDesk } from './script-desk.e2e.mjs'
import { verifyReaderStyle } from './reader-style.e2e.mjs'
import { verifyReaderStrip } from './reader-strip.e2e.mjs'
import { verifyOriginals } from './shelf-originals.e2e.mjs'
import { verifySoloMode } from './production-mode.e2e.mjs'
import { verifyBookOverview } from './shelf-overview.e2e.mjs'
import { verifyScriptReview } from './script-review.e2e.mjs'
import { verifySourceEditor } from './sources-editor.e2e.mjs'

const cwd = fileURLToPath(new URL('../', import.meta.url))
const out = join(cwd, 'build', 'ui-test')
await mkdir(out, { recursive: true })
const root = await mkdtemp(join(out, 'flow-'))
const folder = join(root, '晚风')
await mkdir(folder)
await writeFile(
  join(folder, '01.txt'),
  '第一章 港口\n海上升起了一轮明月。\n风儿轻轻吹过码头。\n第二章 泊船\n一艘小船回到了岸边。\n天色渐暗。',
)
await writeFile(
  join(folder, '02.txt'),
  '第一章 天明\n松树的枝叶在阳光下闪烁。\n第三只海鸥飞过窗前。',
)
const effect = join(root, '短音.wav')
await writeFile(
  effect,
  encodeWave({ channels: [new Float32Array(2400).fill(0.1)], sampleRate: 24000 }),
)
let app, page
const errors = []
const call = (method, params = {}) =>
  page.evaluate(([m, p]) => window.tingmo.call(m, p), [method, params])
const click = (s) => page.locator(s).click({ timeout: 10000 })
const visible = (s) => page.waitForSelector(s, { timeout: 18000 })
const shot = (name) =>
  page.screenshot({
    path: join(out, 'workflow-' + name + '.png'),
    animations: 'disabled',
    scale: 'css',
  })
const idle = () => visible('[data-ready=true]:not([data-busy=true])')
const screen = async (name) => {
  await idle()
  await click('[data-screen=' + name + ']')
  await visible('[data-page=' + name + '][data-busy=false]')
}
const pick = (path) =>
  app.evaluate(({ dialog }, file) => {
    dialog.showOpenDialog = async () => ({ filePaths: [file], canceled: false })
  }, path)
async function start() {
  app = await electron.launch({
    cwd,
    args: [
      '.',
      '--ui-test',
      '--disable-gpu',
      '--mute-audio',
      '--user-data-dir=' + join(root, 'active', 'studio'),
      '--data-dir=' + join(root, 'active'),
    ],
    timeout: 30000,
  })
  page = await app.firstWindow({ timeout: 20000 })
  page.setDefaultTimeout(12000)
  page.on('pageerror', (e) => errors.push(e.stack || e.message))
  page.on('console', (m) => {
    if (m.type() === 'error') errors.push(m.text().slice(0, 150))
  })
  await idle()
}
async function close() {
  const closed = page.waitForEvent('close', { timeout: 16000 })
  await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].close())
  await closed
  await app.close()
  app = null
}
async function originals() {
  if (process.env.TINGMO_TEST_FFMPEG === '1') {
    await screen('settings')
    await page.check('[data-pref=compressAudio]')
    await screen('shelf')
  }
  await click('.openSources')
  await visible('.srcRaw')
  await page.fill(
    '.srcRaw',
    JSON.stringify({
      name: '示例',
      base: 'https://books.example/',
      search: '/s?q={{key}}',
      items: 'a',
      chapters: 'ol a',
      body: 'article',
    }),
  )
  await click('.srcParse')
  await visible('.srcStore')
  await click('.srcStore')
  await visible('.srcSite')
  await page.keyboard.press('Escape')
  await pick(folder)
  await click('.moreImport')
  await click('.folderImport')
  await page.waitForFunction(() =>
    document.querySelector('.batchStatus')?.textContent.includes('新增 2 本'),
  )
  await click('.tmPanel .submit')
  if (await page.locator('.seriesFolders[aria-pressed=true]').count()) await click('.seriesFolders')
  await visible('.volume:nth-child(2)')
  const { books } = await call('library')
  assert.equal(books.length, 2)
  assert.ok(books.every((b) => b.series === '晚风'))
  const one = books.find((b) => b.volume === 1)
  assert.equal(one.count, 2)
  await page.selectOption('.shelfColumns', '5')
  await click('.multiBooks')
  await click('.selectBooks')
  assert.ok((await page.textContent('.bookCount')).includes('已选 2'))
  await page.keyboard.press('Escape')
  await visible('.multiBooks[aria-pressed=false]')
  await page.selectOption('.shelfColumns', 'auto')
  await page.fill('.librarySearch input', '01')
  assert.equal(await page.locator('.volume').count(), 1)
  await click('.bookInfo')
  await page.fill('.tmPanel input[name=author]', '行舟')
  await page.fill('.tmPanel input[name=group]', '海边')
  await click('.tmPanel .submit')
  await page.waitForSelector('.tmPanel', { state: 'detached' })
  await page.selectOption('.bookGroup', 'g:海边')
  await click('.volume')
  await visible('[data-page=read][data-busy=false]')
  await click('.navToggle')
  await click('.fullText')
  await page.fill('.findChapter', '小船')
  await visible('.entries button')
  await click('.entries button')
  await page.waitForFunction(() =>
    document.querySelector('.chapterhead h2').textContent.includes('泊船'),
  )
  await idle()
  await click('.flagCue')
  await visible('.flagCue[aria-pressed=true]')
  await click('.mark')
  await visible('.mark[aria-pressed=true]')
  await click('.flags')
  await visible('.entries button')
  await click('.toc')
  await click('.hideNav')
  await click('.rate')
  await click('[data-speed="1.5"]')
  await click('[data-listen=next]')
  // Pin listening to the first chapter while reading the second. The default
  // now continues automatically; very short system voices can finish in a tick.
  assert.ok(await page.isChecked('[data-player=continuous]'))
  await page.uncheck('[data-player=continuous]')
  await page.keyboard.press('Escape')
  await screen('studio')
  assert.equal((await call('library')).settings.speed, 1.5)
  await click('.prevChapter')
  await page.waitForFunction(() =>
    document.querySelector('.scripttitle h2').textContent.includes('港口'),
  )
  await click('.cliplist button:nth-child(2)')
  await click('.cast')
  await visible('.castList label')
  await checkRoleProfile()
  await click('.tmPanel .submit')
  await page.waitForSelector('.tmPanel', { state: 'detached' })
  let version = null
  if ((await call('voices')).length) {
    await click('.batch')
    assert.equal(await page.locator('.batchSettings select[name=mode]').count(), 0)
    assert.deepEqual(await page.locator('.batchMain strong').allTextContents(), [
      '先做台本',
      '自动配音',
      '原文直读',
    ])
    assert.equal(await page.isVisible('.batchOptions [name=limit]'), false)
    await click('.batchOptions > summary')
    await visible('#batchLimitState')
    await page.fill('.batchSettings [name=limit]', '1.25')
    assert.ok(await page.isHidden('#batchLimitState'))
    await page.fill('.batchSettings [name=limit]', '0')
    assert.equal(await page.innerText('#batchLimitState'), '不限额')
    await page.locator('.batchSettings [name=limit]').press('Enter')
    await click('.batchOptions > summary')
    await click('.batchList')
    await click('.byRange')
    await page.fill('.chapterIntervals', '2，1')
    await click('.applyNumbers')
    assert.equal(await page.locator('.chosenRows input:checked').count(), 2)
    await click('.tmPanel:has(.chapterIntervals) .submit')
    assert.equal(await page.inputValue('.batchSettings [name=ranges]'), '1-2')
    await click('.tmPanel .whole')
    assert.equal(await page.inputValue('.tmPanel [name=ranges]'), '')
    await click('.batchQuote')
    await click('[data-quote=script]')
    await page.waitForFunction(() =>
      document.querySelector('.batchAmount')?.textContent.includes('按当前朗读稿'),
    )
    assert.match(await page.textContent('.batchAmount'), /2 章 · 已录 0 句/)
    assert.deepEqual((await call('readyChapters', { book: one.id })).chapters, [])
    await click('.batchMore > summary')
    await click('.batchAction[value=script]')
    await page.waitForFunction(
      () => document.querySelector('.toast').textContent.includes('制作完成'),
      null,
      { timeout: 50000 },
    )
    const data = await call('open', { book: one.id, chapter: 1, mode: 'peek' })
    assert.ok(data.cues.every((c) => c.current))
    if (process.env.TINGMO_TEST_FFMPEG === '1') {
      const audio = await readdir(join(root, 'active', 'recordings'))
      assert.ok(
        data.cues.some((c) => audio.includes(c.current + '.mp3')),
        'expected compressed narration',
      )
    }
    const scope = { book: one.id, chapter: 1, id: data.cues[1].id }
    await click('.editCue')
    await visible('[data-page=audio][data-busy=false]')
    await visible('.applyToBook')
    await click('.speedEdit')
    await pick(effect)
    await click('.insertFx')
    await visible('.undo:enabled')
    await page.waitForFunction(() =>
      document.querySelector('.selection').textContent.includes('0.100'),
    )
    await shot('edit')
    await click('.applyToBook')
    await click('.confirm .agree')
    await visible('[data-page=studio][data-busy=false]')
    const edited = await call('readCue', scope)
    version = edited.current
    assert.equal(edited.previous, data.cues[1].current)
    assert.notEqual(version, edited.previous)
    await pick(root)
    await click('.exportChapters')
    await visible('.exportPanel [name=format]')
    assert.equal(await page.inputValue('.exportPanel [name=sampleRate]'), '48000')
    assert.equal(
      await page.inputValue('.exportPanel [name=format]'),
      (await call('exportFormats')).mp3 ? 'mp3' : 'wav',
    )
    await page.selectOption('.exportPanel [name=format]', 'wav')
    await click('[data-range=all]')
    assert.ok(await page.isChecked('.exportPanel [name=zip]'))
    await click('.exportPanel .exportChoose')
    await visible('.exportPicker .exportSearch')
    assert.equal(await page.locator('.exportPicker .exportList input:checked').count(), 2)
    await page.fill('.exportPicker .exportSearch', '泊船')
    assert.equal(await page.locator('.exportPicker .exportList input:checked').count(), 1)
    await click('.exportPicker .submit')
    await visible('.exportPanel .exportSelection')
    assert.match(await page.textContent('.exportPanel .exportSelection'), /已选 2 章/)
    await page.check('.exportPanel [name=timeline]')
    await page.check('.exportPanel [name=zip]')
    await click('.exportPanel .submit')
    await click('.audioConsent .submit')
    await page.waitForFunction(() =>
      document.querySelector('.exportSummary strong')?.textContent.includes('已导出 2 章'),
    )
    await click('.exportPanel .revealExport')
    if (process.platform === 'win32') {
      await click('.exportPanel .shareExport')
      await click('.audioConsent .submit')
      await visible('.exportHint:has-text("已复制压缩包")')
    }
    await click('.exportPanel .submit')
    await click('.cliplist button:nth-child(1)')
    await click('.go')
    await visible('.playing')
    await page.waitForFunction(async () =>
      (await window.tingmo.call('library')).books.some((b) => b.listening),
    )
    await click('.go')
    await screen('read')
    assert.ok((await page.textContent('.chapterhead h2')).includes('泊船'))
    await screen('shelf')
    const after = (await call('library')).books.find((b) => b.id === one.id)
    assert.equal(after.chapter, 2)
    assert.equal(after.listening.chapter, 1)
    assert.equal(after.studio.chapter, 1)
    await visible('.recentAudio')
    await shot('shelf')
    await click('.recentAudio')
    await visible('.playing')
    await screen('settings')
    await page.keyboard.press('Escape')
    assert.equal((await call('library')).books.find((b) => b.id === one.id).chapter, 2)
    console.log('PASS independent play, batch production, speed, insert, write-back, reopen source')
  } else await screen('settings')
  if (process.env.TINGMO_TEST_AREA !== 'library') await verifyServicePanel(app, page, root, effect)
  await visible('.makeBackup')
  if ((await call('services', { op: 'state' })).secure) {
    await click('.vaultImport')
    await visible('.vaultOptions input[type=password]')
    await page.keyboard.press('Escape')
    await page.waitForSelector('.vaultOptions', { state: 'detached' })
  }
  const backupDir = join(root, 'copies')
  await mkdir(backupDir)
  await pick(backupDir)
  await click('.makeBackup')
  await click('.audioConsent .submit')
  await visible('.backupResult:not([hidden])')
  await click('.revealBackup')
  assert.equal(await page.isVisible('.openRecovered'), false)
  await app.evaluate(
    ({ dialog }, paths) => {
      dialog.showOpenDialog = async () => ({ filePaths: [paths.shift()], canceled: false })
    },
    [await page.inputValue('.backupPath'), backupDir],
  )
  await click('.restoreBackup')
  await visible('.recoverHelp:not([hidden])')
  await click('.openRecovered')
  assert.ok((await page.textContent('.backupStatus')).includes('已恢复到新目录'))
  console.log('PASS backup and recovery in new directories')
  await screen('shelf')
  await click('.openNotes')
  await click('.noteEdit')
  await page.fill('.tmPanel [name=note]', '船与月光')
  await click('.tmPanel:has([name=note]) .submit')
  await page.waitForFunction(
    () => document.querySelector('.noteOpen small')?.textContent === '船与月光',
  )
  const notesPath = join(root, '摘录.md')
  await app.evaluate(({ dialog }, path) => {
    dialog.showSaveDialog = async () => ({ filePath: path, canceled: false })
  }, notesPath)
  await click('.tmPanel:has(.noteList) .submit')
  await page.waitForSelector('.noteList', { state: 'detached' })
  assert.match(await readFile(notesPath, 'utf8'), /船与月光/)
  await click('.moreImport')
  await page.fill('.tmPanel [name=title]', '偶记')
  await page.fill('.tmPanel [name=text]', '春风吹来一阵花香，门外响起了铃声。')
  await page.check('.tmPanel [name=direct]')
  await click('.tmPanel .submit')
  await visible('[data-page=studio][data-busy=false]')
  await page.waitForSelector('.tmPanel [name=direct]', { state: 'detached' })
  await visible('.directNarrator')
  assert.equal(await page.locator('.batchMain .batchAction').getAttribute('value'), 'direct')
  assert.equal(await page.isVisible('.tmPanel [name=auto]'), false)
  if (version) {
    await click('.batchAction[value=direct]')
    await page.waitForFunction(
      () => document.querySelector('.toast').textContent.includes('制作完成 · 偶记'),
      null,
      { timeout: 30000 },
    )
  } else await click('.batchSettings header .dismiss')
  for (const mode of ['script', 'analyze']) {
    await click('.batch')
    await click('.batchOptions > summary')
    await page.check('.tmPanel [name=defer]')
    if (mode === 'script') await click('.batchMore > summary')
    await click('.batchAction[value=' + mode + ']')
    await page.waitForSelector('.tmPanel', { state: 'detached' })
  }
  assert.equal((await call('workState', { name: 'production' })).tasks.length, 2)
  await close()
  await start()
  const reopened = await call('library')
  await click('.queueIndicator')
  await click('.queueLater button:first-of-type')
  assert.match(await page.textContent('.batchName'), /台本分析/)
  for (const n of [1, 0]) {
    await click('.queueClear')
    await click('.confirm .agree')
    await page.waitForFunction(
      async (length) =>
        (await window.tingmo.call('workState', { name: 'production' })).tasks.length === length,
      n,
    )
  }
  await page.waitForSelector('.tmPanel', { state: 'detached' })
  assert.equal(reopened.books.length, 3)
  const a = reopened.books.find((b) => b.id === one.id)
  assert.equal(a.author, '行舟')
  assert.equal(a.chapter, 2)
  assert.equal((await call('notebook', { query: '月光' })).notes.length, 1)
  if (version) {
    const pasted = await call('open', {
      book: reopened.books.find((b) => b.title === '偶记').id,
      mode: 'peek',
    })
    assert.ok(pasted.cues.every((c) => c.current && !c.speech))
    assert.equal(a.listening.chapter, 1)
    assert.equal(
      (await call('open', { book: a.id, mode: 'peek', chapter: 1 })).cues[1].current,
      version,
    )
  }
  console.log(
    'PASS folder, series, filtering, metadata, search, flags, playback settings, roles, paste, restart',
  )
}
// The role panel can open the service editor without changing the active
// narrator. Dismissing the nested panel must not persist the previewed route.
async function checkRoleProfile() {
  const readerStart = page.locator('.castList button').filter({ hasText: '朗读模型' }).first()
  await readerStart.click()
  await visible('.readerCreate')
  await click('.readerCreate')
  const model = page.locator('.service-dialog[open]')
  await model.locator('[name=protocol]').selectOption('custom')
  await model.locator('[name=url]').fill('https://example.invalid/speech')
  await model.locator('[name=model]').fill('test-model')
  await model.locator('[name=price]').fill('0')
  await model.locator('[name=profileName]').fill('渡口测试朗读')
  await model.locator('.service-primary').click()
  await click('.confirm .agree')
  await model.waitFor({ state: 'detached' })
  await page.waitForFunction(() =>
    document
      .querySelector('.tmPanel [name=target]')
      ?.selectedOptions[0]?.textContent.includes('渡口测试朗读'),
  )
  await page.keyboard.press('Escape')
  await page.waitForSelector('.readerCreate', { state: 'detached' })
  const { profiles, revision } = await call('services', { op: 'state' })
  const fresh = profiles.at(-1)
  assert.equal(fresh.name, '渡口测试朗读')
  await call('services', {
    op: 'profileDelete',
    kind: fresh.kind,
    id: fresh.id,
    revision,
    confirmed: true,
  })
  await readerStart.click()
  await visible('.readerCreate')
  assert.equal(await page.locator('.tmPanel [name=target]').inputValue(), '@none')
  await page.keyboard.press('Escape')
  await page.waitForSelector('.readerCreate', { state: 'detached' })
}

try {
  await start()
  const area = process.env.TINGMO_TEST_AREA
  if (!area || area === 'library') await originals()
  if (area === 'services') {
    await screen('settings')
    await verifyServicePanel(app, page, root, effect)
  }
  const parts = {
    art: verifyReaderArt,
    edition: verifyEdition,
    player: verifyPlayerFeatures,
    series: verifySeries,
    style: verifyReaderStyle,
    strip: verifyReaderStrip,
    script: verifyScriptDesk,
    review: verifyScriptReview,
    overview: verifyBookOverview,
    solo: verifySoloMode,
    originals: verifyOriginals,
    sources: verifySourceEditor,
    groups: verifyShelfGroups,
  }
  const from = process.env.TINGMO_TEST_FROM
  if (from && (!Object.hasOwn(parts, from) || area !== 'features'))
    throw Error('Invalid feature test starting point')
  let started = !from
  for (const [key, verify] of Object.entries(parts)) {
    if (key === from) started = true
    if (!started || (area && area !== 'features' && key !== area)) continue
    if (area === 'series') {
      await call('importText', { title: '独立卷', text: '孤帆在日落之后归来。' })
      await screen('settings')
    }
    await verify(app, page, root)
    console.log('PASS workflow ' + key)
  }
  assert.deepEqual(errors, [])
  await close()
} catch (e) {
  if (page && !page.isClosed()) {
    await shot('error').catch(() => {})
    console.log('errors', errors)
    console.log('notice', await page.textContent('.toast').catch(() => null))
  }
  throw e
} finally {
  if (app) {
    await app
      .evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0]?.destroy())
      .catch(() => {})
    await app.close().catch(() => {})
  }
}
