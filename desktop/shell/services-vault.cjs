'use strict'

const { createCipheriv, createDecipheriv, randomBytes, scrypt } = require('node:crypto')
const { promisify } = require('node:util')
const { realpath, lstat, open, writeFile } = require('node:fs/promises')
const { join, dirname, extname, relative, sep, isAbsolute } = require('node:path')
const { addProfile } = require('./services-profiles.cjs')

const derive = promisify(scrypt)
const header = Buffer.from('TingMoVault\x01', 'ascii')
const limit = 2 * 1024 * 1024
const filters = [{ name: '听墨加密服务配置', extensions: ['tmvault'] }]
const busy = new WeakSet()

// File version fixes the work factor. No memory/cost parameters come from disk.
async function protect(passphrase, input, decrypt) {
  const start = header.length,
    offset = start + 16 + 12
  if (
    input.length > limit ||
    (decrypt && (input.length <= offset + 16 || !input.subarray(0, start).equals(header)))
  )
    throw new Error()
  const prefix = decrypt ? input.subarray(0, offset) : Buffer.concat([header, randomBytes(28)])
  const key = await derive(passphrase, prefix.subarray(start, start + 16), 32, {
    N: 65536,
    r: 8,
    p: 1,
    maxmem: 128 * 1024 * 1024,
  })
  try {
    const cipher = (decrypt ? createDecipheriv : createCipheriv)(
      'aes-256-gcm',
      key,
      prefix.subarray(-12),
      { authTagLength: 16 },
    )
    cipher.setAAD(prefix)
    if (decrypt) cipher.setAuthTag(input.subarray(-16))
    const chunk = cipher.update(decrypt ? input.subarray(offset, -16) : input)
    try {
      const tail = cipher.final()
      const bytes = Buffer.concat(
        decrypt ? [chunk, tail] : [prefix, chunk, tail, cipher.getAuthTag()],
      )
      if (bytes.length > limit) throw new Error()
      return bytes
    } finally {
      chunk.fill(0)
    }
  } finally {
    key.fill(0)
  }
}

function entries(data) {
  return [
    { id: 'speech', kind: 'speech', name: '当前语音服务', value: data.speech },
    { id: 'chat', kind: 'chat', name: '当前文字模型', value: data.chat },
    ...data.profiles,
    ...(data.providers || []).map(({ kind, value }) => ({
      id: 'provider/' + kind + '/' + value.protocol,
      kind,
      value,
      name: (kind === 'speech' ? '语音 · ' : '文字 · ') + value.protocol,
    })),
  ].filter(({ value }) => value?.secret && !value.linked)
}

function validateRows(rows, { profile, scope }) {
  if (!Array.isArray(rows) || !rows.length || rows.length > 100) throw new Error()
  const validated = rows.map(({ name, kind, config, credential }) => {
    const value = profile(kind, config)
    const { key } = credential
    if (
      credential.scope !== scope(value) ||
      credential.path !== undefined ||
      typeof key !== 'string' ||
      !key.length ||
      key.length > 4096 ||
      !/^[\x20-\x7e]+$/.test(key) ||
      (value.auth === 'Bearer' && key.includes(' '))
    )
      throw new Error()
    addProfile({ profiles: [] }, { kind, name, confirmed: true }, value)
    return { kind, name, config: value, credential: { scope: scope(value), key } }
  })
  const visible = JSON.stringify(
    validated.map(({ kind, name, config }) => ({ kind, name, config })),
  )
  if (validated.some(({ credential: { key } }) => key.length >= 6 && visible.includes(key)))
    throw new Error()
  return validated
}

async function confirm(files, rows, restore) {
  const hosts = [...new Set(rows.map((r) => new URL(r.config.url).origin))]
  const { response } = await files.dialog.showMessageBox(files.window(), {
    type: 'warning',
    defaultId: 0,
    cancelId: 0,
    buttons: ['取消', restore ? '添加到常用配置' : '保存加密文件'],
    message: (restore ? '导入' : '导出') + rows.length + ' 份含密钥的服务配置？',
    detail:
      (restore
        ? '请核对来源与服务地址。只添加配置，不启用、不覆盖，使用前请复核模板。'
        : '仅交给可信设备。请将密码和文件分开保管。') +
      '\n\n' +
      hosts.join('\n'),
  })
  return response === 1
}

