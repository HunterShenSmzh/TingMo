import assert from 'node:assert/strict'
import { writeFile } from 'node:fs/promises'
import { join } from 'node:path'

// Run after the other workflow assertions, in the test harness's disposable library.
export async function verifyEdition(app, page, folder) {
  const file = join(folder, 'edition.txt'),
    other = join(folder, 'different.txt')
  const title = '天光增订样例'
  const original = '第一章 月下\n月光。\n第三章 天明\n天亮。'
  await writeFile(file, original.replace('第三章', '第二章 风起\n风声。\n第三章'), { flag: 'wx' })
  await writeFile(other, original.replace('月光', '灯光'), { flag: 'wx' })
  const call = (method, params) =>
    page.evaluate(([m, p]) => window.tingmo.call(m, p), [method, params])
  const { id: book } = await call('importText', { title, text: original })
  await call('open', { book, chapter: 2, mode: 'peek' })
  await call('updateCue', { book, chapter: 2, id: 1, speech: '晨光。', checked: true })
  await call('saveReading', { book, chapter: 2, offset: 1 })
  const click = (s) => page.locator(s).click()
  const select = async (path) => {
    await app.evaluate(({ dialog }, file) => {
      dialog.showOpenDialog = async () => ({ filePaths: [file], canceled: false })
    }, path)
    await page.fill('.librarySearch input', title)
    await page.waitForFunction(
      (title) => document.querySelector('.hero h1').textContent === title,
      title,
    )
    await click('.bookInfo')
    await click('.compareEdition')
    await click('.chooseEdition')
    await page.waitForSelector('.editionPreview:visible')
  }
  await click('[data-screen=shelf]')
  await page.waitForSelector('[data-page=shelf][data-busy=false]')
  await select(file)
  assert.match(await page.textContent('.editionPreview .muted'), /新增 1 章/)
  await click('.editionDialog .submit')
  await page.waitForSelector('.editionDialog', { state: 'detached' })
  const updated = await call('open', { book, mode: 'peek' })
  assert.equal(updated.chapter, 3)
  assert.equal(updated.offset, 1)
  assert.equal(updated.cues[0].speech, '晨光。')
  await select(other)
  assert.equal(await page.textContent('.editionDialog .submit'), '另存到书架')
  await click('.editionDialog .cancelPanel')
  await page.waitForSelector('.editionDialog', { state: 'detached' })
  await click('.tmPanel .cancelPanel')
  assert.equal((await call('open', { book, mode: 'peek' })).chapter, 3)
}
