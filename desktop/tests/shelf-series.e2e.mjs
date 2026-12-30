import assert from 'node:assert/strict'

// Run in the isolated workflow library after the player checks have returned to settings.
export async function verifySeries(_app, page) {
  const call = (method, params = {}) =>
    page.evaluate(([m, p]) => window.tingmo.call(m, p), [method, params])
  const click = (selector) => page.locator(selector).click()
  const absent = (selector) => page.waitForSelector(selector, { state: 'detached' })
  const first = await call('importText', {
    title: '星屿 第一卷 归航',
    text: '第一章 序曲\n星屿上空静静飘着云。',
  })
  const second = await call('importText', {
    title: '星屿 Vol. 2',
    text: '第一章 出发\n星屿的渡轮鸣了笛。',
  })
  await click('[data-screen=shelf]')
  await page.waitForSelector('[data-page=shelf][data-busy=false]')
  await page.fill('.librarySearch input', '')
  await page.selectOption('.bookGroup', '')
  await click('.seriesManage')
  if ((await page.locator('.discoverSeries').getAttribute('aria-pressed')) === 'false')
    await click('.discoverSeries')
  await click('.seriesList button:has-text("星屿")')
  assert.equal(await page.inputValue('.tmPanel input[name=series]'), '星屿')
  await click('.tmPanel[open]:has(.volumeOrder) .submit')
  await absent('.tmPanel:has(.volumeOrder)')
  await absent('.seriesManager')
  const folder = '.shelfFolder:has-text("星屿")'
  if (await page.locator('.seriesFolders[aria-pressed=false]').count())
    await click('.seriesFolders[aria-pressed=false]')
  await click(folder)
  await page.waitForSelector('.seriesStats strong:has-text("0 / 2")')
  assert.deepEqual(await page.locator('.seriesStats strong').allTextContents(), [
    '0%',
    '0 / 2',
    '0 元',
  ])
  const start = '.folderVolume[data-book-id="' + first.id + '"]',
    end = '.folderVolume[data-book-id="' + second.id + '"]'
  await page.locator(start).dragTo(page.locator(end))
  await page.waitForSelector(start + '[data-moved=true]')
  assert.equal((await call('library')).books.find((b) => b.id === first.id).volume, 2)
  await page.keyboard.press('Escape')
  await absent('.seriesFolder')
  await click('.multiBooks')
  await click(folder + ' .volmeta')
  await click(start)
  await page.keyboard.press('Escape')
  await absent('.seriesFolder')
  assert.equal(await page.locator(folder).getAttribute('aria-pressed'), 'mixed')
  await click(folder + ' .folderMark')
  assert.match(await page.textContent('.bookCount'), /已选 2 /)
  await page.keyboard.press('Escape')
  const ids = () =>
    page.locator('.covers .volume').evaluateAll((nodes) => nodes.map((b) => b.dataset.bookId))
  const before = await ids()
  await page.locator('.covers .volume').first().press('Alt+ArrowRight')
  await page.waitForFunction(
    (id) =>
      document.querySelector('.bookSort')?.value === 'manual' &&
      document.querySelector('.covers .volume')?.dataset.bookId === id,
    before[1],
  )
  const after = await ids()
  assert.deepEqual(after, [before[1], before[0], ...before.slice(2)])
  await page.selectOption('.bookSort', 'name')
  await page.waitForFunction(
    async () => (await window.tingmo.call('library')).settings.sort === 'name',
  )
  await page.selectOption('.bookSort', 'manual')
  await page.waitForFunction(
    async () => (await window.tingmo.call('library')).settings.sort === 'manual',
  )
  assert.deepEqual(await ids(), after)
  await click(folder)
  await click('.seriesFolder button:has-text("重命名系列")')
  await page.fill('.renameSeries input[name=series]', '星屿航记')
  await click('.renameSeries .submit')
  await absent('.renameSeries')
  await absent('.seriesFolder')
  const renamed = (await call('library')).books.filter((b) => b.series === '星屿航记')
  assert.equal(renamed.length, 2)
  assert.equal(renamed.find((b) => b.id === second.id).volume, 1)
  await click('.shelfFolder:has-text("星屿航记")')
  await click('.dissolveSeries')
  await click('.confirmDissolve .submit')
  await absent('.confirmDissolve')
  await absent('.seriesFolder')
  const state = await call('library')
  assert.ok(
    [first.id, second.id].every((id) => state.books.find((b) => b.id === id)?.series === ''),
  )
  console.log('PASS shelf suggestions, drag, mixed selection, manual order restore and dissolve')
}
