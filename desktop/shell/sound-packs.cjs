'use strict'

const fs = require('node:fs/promises')
const { join, extname, basename, dirname } = require('node:path')
const https = require('node:https')
const {
  packs,
  pins,
  check,
  sha256,
  catalog,
  detect,
  versionOf,
} = require('./sound-pack-catalog.cjs')
const { withArchive } = require('./sound-pack-zip.cjs')

const maxTrack = 10 * 1024 ** 2
const maxBundle = packs.reduce((n, pack) => n + pack.limit, 80 * 1024)
const release =
  'https://github.com/HunterShenSmzh/TingMo/releases/download/1.7.0/TingMo-Immersive-v2.zip'

async function exists(path) {
  return fs.lstat(path).catch((error) => {
    if (error.code !== 'ENOENT') throw error
  })
}

// Use a separate HTTPS request with no service, browser or session headers.
// Only the pinned release may be downloaded. Manual import also supports v1.
async function response(get, signal, url = new URL(release), redirects = 0) {
  check(
    redirects <= 5 &&
      url.protocol === 'https:' &&
      !url.username &&
      !url.password &&
      !url.port &&
      (url.hostname === 'github.com' || url.hostname.endsWith('.githubusercontent.com')),
  )
  const stream = await new Promise((resolve, reject) => {
    const request = get(
      url,
      { agent: false, signal, headers: { 'User-Agent': 'TingMo-Desktop' } },
      resolve,
    )
    const timer = setTimeout(() => request.destroy(Error('连接超时')), 12000)
    const connected = () => clearTimeout(timer)
    request.once('socket', (socket) => socket.once('secureConnect', connected))
    request.once('close', connected)
    request.once('response', connected)
    request.once('error', reject)
    request.setTimeout(30000, () => request.destroy(Error('读取超时')))
  })
  if (stream.statusCode === 200) return stream
  stream.destroy()
  check([301, 302, 303, 307, 308].includes(stream.statusCode) && stream.headers.location)
  return response(get, signal, new URL(stream.headers.location, url), redirects + 1)
}

async function download(path, get, signal, progress) {
  const file = await fs.open(path, 'wx', 0o600)
  let source
  try {
    signal.throwIfAborted()
    source = await response(get, signal)
    const total = Number(source.headers['content-length'] || 0)
    check(Number.isSafeInteger(total) && total >= 0 && total <= maxBundle)
    let received = 0
    for await (const chunk of source) {
      signal.throwIfAborted()
      received += chunk.length
      check(received <= maxBundle)
      await file.writeFile(chunk)
      progress(received, total)
    }
    check(!total || total === received)
  } finally {
    source?.destroy()
    await file.close()
  }
}

async function packContents(pack, entries, allowed) {
  const first = entries.values().next().value
  const table =
    first.name === pack.id + '.tsv' ? (await first.read(512 * 1024)).toString('utf8') : 'original'
  const info = catalog(pack.id, table, allowed)
  let count = info.hashes.size + Number(table !== 'original')
  const credits = entries.get('CREDITS.md')
  if (credits) {
    count++
    await credits.read(pack.id === 'effects' ? 131072 : 65536)
  }
  check(entries.size === count)
  for (const id of info.hashes.keys()) check(entries.has(id + '.mp3'))
  return { ...info, id: pack.id, entries, limit: pack.limit }
}

async function unpack(path, online, allowed, use) {
  return withArchive(path, maxBundle, async (digest, size, inspect) => {
    const bundle = allowed.bundles.indexOf(digest)
    check(!online || bundle === 0)
    const entries = await inspect()
    if (bundle < 0) {
      const pack = detect(entries.keys().next().value)
      check(pack && size <= pack.limit)
      return use([await packContents(pack, entries, allowed)])
    }
    const legacy = bundle === 2
    check(entries.size === (legacy ? 3 : 4))
    const groups = []
    for (const pack of packs) {
      const name = 'TingMo-' + pack.id + '-v' + (pack.version - Number(legacy)) + '.zip'
      const nested = await entries.get(name).nested(pack.limit)
      groups.push(await packContents(pack, nested, allowed))
    }
    if (!legacy) await entries.get('AUDIO-LICENSE.md').read(65536)
    return use(groups)
  })
}

