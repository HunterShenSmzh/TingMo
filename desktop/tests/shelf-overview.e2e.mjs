import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { join } from 'node:path'

export async function verifyBookOverview(app, page, folder) {
  const call = (method, params = {}) =>
    page.evaluate(([m, p]) => window.tingmo.call(m, p), [method, params])
  const click = (s) => page.locator(s).click()
  const wait = (s) => page.waitForSelector(s, { state: 'visible' })
  const title = '桅灯与微风'
  const { id: book } = await call('importText', {
    title,
    text: '第一章 风起\n海风从远处吹来。\n第二章 夜泊\n夜色里远处亮起一盏桅灯。',
  })
  await call('bookmark', {
    book,
    chapter: 1,
    offset: 0,
    enabled: true,
    label: '海风从远处吹来。',
    note: '海边的风',
  })
  const inspect = () => call('bookOverview', { book })
  await click('[data-screen=shelf]')
  await wait('[data-page=shelf][data-busy=false]')
  await page.fill('.librarySearch input', title)
  await wait('.hero h1:has-text("桅灯与微风")')
  await click('.quickOverview')
  await wait('.bookOverview .overviewRows article')
  assert.equal(await page.locator('.shelfDetails[open]').count(), 0)
  await click('.overviewQueue')
  await wait('.listeningQueue .playlistChoices:has-text("尚无完整录音")')
  await click('.listeningQueue .cancelPanel')
  await click('.bookOverview header .dismiss')
  await page.waitForSelector('.bookOverview', { state: 'detached' })
  assert.ok((await inspect()).chapters.every((c) => !c.total))
  const browse = async () => {
    await page.fill('.librarySearch input', title)
    await wait('.hero h1:has-text("桅灯与微风")')
    await click('.bookInfo')
    await click('.showBookOverview')
    await wait('.bookOverview .overviewRows article')
  }
  await browse()
  assert.ok((await inspect()).chapters.every((c) => !c.total))
  await page.fill('.overviewQuery input', '2')
  assert.equal(await page.locator('.overviewRows article').count(), 1)
  await click('.overviewRows button:has-text("制作")')
  await wait('[data-page=studio][data-busy=false]')
  assert.match(await page.textContent('.scripttitle h2'), /夜泊/)
  await click('[data-screen=shelf]')
  await wait('[data-page=shelf][data-busy=false]')
  await browse()
  await page.selectOption('.overviewQuery select', 'script')
  assert.equal(await page.locator('.overviewRows article').count(), 1)
  await click('.overviewPlaces button:has-text("继续阅读")')
  await wait('[data-page=read][data-busy=false]')
  await wait('.chapterhead h2:has-text("风起")')
  if (!(await page.locator('.nav').isVisible())) await click('.navToggle')
  await click('.fullText')
  await page.fill('.findChapter', '桅灯')
  await click('.entries button:has-text("桅灯")')
  await wait('.chapterhead h2:has-text("夜泊")')
  await page.waitForFunction(() => {
    const doc = document.querySelector('foliate-view')?.renderer?.getContents()[0]?.doc
    const found = doc?.defaultView?.CSS.highlights.get('found')
    return !!found && [...found][0]?.toString() === '桅灯'
  })
  await click('.readBack')
  await wait('.chapterhead h2:has-text("风起")')
  await wait('[data-page=read][data-busy=false]')
  await click('.readJump')
  await wait('.jumpTime:has-text("本书")')
  await click('.readerJump .cancelPanel')
  const file = join(folder, 'reader-bookmarks.txt')
  await app.evaluate(({ dialog }, path) => {
    dialog.showSaveDialog = async () => ({ filePath: path, canceled: false })
  }, file)
  if (!(await page.locator('.nav').isVisible())) await click('.navToggle')
  await click('.marks')
  await click('.saveReaderNotes')
  await wait('.toast:has-text("已导出 1 条")')
  assert.match(await readFile(file, 'utf8'), /海边的风/)
}
