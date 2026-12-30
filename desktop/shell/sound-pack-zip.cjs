'use strict'

const { createHash } = require('node:crypto')
const { open } = require('node:fs/promises')
const { promisify } = require('node:util')
const { crc32, inflateRaw } = require('node:zlib')
const { check } = require('./sound-pack-catalog.cjs')

const inflate = promisify(inflateRaw)

// Only flat release archives are valid. Never extract using a ZIP-provided
// path. Stored nested ZIPs are read in-place, one bounded MP3 at a time.
async function inspect(file, base, size) {
  async function read(offset, length) {
    check(offset >= 0 && length >= 0 && offset + length <= size)
    const data = Buffer.alloc(length)
    for (let at = 0; at < length;) {
      const { bytesRead } = await file.read(data, at, length - at, base + offset + at)
      check(bytesRead > 0)
      at += bytesRead
    }
    return data
  }
  // No comments, split archives or ZIP64 are used by any supported release.
  const end = await read(size - 22, 22)
  check(end.readUInt32LE(0) === 0x06054b50 && !end.readUInt32LE(4) && !end.readUInt16LE(20))
  const count = end.readUInt16LE(10)
  const start = end.readUInt32LE(16)
  const length = end.readUInt32LE(12)
  check(count > 0 && count <= 2402 && count === end.readUInt16LE(8))
  check(start + length === size - 22 && length <= 1024 * 1024)
  const central = await read(start, length)
  const entries = new Map()
  let at = 0,
    previousEnd = 0
  for (let i = 0; i < count; i++) {
    const header = central.subarray(at, at + 46)
    check(header.length === 46 && header.readUInt32LE(0) === 0x02014b50)
    const flags = header.readUInt16LE(8)
    const method = header.readUInt16LE(10)
    const crc = header.readUInt32LE(16)
    const compressed = header.readUInt32LE(20)
    const bytes = header.readUInt32LE(24)
    const nameSize = header.readUInt16LE(28)
    const local = header.readUInt32LE(42)
    const mode = header.readUInt32LE(38) >>> 28
    check((flags & ~0x080e) === 0 && (method === 0 || method === 8))
    check(!header.readUInt16LE(34) && (!mode || mode === 8) && nameSize > 0 && nameSize <= 100)
    const name = central.toString('latin1', at + 46, at + 46 + nameSize)
    check(/^[a-zA-Z0-9_-]+\.(?:md|tsv|mp3|zip)$/.test(name) && !entries.has(name))
    at += 46 + nameSize + header.readUInt16LE(30) + header.readUInt16LE(32)
    check(local >= previousEnd && local + 30 + nameSize <= start)
    const head = await read(local, 30 + nameSize)
    check(
      head.readUInt32LE(0) === 0x04034b50 &&
        head.readUInt16LE(6) === flags &&
        head.readUInt16LE(8) === method &&
        head.readUInt16LE(26) === nameSize &&
        head.toString('latin1', 30) === name,
    )
    if (!(flags & 8))
      check(
        head.readUInt32LE(14) === crc &&
          head.readUInt32LE(18) === compressed &&
          head.readUInt32LE(22) === bytes,
      )
    const offset = local + 30 + nameSize + head.readUInt16LE(28)
    previousEnd = offset + compressed
    check(previousEnd <= start && (method !== 0 || bytes === compressed))
    entries.set(name, {
      name,
      bytes,
      async read(limit) {
        check(bytes > 0 && bytes <= limit && compressed <= limit + 16384)
        const payload = await read(offset, compressed)
        const data = method === 8 ? await inflate(payload, { maxOutputLength: bytes }) : payload
        check(data.length === bytes && crc32(data) === crc)
        return data
      },
      nested(limit) {
        // The complete outer file has already been authenticated by SHA-256.
        check(method === 0 && bytes > 0 && bytes <= limit)
        return inspect(file, base + offset, bytes)
      },
    })
  }
  check(at === length)
  return entries
}

async function withArchive(path, limit, use) {
  const file = await open(path, 'r')
  try {
    const stat = await file.stat()
    check(stat.isFile() && stat.size > 0 && stat.size <= limit)
    const hash = createHash('sha256')
    for await (const chunk of file.createReadStream({
      autoClose: false,
      start: 0,
      end: stat.size - 1,
    }))
      hash.update(chunk)
    return await use(hash.digest('hex'), stat.size, () => inspect(file, 0, stat.size))
  } finally {
    await file.close()
  }
}

module.exports = { withArchive }