async function checked(path, limit) {
  const info = await fs.lstat(path)
  check(info.isFile() && info.nlink === 1 && info.size > 0 && info.size <= limit)
  const handle = await fs.open(path, 'r')
  try {
    const current = await handle.stat()
    check(info.ino === current.ino && info.dev === current.dev && current.size === info.size)
    const data = Buffer.alloc(info.size)
    let at = 0
    while (at < data.length) {
      const { bytesRead } = await handle.read(data, at, data.length - at, at)
      check(bytesRead)
      at += bytesRead
    }
    return data
  } finally {
    await handle.close()
  }
}

async function readPackTrack(path) {
  try {
    const parent = await fs.lstat(dirname(path))
    const name = basename(path)
    check(parent.isDirectory() && !parent.isSymbolicLink() && /^[a-f0-9]{64}\.mp3$/.test(name))
    const data = await checked(path, maxTrack)
    check(sha256(data) + '.mp3' === name)
    return data
  } catch {
    throw Error('素材缺失或校验失败，请检查沉浸音效资源包。')
  }
}

function createSoundPacks({ directory, dialog, window, allowed = pins, get = https.get }) {
  const root = join(directory, 'sound-packs')
  const library = join(root, 'library.json')
  const pending = join(root, 'pending.json')
  const temporary = join(root, 'incoming.part')
  const archive = join(root, 'download.part')
  const track = (hash) => join(root, hash + '.mp3')
  let phase = '',
    received = 0,
    total = 0,
    boot,
    controller
  let installed = {},
    manifest = {},
    failures = {},
    error = '',
    identity
  const hashes = new Map()
  function index() {
    hashes.clear()
    for (const { hashes: tracks } of Object.values(installed))
      for (const [id, digest] of tracks) hashes.set(id, digest)
  }

  function state() {
    return {
      version: versionOf(installed, allowed),
      assets: packs.flatMap(({ id }) => installed[id]?.assets || []),
      packs: packs.map(({ id, name }) => ({
        id,
        name,
        bytes: installed[id]?.bytes || 0,
        count: installed[id]?.assets.length || 0,
        error: failures[id] || '',
      })),
      busy: Boolean(phase),
      phase,
      received,
      total,
      error,
    }
  }

  async function folder(create = false) {
    if (create) await fs.mkdir(root, { recursive: true })
    const stat = await exists(root)
    if (!stat && !create) return false
    check(stat?.isDirectory() && !stat.isSymbolicLink())
    identity ??= stat
    check(identity.dev === stat.dev && identity.ino === stat.ino)
    return true
  }
  const read = (digest) => readPackTrack(track(digest))
  async function discard(path) {
    check(await folder())
    const file = await exists(path)
    if (file) {
      check(file.isFile() && file.nlink === 1)
      await fs.unlink(path)
    }
  }
  async function publish(path, data) {
    check(await folder())
    await fs.writeFile(temporary, data, { mode: 0o600, flag: 'wx' })
    await fs.rename(temporary, path)
  }
  function referenced(tables) {
    const files = new Set()
    for (const { id } of packs) {
      if (!tables?.[id]) continue
      try {
        for (const digest of catalog(id, tables[id], allowed).hashes.values()) files.add(digest)
      } catch {
        // A damaged or forged catalog can never authorize a deletion.
      }
    }
    return files
  }

  // Blobs are addressed solely by their trusted SHA. The one atomic change is
  // the index swap. The journal handles both sides of a crash during that swap.
  async function recover() {
    await discard(temporary)
    if (!(await exists(pending))) return
    const changes = JSON.parse(await checked(pending, 8 * 1024 ** 2))
    const keep = referenced(manifest)
    for (const tables of [changes.before, changes.after])
      for (const digest of referenced(tables)) if (!keep.has(digest)) await discard(track(digest))
    await discard(pending)
  }

  async function load() {
    phase = 'verify'
    try {
      if (!(await folder())) return
      await discard(archive)
      if (await exists(library)) {
        const tables = JSON.parse(await checked(library, 4 * 1024 ** 2))
        for (const { id } of packs) {
          if (!Object.hasOwn(tables, id)) continue
          try {
            const info = catalog(id, tables[id], allowed)
            manifest[id] = info.table
            let bytes = 0
            for (const digest of info.hashes.values()) bytes += (await read(digest)).length
            installed[id] = { ...info, bytes }
          } catch {
            failures[id] = '素材校验失败，请重新导入。'
          }
        }
      }
      index()
      await recover()
    } catch {
      error = '无法读取本机音库，请检查存放位置或重新导入。'
    } finally {
      phase = ''
    }
  }

  async function update(groups, removing = []) {
    const next = { ...manifest },
      ready = { ...installed },
      invalid = { ...failures }
    for (const id of removing) {
      delete next[id]
      delete ready[id]
      delete invalid[id]
    }
    for (const group of groups) next[group.id] = group.table
    await publish(pending, JSON.stringify({ before: manifest, after: next }))
    try {
      for (const { id, table, assets, entries, hashes: tracks, limit, digest } of groups) {
        let bytes = 0
        for (const [key, hash] of tracks) {
          const audio = await entries.get(key + '.mp3').read(maxTrack)
          bytes += audio.length
          check(bytes <= limit && sha256(audio) === hash)
          const path = track(hash)
          if (await exists(path)) {
            try {
              await read(hash)
              continue
            } catch {
              const info = await fs.lstat(path)
              check(info.isFile() && info.nlink === 1)
            }
          }
          await publish(path, audio)
        }
        ready[id] = { table, assets, hashes: tracks, digest, bytes }
        delete invalid[id]
      }
      await publish(library, JSON.stringify(next))
      manifest = next
      installed = ready
      failures = invalid
      error = ''
      index()
    } finally {
      await recover().catch(() => {
        error = '部分素材仍在使用，将在下次启动时清理。'
      })
    }
  }

  async function modify(action, pack) {
    if (action === 'remove') {
      const ids = packs.map((p) => p.id)
      check(pack === 'all' || ids.includes(pack))
      await folder(true)
      await recover()
      return update([], pack === 'all' ? ids : [pack])
    }
    const online = action === 'download'
    let path = archive
    if (!online) {
      const choice = await dialog.showOpenDialog(window(), {
        title: '导入沉浸音效资源包',
        properties: ['openFile'],
        filters: [{ name: '听墨音效资源包', extensions: ['zip'] }],
      })
      if (choice.canceled || !choice.filePaths.length) return { canceled: true }
      path = choice.filePaths[0]
      check(extname(path).toLowerCase() === '.zip' && (await fs.lstat(path)).isFile())
    }
    await folder(true)
    await recover()
    try {
      if (online) {
        const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(3600000)])
        await download(path, get, signal, (done, size) => {
          received = done
          total = size
        })
        signal.throwIfAborted()
        phase = 'verify'
      }
      await unpack(path, online, allowed, (groups) => update(groups))
    } finally {
      if (online) await discard(archive)
    }
  }

  async function call({ action, pack, id } = {}) {
    await (boot ??= load())
    if (action === 'state') return state()
    if (action === 'read') return { bytes: await read(hashes.get(id)) }
    if (action === 'cancel') {
      if (phase === 'download') controller?.abort()
      return state()
    }
    if (!['import', 'download', 'remove'].includes(action)) throw Error('未知的音效资源操作。')
    if (phase) throw Error('音库正在更新，请稍后再试。')
    phase = action
    if (action === 'download') controller = new AbortController()
    received = total = 0
    let result
    try {
      result = await modify(action, pack)
    } catch (e) {
      if (controller?.signal.aborted) result = { canceled: true }
      else if (e.code === 'ENOSPC') throw Error('磁盘空间不足，请释放空间后重试。')
      else if (phase === 'download') throw Error('下载中断，请重试或手动导入资源包。')
      else if (phase === 'remove') throw Error('无法移除素材，请检查音库存放位置。')
      else throw Error('资源包校验或安装失败，原有音库已保留。请使用未经修改的听墨音效 ZIP。')
    } finally {
      phase = ''
      controller = null
      received = total = 0
    }
    return { ...state(), ...result }
  }

  return {
    call,
    file: (id) => (hashes.has(id) ? track(hashes.get(id)) : ''),
    digest: (id) => hashes.get(id) || '',
    get busy() {
      return Boolean(phase)
    },
  }
}

module.exports = { createSoundPacks, readPackTrack }
