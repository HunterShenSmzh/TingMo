import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { join } from 'node:path'
import { decodeThemes } from '../ui/reader-theme.mjs'

export async function verifyReaderStyle(app, page, root) {
  const click = (s) => page.locator(s).click()
  const style = '.readerStyle[open]'
  const tab = (n) => click(style + ' [data-tab="' + n + '"]')
  const fixture = join(root, 'style.json')
  const title = '岸边试样'
  const call = (method, params = {}) =>
    page.evaluate(([m, p]) => window.tingmo.call(m, p), [method, params])
  const { id: book } = await call('importText', {
    title,
    text: '第一章 风声\n🌊潮水轻轻涌上沙滩。\n她问：“轮船几点抵达？”',
  })
  const source = await call('open', { book, chapter: 1, mode: 'peek' })
  await click('[data-screen=settings]')
  await page.waitForSelector('[data-page=settings][data-busy=false]')
  await click('.readerStyleOpen')
  await click(style + ' [data-paper="2"]')
  await tab(1)
  await page.selectOption(style + ' [name=speaker]', 'all')
  await page.fill(style + ' [name=paragraph]', '16')
  await tab(3)
  await page.check(style + ' [name=showbottom]')
  await tab(4)
  await page.fill(style + ' [name=name]', '自定义晴蓝')
  await click('.saveReaderTheme')
  await page.waitForSelector('.themeRecall:has-text("自定义晴蓝")')
  await app.evaluate(({ dialog }, path) => {
    dialog.showSaveDialog = async () => ({ filePath: path, canceled: false })
    dialog.showOpenDialog = async () => ({ filePaths: [path], canceled: false })
  }, fixture)
  await click('.exportReaderThemes')
  await page.waitForSelector('.themeStatus:has-text("已导出")')
  const themes = decodeThemes(await readFile(fixture, 'utf8'))
  assert.equal(themes[0].display.paragraph, 16)
  await click('.importReaderThemes')
  await page.waitForSelector('.themeStatus:has-text("新增 0 套主题")')
  await click(style + ' .submit')
  await page.waitForSelector('.readerStyle', { state: 'detached' })
  await click('[data-screen=shelf]')
  await page.waitForSelector('[data-page=shelf][data-busy=false]')
  await page.fill('.librarySearch input', title)
  await click('.covers .volume')
  await page.waitForSelector('[data-page=read][data-busy=false] .readerTip-bottom')
  const result = await page.evaluate(() => {
    const doc = document.querySelector('foliate-view').renderer.getContents()[0].doc
    return {
      source: doc.querySelector('article').textContent,
      speakers: doc.querySelectorAll('.speakerBadge').length,
      rows: doc.querySelectorAll('.readerParagraph').length,
    }
  })
  assert.equal(result.source, source.body)
  assert.ok(result.speakers > 0 && result.rows > 1)
  await click('.font')
  await click('.readerStyleQuick:not(.readerRulesQuick)')
  await click(style + ' .cancelPanel')
  console.log('PASS reader style preview, import/export, speaker labels and original text')
  await verifyTextTools(page, book, source.body)
}

export async function verifyTextTools(page, id, raw) {
  const call = (method, params = {}) =>
    page.evaluate(([m, p]) => window.tingmo.call(m, p), [method, params])
  const click = (s) => page.locator(s).click()
  const absent = (selector) => page.waitForSelector(selector, { state: 'detached' })
  await absent('.readerStyle')
  await click('.font')
  await click('.readerRulesQuick')
  await click('.ruleAdd')
  const editor = '.tmPanel[open]:has(.ruleStages)'
  await page.fill(editor + ' [name=pattern]', '潮水')
  await page.fill(editor + ' [name=replacement]', '海風')
  await page.check(editor + ' [name=stage2]')
  await page.check(editor + ' [name=stage4]')
  await click(editor + ' .submit')
  await absent(editor)
  await click('.rulePreview')
  await page.waitForSelector('.ruleExamples:has-text("海風")')
  await click('.rulePanel .submit')
  await absent('.rulePanel')
  const displayed = (phrase) =>
    page.waitForFunction((phrase) => {
      if (!document.querySelector('[data-page=read][data-busy=false]')) return false
      const doc = document.querySelector('foliate-view')?.renderer.getContents()[0]?.doc
      // Scrolling may keep neighboring chapters mounted alongside the current one.
      return doc?.querySelector('article[data-active]')?.textContent.includes(phrase)
    }, phrase)
  await displayed('海風')
  const next = await call('open', { book: id, chapter: 1, mode: 'peek' })
  assert.equal(next.body, raw)
  assert.ok(
    next.cues.some((c) => c.voiceText?.includes('海風') && c.analysisText?.includes('海風')),
  )
  await click('.font')
  await click('.readerStyleQuick:not(.readerRulesQuick)')
  await click('.readerStyle [data-tab="1"]')
  await page.selectOption('.readerStyle [name=transform]', '1')
  await click('.readerStyle .submit')
  await absent('.readerStyle')
  await displayed('海风')
  const original = await call('importText', {
    title: '海边分章样例',
    text: '航段甲\n银色的落日。\n航段乙\n小船到港。',
  })
  const end = await call('importText', {
    title: '海边续篇',
    text: '第一章 翌日\n海鸥又回到了小岛。',
  })
  await click('[data-screen=shelf]')
  await page.waitForSelector('[data-page=shelf][data-busy=false]')
  await page.fill('.librarySearch input', '海边分章样例')
  await click('.bookInfo')
  await click('.bookShortcuts button:has-text("重新分章")')
  await page.fill('.refinePanel [name=pattern]', '航段[甲乙]')
  await click('.refinePreview')
  await page.waitForSelector('.refineExamples summary:has-text("航段乙")')
  await click('.refinePanel .submit')
  await absent('.refinePanel')
  const { books } = await call('library')
  const reflow = books.find((b) => b.title === '海边分章样例 · 重排')
  assert.equal(reflow.count, 2)
  assert.equal(books.find((b) => b.id === original.id).count, 1)
  await call('shelfEdit', {
    changes: [
      { book: reflow.id, series: '海边', volume: 1 },
      { book: end.id, series: '海边', volume: 2 },
    ],
  })
  await click('[data-screen=settings]')
  await page.waitForSelector('[data-page=settings][data-busy=false]')
  await click('[data-screen=shelf]')
  await page.waitForSelector('[data-page=shelf][data-busy=false]')
  await page.fill('.librarySearch input', reflow.title)
  await click('.covers .volume')
  await displayed('银色的落日')
  await click('.readJump')
  await page.fill('.readerJump [name=chapter]', '2')
  await click('.readerJump .submit')
  await absent('.readerJump')
  await displayed('小船到港')
  await click('.nextChapter')
  await displayed('海鸥又回到了小岛')
  await click('.readJump')
  await click('.prevVolume')
  await displayed('小船到港')
  console.log(
    'PASS rule preview, clean speech, original text, simplified Chinese, reflow, jump and adjacent volume',
  )
}
