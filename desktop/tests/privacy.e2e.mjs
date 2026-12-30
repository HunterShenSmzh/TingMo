import { _electron as electron } from 'playwright-core'
import { mkdir, mkdtemp, readdir, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'
import assert from 'node:assert/strict'

const project = fileURLToPath(new URL('../', import.meta.url))
const output = join(project, 'build', 'ui-test')
await mkdir(output, { recursive: true })
const dir = await mkdtemp(join(output, 'locked-'))
await writeFile(join(dir, 'privacy.json'), JSON.stringify({ enabled: true, delay: 30 }), {
  flag: 'wx',
})
const app = await electron.launch({
  cwd: project,
  args: [
    '.',
    '--ui-test',
    '--mute-audio',
    '--disable-gpu',
    '--user-data-dir=' + join(dir, 'studio'),
    '--data-dir=' + dir,
  ],
  timeout: 25000,
})
try {
  await app.firstWindow()
  const find = () => app.windows().find((w) => w.url() === 'tingmo://studio/lock.html')
  if (!find())
    await app
      .context()
      .waitForEvent('page', {
        timeout: 14000,
        predicate: async (page) => {
          await page.waitForURL('tingmo://studio/lock.html', { timeout: 12000 })
          return true
        },
      })
      .catch(() => {})
  const gate = find()
  assert.ok(gate)
  await gate.waitForSelector('button')
  assert.equal(await gate.evaluate(() => window.tingmo), undefined)
  assert.equal(await gate.evaluate(() => typeof window.lockScreen.unlock), 'function')
  assert.ok(app.windows().every((w) => w.url() !== 'tingmo://studio/index.html'))
  assert.equal((await readdir(dir)).includes('library.sqlite'), false)
  console.log('PASS locked startup isolates the verification window and defers opening the library')
} finally {
  await app
    .evaluate(({ BrowserWindow }) => {
      for (const w of BrowserWindow.getAllWindows()) if (!w.isDestroyed()) w.destroy()
    })
    .catch(() => {})
  await app.close().catch(() => {})
}
