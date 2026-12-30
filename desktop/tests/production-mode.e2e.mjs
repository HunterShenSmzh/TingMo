import assert from 'node:assert/strict'
export async function verifySoloMode(_app, page) {
  const click = (selector) => page.locator(selector).click()
  const wait = (selector) => page.waitForSelector(selector)
  const gone = (selector) => page.waitForSelector(selector, { state: 'detached' })
  const call = (method, params = {}) =>
    page.evaluate(([m, p]) => window.tingmo.call(m, p), [method, params])
  const voices = await call('voices')
  if (!voices.length) {
    console.log('SKIP solo mode without installed voice')
    return
  }
  const settings = async (enable) => {
    await click('[data-screen=settings]')
    await wait('[data-page=settings][data-busy=false]')
    await click('.productionSetup')
    const d = page.locator('.tmPanel:has([name=ahead])')
    await d.locator('[name=mode]').selectOption(enable ? 'solo' : 'script')
    if (enable) await d.locator('[name=voice]').selectOption(voices[0])
    await d.locator('[name=limit]').fill(enable ? '1' : '0')
    await d.locator('[name=ahead]').selectOption(enable ? '1' : '0')
    await d.locator('.submit').click()
    await gone('.tmPanel [name=ahead]')
  }
  await settings(true)
  await click('[data-screen=shelf]')
  await wait('[data-page=shelf][data-busy=false]')
  await click('.moreImport')
  await page.fill('[name=title]', '蓝港晨报')
  await page.fill(
    '[name=text]',
    '第一章 船帆\n岸边静悄悄。\n第二章 港口\n小船靠岸了。\n第三章 航班\n暮色里，海风吹过码头。',
  )
  await page.uncheck('.tmPanel [name=direct]')
  await click('.tmPanel .submit')
  await wait('[data-page=read][data-busy=false]')
  await click('[data-screen=studio]')
  await wait('[data-page=studio][data-busy=false]')
  const book = (await call('library')).books.find((b) => b.title === '蓝港晨报').id
  await click('.produce')
  await click('.scheduleChapter')
  await wait('.batchName')
  assert.ok(await page.isVisible('.batchMain [value=solo]'))
  assert.equal(await page.inputValue('.tmPanel [name=ranges]'), '1，2')
  await page.waitForFunction(() =>
    document.querySelector('.batchRange')?.title.includes('已选 2 章 · 已分句'),
  )
  assert.equal(await page.isChecked('.tmPanel [name=batchApproval]'), false)
  await click('.batchList')
  await page.fill('.chapterLookup', '港口')
  assert.equal(await page.locator('.chosenRows input').count(), 1)
  await click('.omitFound')
  assert.equal(await page.locator('.chosenRows input').isChecked(), false)
  await click('.selectFound')
  await click('.tmPanel:has(.chosenRows) .submit')
  await gone('.chosenRows')
  assert.equal(await page.inputValue('.tmPanel [name=ranges]'), '1-2')
  assert.equal(await page.inputValue('.tmPanel [name=limit]'), '1')
  await click('.batchOptions > summary')
  await wait('.directNarrator select')
  assert.ok((await page.locator('.directNarrator option').count()) <= 50)
  await page.check('.tmPanel [name=defer]')
  await click('.batchMain [value=solo]')
  await gone('.batchQuote')
  await click('.queueIndicator')
  await click('.queueOrder')
  await page.fill('.orderFind', '港口')
  assert.equal(await page.locator('.orderRows > div').count(), 1)
  await click('.orderRows button[aria-label^=置顶]')
  await click('.tmPanel:has(.orderRows) .submit')
  await gone('.orderRows')
  const task = (await call('workState', { name: 'production' })).tasks[0]
  assert.equal(task.chapter, 2)
  assert.deepEqual(task.ranges, [
    [2, 2],
    [1, 1],
  ])
  await click('.queueToggle')
  await wait('.confirm:has-text("按当前设置继续制作")')
  await click('.confirm .agree')
  await page.waitForFunction(
    async (id) => (await window.tingmo.call('readyChapters', { book: id })).chapters.length === 2,
    book,
    { timeout: 50000 },
  )
  await gone('.queueStatus')
  const line = (await call('open', { book, chapter: 2, mode: 'peek' })).cues[0]
  assert.equal(line.route.solo, true)
  assert.equal(line.route.direct, false)
  assert.equal(line.route.voice, voices[0])
  assert.deepEqual((await call('readyChapters', { book })).chapters, [1, 2])
  await settings(false)
  console.log(
    'PASS single-voice setting, capped chapter lookahead and a bounded two-chapter production',
  )
}
