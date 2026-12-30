import { mkdir, mkdtemp, rmdir, unlink } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { setTimeout as wait } from 'node:timers/promises'
import { Services } from '../shell/services.cjs'

const storage = {
  isEncryptionAvailable: () => true,
  getSelectedStorageBackend: () => 'gnome_libsecret',
  encryptString: (v) => Buffer.from(v),
  decryptString: (v) => v.toString(),
}
export async function serviceFixture(t, handler) {
  const build = fileURLToPath(new URL('../build/', import.meta.url))
  await mkdir(build, { recursive: true })
  const dir = await mkdtemp(join(build, 'test-service-fixture-'))
  const file = join(dir, 'services.json'),
    source = join(dir, 'mock.json')
  t.after(async () => {
    await rmdir(join(dir, 'service-samples')).catch((e) => {
      if (e.code !== 'ENOENT') throw e
    })
    for (const item of [file, source])
      await unlink(item).catch((e) => {
        if (e.code !== 'ENOENT') throw e
      })
    for (let i = 0; ; i++) {
      try {
        await rmdir(dir)
        break
      } catch (e) {
        if (i >= 5 || !['ENOTEMPTY', 'EBUSY'].includes(e.code)) throw e
        await wait(50 * (i + 1))
      }
    }
  })
  const requests = []
  const fetch = async (raw, options) => {
    const url = new URL(raw)
    const req = { ...options, host: url.hostname, path: url.pathname, query: url.searchParams }
    if (typeof req.body === 'string') req.body = JSON.parse(req.body)
    requests.push(req)
    return handler(req)
  }
  const open = () => new Services(dir, storage, null, fetch)
  const api = open()
  return { requests, file, source, api, open }
}
