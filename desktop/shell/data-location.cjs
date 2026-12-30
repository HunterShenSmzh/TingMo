'use strict'

const { randomUUID, createHash } = require('node:crypto')
const { createReadStream, lstatSync, readFileSync, promises: fs } = require('node:fs')
const { isAbsolute, relative, resolve, join, parse, sep } = require('node:path')

const pointer = 'data-location.json'
const identity = '.tingmo-data.json'
const db = 'library.sqlite'
const documents = [
  db,
  'services.json',
  'usage.json',
  'sources.json',
  'privacy.json',
  'production-log.json',
]
// Only private app data. External books, linked key files, arbitrary files and
// Chromium's live profile are never enumerated or copied.
const stores = new Map([
  ['recordings', /^[a-f0-9]{64}\.(wav|mp3)$/],
  ['speech', /^[a-f0-9]{64}\.wav$/],
  ['reader-assets', /^[a-f0-9]{64}\.(font|jpg)$/],
  ['service-samples', /^[a-f0-9-]{36}\.bin$/],
  ['sound-packs', /^(?:library\.json|[a-f0-9]{64}\.mp3)$/],
])
const assert = (condition, message = '目录或文件已变化，请重新选择位置。') => {
  if (!condition) throw Error(message)
}
function inside(base, path) {
  const diff = relative(base, path)
  return diff !== '..' && !diff.startsWith('..' + sep) && !isAbsolute(diff)
}
function inspectFolder(path) {
  assert(isAbsolute(path) && path === resolve(path))
  let part = parse(path).root,
    info
  for (const name of path.slice(part.length).split(sep)) {
    if (name) part = join(part, name)
    info = lstatSync(part, { bigint: true })
    assert(info.isDirectory() && !info.isSymbolicLink(), '请选择普通文件夹，路径不能包含链接。')
  }
  return info
}
function fileInfo(path, optional = false) {
  const info = lstatSync(path, { bigint: true, throwIfNoEntry: false })
  if (!info && optional) return
  assert(info?.isFile() && info.nlink === 1n, '数据文件不存在或包含链接，已停止切换。')
  return info
}
function readMarker(path) {
  assert(fileInfo(path).size <= 32768n)
  return JSON.parse(readFileSync(path, 'utf8'))
}
function activeDirectory(root) {
  const path = join(root, pointer)
  if (!fileInfo(path, true)) return root
  const { directory, id } = readMarker(path)
  assert(
    typeof directory === 'string' &&
      typeof id === 'string' &&
      id.length === 36 &&
      !inside(root, directory),
  )
  inspectFolder(directory)
  assert(readMarker(join(directory, identity)).id === id && fileInfo(join(directory, db)).size > 0n)
  return directory
}
const same = (a, b) => a && b && a.dev === b.dev && a.ino === b.ino
function unchanged(a, b) {
  return same(a, b) && a.size === b.size && a.mtimeNs === b.mtimeNs && a.ctimeNs === b.ctimeNs
}
async function inventory(directory) {
  inspectFolder(directory)
  const entries = []
  let bytes = 0
  const add = (name, optional) => {
    const info = fileInfo(join(directory, name), optional)
    if (!info) return
    bytes += Number(info.size)
    entries.push({ name, info })
  }
  for (const name of documents) add(name, name !== db)
  for (const [name, valid] of stores) {
    const path = join(directory, name)
    if (!lstatSync(path, { throwIfNoEntry: false })) continue
    inspectFolder(path)
    for await (const entry of await fs.opendir(path)) {
      if (valid.test(entry.name)) add(join(name, entry.name), false)
    }
  }
  return { entries, bytes }
}
async function space(parent, bytes) {
  const { bavail, bsize } = await fs.statfs(parent, { bigint: true })
  const free = Number(bavail * bsize)
  assert(
    free >= bytes + Math.max(16 * 1024 ** 2, Math.ceil(bytes * 0.01)),
    '目标磁盘空间不足，请选择其他位置。',
  )
  return free
}
async function copyChecked(source, target, progress, written) {
  const digest = createHash('sha256')
  const output = await fs.open(target, 'wx', 0o600)
  try {
    for await (const chunk of createReadStream(source)) {
      digest.update(chunk)
      await output.writeFile(chunk)
      progress(chunk.length)
    }
    await output.sync()
  } finally {
    const info = await output.stat({ bigint: true }).finally(() => output.close())
    const closed = fileInfo(target)
    assert(same(info, closed))
    written.push([target, closed])
  }
  const verify = createHash('sha256')
  for await (const chunk of createReadStream(target)) verify.update(chunk)
  assert(digest.digest('hex') === verify.digest('hex'), '副本校验失败，仍使用原位置。')
}
function writeNew(path, value) {
  return fs.writeFile(path, JSON.stringify(value), { flag: 'wx', mode: 0o600, flush: true })
}
function createLocation({ root, directory, dialog, window, progress = () => {} }) {
  let pending
  async function choose() {
    pending = null
    const choice = await dialog.showOpenDialog(window(), {
      title: '选择存放听墨数据的文件夹',
      properties: ['openDirectory', 'createDirectory'],
    })
    if (choice.canceled || !choice.filePaths.length) return null
    const parent = choice.filePaths[0]
    const base = inspectFolder(parent)
    const target = join(parent, '听墨数据')
    assert(
      !inside(directory, target) && !inside(root, target) && !inside(target, directory),
      '请选择当前数据目录以外的位置。',
    )
    assert(
      !lstatSync(target, { throwIfNoEntry: false }),
      '这里已有「听墨数据」文件夹，请选择其他位置，原有文件不会被覆盖。',
    )
    const { entries, bytes } = await inventory(directory)
    const free = await space(parent, bytes)
    const token = randomUUID()
    pending = { parent, target, base, token, expires: Date.now() + 600000 }
    return { target, bytes, files: entries.length, free, token }
  }
  async function transfer(token) {
    const selection = pending
    pending = null
    assert(
      selection && selection.token === token && Date.now() < selection.expires,
      '位置选择已失效，请重新选择。',
    )
    const { parent, base, target } = selection
    assert(same(base, inspectFolder(parent)))
    for (const suffix of ['-wal', '-journal']) {
      assert(!fileInfo(join(directory, db + suffix), true)?.size, '书库仍在写入，请稍后重试。')
    }
    const { entries, bytes } = await inventory(directory)
    await space(parent, bytes)
    assert(same(base, inspectFolder(parent)))
    await fs.mkdir(target, { mode: 0o700 })
    const created = inspectFolder(target)
    const written = [],
      subfolders = new Map()
    let done = 0,
      last = 0
    const tick = (n) => {
      done += n
      const now = Date.now()
      if (now - last >= 120 || done === bytes) {
        last = now
        progress({ done, bytes })
      }
    }
    const id = randomUUID()
    const temp = join(root, pointer + '.' + id + '.tmp')
    try {
      for (const { name, info } of entries) {
        const source = join(directory, name),
          dest = join(target, name)
        assert(same(created, inspectFolder(target)))
        if (name.includes(sep)) {
          const sub = name.split(sep)[0],
            path = join(target, sub)
          inspectFolder(join(directory, sub))
          if (!subfolders.has(path)) {
            await fs.mkdir(path, { mode: 0o700 })
            subfolders.set(path, inspectFolder(path))
          }
          assert(same(subfolders.get(path), inspectFolder(path)))
        }
        assert(unchanged(info, fileInfo(source)))
        await copyChecked(source, dest, tick, written)
        const copy = fileInfo(dest)
        assert(copy.size === info.size && unchanged(info, fileInfo(source)))
      }
      const final = await inventory(directory)
      const previous = new Map(entries.map((e) => [e.name, e.info]))
      assert(
        final.entries.length === entries.length &&
          final.entries.every((e) => unchanged(previous.get(e.name), e.info)),
        '迁移期间数据发生了变化，请停止其他操作后重试。',
      )
      assert(same(created, inspectFolder(target)))
      for (const [path, info] of subfolders) assert(same(info, inspectFolder(path)))
      for (const [path, info] of written) assert(unchanged(info, fileInfo(path)))
      const marker = join(target, identity)
      await writeNew(marker, { id })
      written.push([marker, fileInfo(marker)])
      await writeNew(temp, { id, directory: target })
      written.push([temp, fileInfo(temp)])
      // Publish the new location last. The entire source remains a usable snapshot.
      assert(activeDirectory(root) === directory)
      await fs.rename(temp, join(root, pointer))
    } catch (error) {
      // Only undo files created by this attempt whose identities remain unchanged.
      try {
        if (same(created, inspectFolder(target))) {
          for (const [path, info] of written.reverse()) {
            const parentPath = resolve(path, '..')
            if (
              subfolders.has(parentPath) &&
              !same(subfolders.get(parentPath), inspectFolder(parentPath))
            )
              continue
            if (unchanged(info, fileInfo(path, true))) await fs.unlink(path)
          }
          for (const [path, info] of subfolders)
            if (same(info, inspectFolder(path))) await fs.rmdir(path)
          await fs.rmdir(target)
        }
      } catch {}
      throw error
    }
  }
  return { choose, transfer }
}
module.exports = { createLocation, activeDirectory, inventory }
