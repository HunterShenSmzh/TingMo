import assert from 'node:assert/strict'
import { resolve, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'

export async function verifyShelfGroups(app, page, root) {
  const sandbox = resolve(fileURLToPath(new URL('../build/ui-test/', import.meta.url)))
  assert.equal(dirname(resolve(root)), sandbox)
  const runtime = await app.evaluate(({ app }) => ({
    testing: process.argv.includes('--ui-test'),
    dir: app.getPath('userData'),
  }))
  assert.ok(runtime.testing)
  assert.equal(resolve(runtime.dir), resolve(root, 'active', 'studio'))
  const call = (method, params = {}) =>
    page.evaluate(([m, p]) => window.tingmo.call(m, p), [method, params])
  const click = (s) => page.locator(s).click()
  const closed = (s) => page.waitForSelector(s, { state: 'detached' })
  const prefix = '多组回归'
  const first = prefix + ' · 短篇'
  const second = prefix + ' · 长篇'
  const a = '多组测试晨读',
    b = '多组测试航海',
    c = '多组测试空组',
    d = '多组测试同听'
  const before = await call('library')
  assert.ok(!before.books.some((item) => item.title.startsWith(prefix)))
  assert.ok(!before.groups.some((name) => [a, b, c, d].includes(name)))
  const { id: short } = await call('importText', { title: first, text: '扑通，浮标动了。' })
  const { id: long } = await call('importText', {
    title: second,
    text: '潮水带来远方的来信，码头上的孩子抬头看见一只白鸟。',
  })
  await call('updateBook', { book: short, group: a, author: 'A' })
  await call('updateBook', { book: long, author: 'B' })
  const data = await call('open', { book: short, chapter: 1, mode: 'peek' })
  for (const cue of data.cues)
    await call('speakCue', {
      book: short,
      chapter: 1,
      id: cue.id,
      speech: { silent: true, text: '' },
    })
  for (const name of ['settings', 'shelf']) {
    await click('[data-screen=' + name + ']')
    await page.waitForSelector('[data-page=' + name + '][data-busy=false]')
  }
  const record = async (id) => (await call('library')).books.find((item) => item.id === id)
  const search = async (term) => {
    await page.selectOption('.bookGroup', '')
    await page.fill('.librarySearch input', term)
  }
  await search(first)
  await page.waitForFunction(
    (title) => document.querySelector('.hero h1').textContent === title,
    first,
  )
  await click('.bookInfo')
  const editor = '.tmPanel:has([name=description])'
  await page.fill(editor + ' [name=description]', '海边的一天。\n晨风。')
  await page.fill(editor + ' [name=group]', b)
  await click(editor + ' .submit')
  await closed(editor)
  const edited = await record(short)
  assert.equal(edited.description, '海边的一天。\n晨风。')
  assert.deepEqual(edited.groups, [a, b])
  await click('.manageShelfGroups')
  await page.fill('.groupManager [name=group]', c)
  await click('.groupManager .submit')
  await closed('.groupManager')
  await page.selectOption('.bookGroup', 'g:' + c)
  assert.equal(await page.locator('.covers .volume').count(), 0)
  await click('.manageShelfGroups')
  await click('.groupCatalog div:has-text("' + c + '") button:has-text("重命名")')
  await page.fill('.renameGroup [name=to]', d)
  await click('.renameGroup .submit')
  await closed('.renameGroup')
  const batch = async (mode, name) => {
    await search(prefix)
    await click('.multiBooks')
    await click('.selectBooks')
    await click('[data-batch=group]')
    await page.selectOption('.batchGroups [name=groupOperation]', mode)
    await page.fill('.batchGroups [name=group]', name)
    await click('.batchGroups .submit')
    await closed('.batchGroups')
  }
  await batch('add', d)
  assert.deepEqual((await record(short)).groups, [a, b, d])
  assert.deepEqual((await record(long)).groups, [d])
  await batch('remove', a)
  assert.deepEqual((await record(short)).groups, [b, d])
  await page.selectOption('.bookGroup', 'g:' + d)
  assert.equal(await page.locator('.covers .volume').count(), 2)
  if ((await page.getAttribute('.reverseShelf', 'aria-pressed')) === 'true')
    await click('.reverseShelf')
  for (const [mode, id] of [
    ['added', long],
    ['author', short],
    ['length', long],
    ['ready', short],
  ]) {
    await page.selectOption('.bookSort', mode)
    await page.waitForFunction(
      (id) => +document.querySelector('.covers .volume')?.dataset.bookId === id,
      id,
    )
  }
  await click('.reverseShelf')
  await page.waitForFunction(
    (id) => +document.querySelector('.covers .volume')?.dataset.bookId === id,
    long,
  )
  await click('.reverseShelf')
  await page.selectOption('.bookSort', 'recent')
  await click('.manageShelfGroups')
  await click('.groupCatalog div:has-text("' + d + '") button:has-text("删除")')
  await click('.deleteGroup .submit')
  await closed('.deleteGroup')
  assert.deepEqual((await record(short)).groups, [b])
  assert.deepEqual((await record(long)).groups, [])
  await page.selectOption('.bookGroup', 'ungrouped')
  assert.equal(await page.locator('.covers .volume[data-book-id="' + short + '"]').count(), 0)
  assert.equal(await page.locator('.covers .volume[data-book-id="' + long + '"]').count(), 1)
  await search('')
}
