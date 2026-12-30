import assert from 'node:assert/strict'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { encodeWave } from '../ui/pcm.mjs'

// Refuse to replace even a single recording outside a disposable workflow library.
export async function verifyPlayerFeatures(app, page, root) {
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
  const click = (selector) => page.locator(selector).click()
  const screen = async (name) => {
    await page.waitForSelector('[data-ready=true]:not([data-busy=true])')
    await click('[data-screen=' + name + ']')
    await page.waitForSelector('[data-page=' + name + '][data-busy=false]')
  }
  const key = async (code) => {
    await page.evaluate(() => document.activeElement?.blur())
    await page.keyboard.press(code)
  }
  await screen('shelf')
  const title = '潮声队列演示'
  assert.ok(!(await call('library')).books.some((b) => b.title === title))
  await click('.moreImport')
  await page.fill('.tmPanel [name=title]', title)
  await page.fill(
    '.tmPanel [name=text]',
    '第一章 近岸\n晚风掠过水面。\n第二章 启航\n汽笛鸣响，风从港口吹过来，一盏盏灯在水中摇曳。\n我们解开最后一根缆绳，沿着白色的航标向东驶去。\n海岸渐渐缩成一条细线，第一缕晨光跃上甲板。\n第三章 远帆\n一艘船缓缓驶离码头，海鸥在空中盘旋。\n阳光照在白色船帆上。',
  )
  await page.uncheck('.tmPanel [name=direct]')
  await click('.tmPanel:has([name=direct]) .submit')
  await page.waitForSelector('[data-page=read][data-busy=false]')
  const entry = (await call('library')).books.find((b) => b.title === title)
  assert.equal(entry.count, 3)
  const book = entry.id
  const section = (chapter) => call('open', { book, chapter, mode: 'peek' })
  const heard = (chapter) =>
    page.waitForFunction(
      async ({ book, chapter }) =>
        (await window.tingmo.call('library')).books.find((b) => b.id === book)?.listening
          ?.chapter === chapter,
      { book, chapter },
      { polling: 100 },
    )
  // Use the app's own generator and edit path. Both chapters share a silent
  // previous take; their current files are different. Chapter 3 stays unrecorded.
  for (const chapter of [1, 2]) {
    const bytes = Buffer.from(
      encodeWave({ channels: [new Float32Array(120000).fill(chapter / 20)], sampleRate: 24000 }),
    ).toString('base64')
    for (const { id } of (await section(chapter)).cues) {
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
        { scope: { book, chapter, id }, bytes },
      )
    }
  }
  assert.deepEqual((await call('readyChapters', { book })).chapters, [1, 2])
  const original = (await section(1)).cues[0]
  assert.ok(original.previous && original.current !== original.previous)
  assert.equal((await section(2)).cues[0].previous, original.previous)

  await screen('studio')
  await click('.rate')
  await click('[data-speed="1.5"]')
  await click('[data-listen=rhythm]')
  await click('[data-gap=raw]')
  assert.equal(await page.textContent('.gapLabel output'), '原音')
  await click('[data-gap=natural]')
  assert.equal(await page.inputValue('#cueGap'), '325')
  await click('[data-gap=script]')
  assert.equal(await page.textContent('.gapLabel output'), '按台本')
  await page.check('[data-player=skipLongSilence]')
  await click('[data-listen=next]')
  await page.check('[data-player=chapterButtons]')
  await page.uncheck('[data-player=continuous]')
  await click('[data-listen=reader]')
  await page.selectOption('.temporaryVoice', '')
  await click('[data-listen=quick]')
  await click('.openListenQueue')
  await click('.playlistAll')
  assert.equal(await page.locator('.playQueueItem').count(), 2)
  await click('.playlistItems > div:first-child button[aria-label^="下移"]')
  await click('.playlistItems > div:first-child .playQueueItem')
  // Wait for the active transport rather than the asynchronous journal write.
  // A fast track can end while a large library is still returning its summary.
  await page.waitForSelector('.scripttitle h2:has-text("启航")')
  await page.waitForFunction(
    () => Number(document.querySelector('.player input[aria-valuetext]')?.value) > 0,
    {},
    { polling: 80 },
  )
  await page.locator('.go[aria-label=暂停播放]').press('k')
  await page.waitForSelector('.go[aria-label=继续播放]')
  await heard(2)
  assert.deepEqual((await call('workState', { name: 'listenQueue' })).books[book], [2, 1])
  // A queued chapter starts as soon as it opens. The workspace transition may still
  // be composited when the media clock is paused, especially in hidden software rendering.
  const nowPlaying = page.locator('.workspace .player .now')
  await nowPlaying.evaluate(async (node) => {
    const workspace = node.closest('.workspace')
    await Promise.allSettled(workspace.getAnimations().map((animation) => animation.finished))
    await new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve)))
  })
  const cover = nowPlaying.locator('canvas')
  await page.waitForFunction(() => {
    const element = document.querySelector('.workspace .player .now canvas')
    if (!element) return false
    const rect = element.getBoundingClientRect()
    const hit = document.elementFromPoint(rect.left + rect.width / 2, rect.top + rect.height / 2)
    return !!hit?.closest('.player .now')
  })
  await cover.click()
  await page.waitForSelector('#playerFocus[open] .focusCue[aria-current=true]')
  await page.waitForSelector('.focusUpcoming:has-text("播完本章停止")')
  await click('.focusUpcoming')
  await page.check('[data-player=continuous]')
  await page.waitForSelector('.focusUpcoming:has-text("队列接播第 1 章")')
  await page.uncheck('[data-player=continuous]')
  await page.keyboard.press('Escape')
  await page.waitForSelector('#playerFocus[open] .focusUpcoming:has-text("播完本章停止")')
  assert.equal(await page.inputValue('.focusPicker select'), '2')
  assert.equal(await page.locator('.go').count(), 1)
  await click('.focusFlag')
  await page.waitForSelector('.focusFlag[aria-pressed=true]')
  await click('.focusFlag')
  await page.waitForSelector('.focusFlag[aria-pressed=false]')
  await page.dispatchEvent('.focusScroll', 'wheel', { deltaY: 90 })
  await click('.focusFollow')
  await page.waitForSelector('.focusFollow', { state: 'hidden' })
  await page.screenshot({
    path: resolve(
      process.env.TINGMO_TEST_AREA === 'player' ? root : sandbox,
      'workflow-focused.png',
    ),
    animations: 'disabled',
    scale: 'css',
  })
  await page.keyboard.press('Escape')
  await page.waitForSelector('.workspace .go[aria-label=继续播放]')
  await click('.next[aria-label=下一章]')
  await page.waitForFunction(
    () =>
      document.querySelector('.scripttitle h2')?.textContent.includes('近岸') &&
      document.querySelector('[data-busy=false]'),
  )
  await key('Control+g')
  await page.fill('.listeningJump [name=seconds]', '0.025')
  await click('.listeningJump .submit')
  await heard(1)
  await key('Escape')
  await page.waitForSelector('.go[aria-label=播放]')
  await click('.flagCue')
  await page.waitForSelector('.flagCue[aria-pressed=true]')
  await key('Control+h')
  await page.waitForSelector('.pointList > div')
  await click('.pointFlags')
  await click('.pointList [aria-label=移除标错]')
  await page.waitForFunction(() =>
    document.querySelector('.pointList')?.textContent.includes('没有标错'),
  )
  await click('.pointHistory')
  await click('.pointClear')
  await click('.confirm .agree')
  await page.waitForFunction(() =>
    document.querySelector('.pointList')?.textContent.includes('没有播放历史'),
  )
  await page.keyboard.press('Escape')
  assert.equal((await call('history', { book })).history.length, 0)
  assert.equal((await section(1)).listening.chapter, 1)

  if ((await call('voices')).length) {
    await click('.nextChapter')
    await page.waitForSelector('.chapterhead h2:has-text("启航")')
    await page.waitForSelector('[data-page=read][data-busy=false]')
    await click('.chapterbar .directRead')
    await click('.listenSample')
    const samples = '.tmPanel:has(.samplePicker)'
    await page.waitForSelector(samples + ' .sampleNav strong:has-text("启航")')
    await click(samples + ' .later')
    await page.waitForSelector(samples + ' .sampleNav strong:has-text("远帆")')
    assert.equal(await page.textContent(samples + ' .submit'), '试配选段')
    await click(samples + ' .earlier')
    await page.waitForSelector(samples + ' .sampleNav strong:has-text("启航")')
    assert.equal(await page.textContent(samples + ' .submit'), '播放样片')
    await click(samples + ' .submit')
    await page.waitForSelector('.playerSource:has-text("试听样片")')
    await page.waitForSelector(samples, { state: 'detached' })
    await key('Escape')
    await page.waitForSelector('.go[aria-label=播放]')
    assert.equal((await section(2)).listening.chapter, 1)
    assert.equal((await call('history', { book })).history.length, 0)
    const recorded = (await section(2)).cues.map((c) => c.current)
    await click('.rate')
    await click('[data-listen=reader]')
    await page.selectOption('.temporarySpeed', '1.25')
    if (await page.isEnabled('.temporaryPitch')) await page.selectOption('.temporaryPitch', '1.2')
    await click('.readFromPage')
    await page.waitForSelector('.playerSource:has-text("原文朗读")')
    await key('k')
    await page.waitForSelector('.go[aria-label=继续播放]')
    await click('.next[aria-label=下一段]')
    await page.waitForSelector('.playerSource:has-text("2 /")')
    await click('.back[aria-label=上一段]')
    await page.waitForSelector('.playerSource:has-text("1 /")')
    await key('Escape')
    await page.waitForSelector('.go[aria-label=播放]')
    await click('.rate')
    await click('[data-listen=reader]')
    if (await page.isEnabled('.temporaryPitch')) {
      assert.equal(await page.inputValue('.temporaryPitch'), '1.2')
      await page.selectOption('.temporaryPitch', '1')
    }
    await page.keyboard.press('Escape')
    assert.equal((await section(2)).listening.chapter, 1)
    assert.deepEqual(
      (await section(2)).cues.map((c) => c.current),
      recorded,
    )
    assert.equal((await call('history', { book })).history.length, 0)
    await click('.nextChapter')
    await page.waitForSelector('.chapterhead h2:has-text("远帆")')
    await page.waitForSelector('[data-page=read][data-busy=false]')
    await click('.go')
    await heard(3)
    await key('Escape')
    assert.ok((await section(3)).cues.every((c) => !c.current))
    const systemVoice = (await call('voices')).find((v) => !v.startsWith('在线 · '))
    if (systemVoice) {
      await call('speakCue', { book, chapter: 3, id: 1, speech: { silent: true, text: '' } })
      await screen('studio')
      await click('.followChapter')
      const follow = '.tmPanel:has([name=startCue])'
      await page.waitForSelector(follow)
      assert.equal(await page.textContent(follow + ' h2'), '边配边听')
      assert.equal(await page.inputValue(follow + ' [name=startCue]'), '1')
      await click(follow + ' header .dismiss')
      await screen('read')
      await click('.chapterbar .directRead')
      await click('.listenCached')
      await page.waitForFunction(() =>
        document.querySelector('.toast')?.textContent.includes('本段录音已播完'),
      )
      const partial = (await section(3)).cues
      assert.ok(partial[0].current && !partial[1].current)
      await click('.chapterbar .directRead')
      await click('.listenPage')
      await page.selectOption(follow + ' [name=narrator]', systemVoice)
      await click(follow + ' .batchAction[value=direct]')
      await page.waitForFunction(
        async ({ book }) => {
          const data = await window.tingmo.call('open', { book, chapter: 3, mode: 'peek' })
          return data.cues.every((c) => c.current)
        },
        { book },
        { timeout: 30000 },
      )
      await page.waitForFunction(
        async ({ book }) =>
          (await window.tingmo.call('open', { book, chapter: 3, mode: 'peek' })).listening?.id ===
          2,
        { book },
      )
      await key('Escape')
      assert.equal((await section(3)).cues[0].current, partial[0].current)
    }
  }
  await screen('settings')
  await page.selectOption('.statsBook', String(book))
  await page.waitForSelector('.statsChart button')
  await click('.statsPeriods [data-days=year]')
  assert.equal(await page.locator('.statsChart button').count(), 12)
  await click('.statsChart button:first-child')
  await page.waitForSelector('.statsReset')
  await click('.statsReset')
  await click('.statsPeriods [data-days=rolling]')
  assert.equal(await page.locator('.statsChart button').count(), 7)
  await click('.statsCompress')
  await page.waitForSelector('.audioSelection')
  assert.ok(!(await page.isChecked('.compressionRelease input')))
  assert.ok((await page.locator('.compressionList label').count()) >= 2)
  await click('.chooseNone')
  assert.ok(await page.isDisabled('.tmPanel:has(.audioSelection) .submit'))
  await click('.tmPanel:has(.audioSelection) .cancelPanel')
  await click('.statsRange')
  await page.fill('.tmPanel [name=last]', '1')
  assert.ok(await page.isChecked('.tmPanel [name=older]'))
  await app.evaluate(({ dialog }, title) => {
    dialog.beforePlayerTest = dialog.showMessageBox
    dialog.showMessageBox = async (_window, opts) => ({
      response:
        opts.title === '录音管理' &&
        opts.detail.includes(title) &&
        opts.detail.includes('第 1 至 1 章') &&
        opts.message.includes('上一版')
          ? 1
          : 0,
    })
  }, title)
  try {
    await click('.tmPanel:has([name=older]) .submit')
    await page.waitForFunction(
      () => document.querySelector('.stopMaintenance')?.textContent === '完成',
    )
    assert.match(await page.textContent('.audioStage'), /已移除上一版/)
    await click('.stopMaintenance')
  } finally {
    await app.evaluate(({ dialog }) => {
      dialog.showMessageBox = dialog.beforePlayerTest
      delete dialog.beforePlayerTest
    })
  }
  assert.ok((await section(1)).cues.every((c) => c.current === original.current && !c.previous))
  const shared = (await section(2)).cues[0]
  assert.equal(shared.previous, original.previous)
  const readable = await page.evaluate(
    async (scope) => (await window.tingmo.call('previousCue', scope)).bytes.length > 44,
    { book, chapter: 2, id: shared.id },
  )
  assert.ok(readable)
  console.log('PASS player queue, jump, history, flags and shared previous recording protection')
}
