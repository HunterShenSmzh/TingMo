import { _electron as electron } from 'playwright-core'
import assert from 'node:assert/strict'
import { mkdtemp, readFile, readdir, stat } from 'node:fs/promises'
import { dirname, join, relative, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const base = fileURLToPath(new URL('../build/', import.meta.url))
const dir = resolve(process.argv[2])
assert.match(
  relative(base, dir).replaceAll('\\', '/'),
  /^package-[a-f0-9]+\/zip check\/TingMo-[\d.]+-win-x64$/,
)
const pkg = JSON.parse(await readFile(join(dir, 'resources/app/package.json'), 'utf8'))
const manifest = JSON.parse(await readFile(new URL('../package.json', import.meta.url), 'utf8'))
assert.equal(pkg.version, manifest.version)
const notices = await readFile(join(dir, 'THIRD_PARTY_NOTICES.md'), 'utf8')
assert.ok(notices.includes('](resources/app/user-agreement.txt)'))
for (const [, path] of notices.matchAll(/\]\((?!https?:\/\/)([^)]+)\)/g))
  assert.ok((await stat(join(dir, path))).isFile(), 'Missing packaged notice target ' + path)
assert.deepEqual((await readdir(join(dir, 'resources/app/node_modules'))).sort(), [
  'foliate-js',
  'undici',
])
assert.deepEqual((await readdir(join(dir, 'resources/app'))).sort(), [
  'node_modules',
  'package.json',
  'samples',
  'shell',
  'ui',
  'user-agreement.txt',
])
const data = await mkdtemp(join(base, 'package-test-'))
const env = {
  ...process.env,
  APPDATA: data,
  LOCALAPPDATA: data,
  TEMP: data,
  TMP: data,
  JAVA_HOME: join(data, 'no-system-java'),
  PATH: join(process.env.SystemRoot, 'System32'),
}
for (const name of Object.keys(env))
  if (
    (name.toLowerCase() === 'path' && name !== 'PATH') ||
    [
      'JAVA_TOOL_OPTIONS',
      'JDK_JAVA_OPTIONS',
      '_JAVA_OPTIONS',
      'NODE_OPTIONS',
      'ELECTRON_RUN_AS_NODE',
    ].includes(name)
  )
    delete env[name]

async function run(first) {
  const app = await electron.launch({
    executablePath: join(dir, 'TingMo.exe'),
    env,
    cwd: dirname(dir),
    args: [
      '--data-dir=' + join(data, '隔离书库 01'),
      '--user-data-dir=' + join(data, 'profile'),
      '--mute-audio',
      '--disable-gpu',
      ...(first ? ['--ui-test'] : []),
    ],
    timeout: 35000,
  })
  try {
    const page = await app.firstWindow()
    const errors = []
    page.on('pageerror', (error) => errors.push(error.message))
    await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].hide())
    page.setDefaultTimeout(30000)
    const call = (method, params = {}) =>
      page.evaluate(([method, params]) => window.tingmo.call(method, params), [method, params])
    assert.equal(await app.evaluate(({ app }) => app.isPackaged), true)
    assert.equal(await page.evaluate(() => window.tingmo.packaged), true)
    if (first) {
      // A packaged program cannot bypass first-use consent with a development flag.
      await page.locator('.welcomeAgreement .readAgreement').evaluate((el) => el.click())
      assert.match(await page.locator('.agreementText').textContent(), /非商业/)
      await page.locator('.agreementText .submit').evaluate((el) => el.click())
      await page.locator('.welcomeAgreement .submit').evaluate((el) => el.click())
    }
    await page.waitForSelector('[data-ready=true]')
    assert.equal((await call('agreement')).accepted, true)
    if (first) {
      assert.equal((await call('library')).books.length, 0)
      await call('sample', { index: 0 })
    }
    const { books } = await call('library')
    assert.equal(books.length, 1)
    assert.equal(books[0].title, '雾港来信')
    const chapter = await call('open', { book: books[0].id, chapter: 1, mode: 'peek' })
    assert.ok(chapter.cues.length > 0)
    assert.equal((await call('sound', { action: 'state' })).assets.length, 0)
    assert.equal(await page.evaluate(async () => !!(await import('/engine/view.js'))), true)
    assert.deepEqual(errors, [])
    console.log(
      first
        ? 'PASS packaged agreement, offline runtime, sample import and reader'
        : 'PASS packaged restart and isolated library',
    )
  } finally {
    await app.close()
  }
}
await run(true)
await run(false)
