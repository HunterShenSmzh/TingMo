'use strict'

const { open } = require('node:fs/promises')
const { isAbsolute, extname } = require('node:path')

const names = {
  moss: /^moss(?:[- _.:0-9]|tts|api|key|语音)*$/i,
  mimo: /^mimo$/i,
  'mimo-chat': /^mimo$/i,
  deepseek: /^deepseek$/i,
  fish: /^fish$/i,
}

// The file is chosen in the main process. Expose neither its path, unrelated
// entries, nor any underlying filesystem/JSON diagnostics over the bridge.
async function readLinkedKey(path, protocol) {
  if (!Object.hasOwn(names, protocol)) throw new Error('仅内置服务可以关联密钥文件。')
  let entries
  try {
    if (!isAbsolute(path) || path.length > 4096 || extname(path).toLowerCase() !== '.json')
      throw new Error()
    const file = await open(path, 'r')
    try {
      const info = await file.stat()
      if (!info.isFile() || !info.size || info.size > 1024 * 1024) throw new Error()
      const bytes = Buffer.alloc(info.size)
      let offset = 0
      while (offset < info.size) {
        const { bytesRead } = await file.read(bytes, offset, info.size - offset, offset)
        if (!bytesRead) throw new Error()
        offset += bytesRead
      }
      if ((await file.stat()).size !== info.size) throw new Error()
      entries = JSON.parse(bytes.toString('utf8').replace(/^\uFEFF/, '')).skey_list
      if (!Array.isArray(entries) || entries.length > 10000) throw new Error()
    } finally {
      await file.close()
    }
  } catch {
    throw new Error(
      '无法读取关联的密钥文件，请选择包含 skey_list 的本地 JSON 文件（不超过 1 MiB）。',
    )
  }
  const matches = entries.filter(
    (entry) =>
      typeof entry?.name === 'string' &&
      entry.name.length <= 128 &&
      names[protocol].test(entry.name.trim()),
  )
  if (matches.length !== 1) throw new Error('密钥文件中没有唯一匹配的服务，请检查名称和重复项。')
  const key = matches[0].skey
  if (typeof key !== 'string' || !/^[\x21-\x7e]{1,4096}$/.test(key))
    throw new Error('对应服务的密钥格式有误。')
  return key
}
module.exports = { readLinkedKey }