async function readArchive(file) {
  if (extname(file).toLowerCase() !== '.tmvault' || !(await lstat(file)).isFile()) throw new Error()
  const handle = await open(file, 'r')
  try {
    const info = await handle.stat()
    if (!info.isFile() || !info.size || info.size > limit) throw new Error()
    const bytes = Buffer.alloc(info.size)
    // Never allocate beyond the stat limit if the file changes
    let offset = 0
    while (offset < bytes.length) {
      const { bytesRead } = await handle.read(bytes, offset, bytes.length - offset, offset)
      if (!bytesRead) throw new Error()
      offset += bytesRead
    }
    return bytes
  } finally {
    await handle.close()
  }
}
async function saveArchive(file, bytes) {
  if (extname(file).toLowerCase() !== '.tmvault') throw new Error()
  const folder = await realpath(dirname(file))
  const path = relative(await realpath(join(__dirname, '..', '..')), folder)
  if (!isAbsolute(path) && path !== '..' && !path.startsWith('..' + sep)) throw new Error()
  await writeFile(file, bytes, { flag: 'wx', mode: 0o600 })
}
function checkRevision(data, p) {
  if (data.revision !== p.revision) throw new Error()
}
async function send(service, data, p, validation, storage) {
  const ids = p.ids
  if (!Array.isArray(ids) || !ids.length || ids.length > 100) throw new Error()
  const selected = entries(data).filter(({ id }) => ids.includes(id))
  if (selected.length !== ids.length) throw new Error()
  const rows = validateRows(
    selected.map(({ kind, name, value }) => {
      const credential = JSON.parse(
        service.storage.decryptString(Buffer.from(value.secret, 'base64')),
      )
      return { kind, name, config: value, credential }
    }),
    validation,
  )
  if (!(await confirm(service.files, rows, false))) return null
  const { canceled, filePath } = await service.files.dialog.showSaveDialog(service.files.window(), {
    title: '导出加密服务配置',
    defaultPath: '听墨服务.tmvault',
    filters,
  })
  if (canceled || !filePath) return null
  const plain = Buffer.from(JSON.stringify(rows))
  try {
    const payload = await protect(p.passphrase, plain, false)
    checkRevision(await service.transaction(), p)
    await storage.saveArchive(filePath, payload)
  } finally {
    plain.fill(0)
  }
  return { count: rows.length }
}

async function receive(service, p, validation, storage) {
  const { canceled, filePaths } = await service.files.dialog.showOpenDialog(
    service.files.window(),
    {
      title: '导入加密服务配置',
      filters,
      properties: ['openFile'],
    },
  )
  if (canceled || !filePaths?.length) return null
  const plain = await protect(p.passphrase, await storage.readArchive(filePaths[0]), true)
  let rows
  try {
    rows = validateRows(JSON.parse(plain.toString('utf8')), validation)
  } finally {
    plain.fill(0)
  }
  if (!(await confirm(service.files, rows, true))) return null
  await service.transaction((d) => {
    checkRevision(d, p)
    for (const { kind, name, config, credential } of rows) {
      let unique = name,
        i = 1
      while (d.profiles.some((r) => r.kind === kind && r.name === unique))
        unique = name.slice(0, 34) + ' (' + ++i + ')'
      const value = { ...config, secret: service.seal(config, { key: credential.key }) }
      addProfile(d, { name: unique, kind, confirmed: true }, value)
    }
    d.revision++
  })
  return { count: rows.length }
}

async function transfer(service, p, validation, storage = { readArchive, saveArchive }) {
  if (
    !service.canProtect() ||
    p.confirmed !== true ||
    !Number.isInteger(p.revision) ||
    typeof p.passphrase !== 'string' ||
    p.passphrase.trim().length < 12 ||
    p.passphrase.length > 256
  )
    throw new Error('需启用系统凭据保护，确认范围并填写 12 至 256 位密码。')
  if (busy.has(service)) throw new Error('已有服务配置迁移正在进行。')
  busy.add(service)
  try {
    const data = await service.transaction()
    checkRevision(data, p)
    if (p.op === 'vaultExport') return await send(service, data, p, validation, storage)
    if (p.op === 'vaultImport') return await receive(service, p, validation, storage)
    throw new Error()
  } catch {
    throw new Error(
      p.op === 'vaultExport'
        ? '导出未完成。请确认服务、可用凭据和配置数量，另选项目外的新文件名。'
        : '导入未完成。请核对密码、备份完整性和常用配置剩余容量。',
    )
  } finally {
    busy.delete(service)
  }
}
module.exports = { transfer, readArchive, saveArchive }
