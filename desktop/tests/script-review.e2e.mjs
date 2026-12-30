import assert from 'node:assert/strict'

export async function verifyScriptReview(_app, page) {
  const call = (method, params = {}) =>
    page.evaluate(([m, p]) => window.tingmo.call(m, p), [method, params])
  const click = (selector) => page.locator(selector).click()
  const wait = (selector) => page.waitForSelector(selector, { state: 'visible' })
  const close = (selector) => page.waitForSelector(selector, { state: 'detached' })
  await click('[data-screen=shelf]')
  await wait('[data-page=shelf][data-busy=false]')
  await click('.moreImport')
  await page.fill('[name=title]', '潮声核对样书')
  await page.fill(
    '[name=text]',
    '第一章 潮声\n“阿江，你回来了吗？”\n“回来了！”\n第二章 出航\n“开船吧！”',
  )
  await page.uncheck('.tmPanel [name=direct]')
  await click('.tmPanel .submit')
  await wait('[data-page=read][data-busy=false]')
  const { id: book } = (await call('library')).books.find((b) => b.title === '潮声核对样书')
  const inspect = (chapter) => call('open', { book, chapter, mode: 'peek', compact: true })
  for (const chapter of [1, 2]) {
    const { cues } = await inspect(chapter)
    await call('updateCues', { book, chapter, cues: cues.map(({ id }) => ({ id, role: '阿江' })) })
  }
  await call('flagCue', { book, chapter: 1, id: 1, enabled: true, note: '核对称呼' })
  await click('[data-screen=studio]')
  await wait('[data-page=studio][data-busy=false]')
  await click('.reviewDesk')
  await page.selectOption('.reviewScope', 'flagged')
  await wait('.issueList article:has-text("核对称呼")')
  await click('.issueList article:has-text("核对称呼") .reviewCheck')
  await wait('.issueCount:has-text("0 条")')
  await page.selectOption('.reviewScope', 'checked')
  await wait('.reviewCheck:has-text("撤销核对")')
  const reviewed = (await inspect(1)).cues[0]
  assert.equal(reviewed.reviewed, true)
  assert.ok(!reviewed.flagged)
  await click('.reviewRename')
  await page.selectOption('.renameRoles [name=from]', '阿江')
  await page.fill('.renameRoles [name=to]', '青河')
  await click('.renameRoles .submit')
  await click('.confirm .agree')
  await close('.renameRoles')
  const first = (await inspect(1)).cues[0]
  assert.equal(first.role, '青河')
  assert.ok(!first.reviewed)
  assert.equal((await inspect(2)).cues[0].role, '青河')
  await click('.reviewDesk')
  await click('.reviewReset')
  await click('.resetClear')
  await page.check('.resetChapters input[value="2"]')
  await click('.resetScript .submit')
  await click('.confirm .decline')
  assert.equal((await inspect(2)).cues[0].role, '青河')
  await click('.resetScript .submit')
  await click('.confirm .agree')
  await close('.resetScript')
  const remaining = await call('scriptReview', { book, action: 'chapters' })
  assert.deepEqual(
    remaining.chapters.map((c) => c.chapter),
    [1],
  )
  assert.equal((await inspect(1)).cues[0].role, '青河')
  assert.notEqual((await inspect(2)).cues[0].role, '青河')
}
