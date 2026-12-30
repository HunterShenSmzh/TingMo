'use strict'

// The server supplies an opaque pagination token. Normal MOSS catalogues
// already exceed 512 characters. Preserve it exactly through URLSearchParams.
function validMossCursor(value) {
  return (
    typeof value === 'string' &&
    value.length <= 4096 &&
    !!value.trim() &&
    !/[\p{Cc}]/u.test(value) &&
    Buffer.byteLength(value, 'utf8') <= 4096
  )
}

// Only query catalogues on the fixed provider origin. Response links, preview
// URLs and credentials are never part of the returned voice records.
function voiceDirectory({
  protocol,
  personal,
  query = '',
  cursor = '',
  automatic = false,
  language = '',
}) {
  if (
    !['moss', 'fish'].includes(protocol) ||
    typeof query !== 'string' ||
    query.length > 80 ||
    typeof cursor !== 'string' ||
    (protocol === 'moss' ? cursor !== '' && !validMossCursor(cursor) : cursor.length > 512)
  )
    throw new Error('请检查音色搜索条件。')
  const moss = protocol === 'moss'
  const url = moss
    ? new URL('https://api.moss.cn/v1/audio/voices/' + (personal ? 'private' : 'public'))
    : new URL('https://api.fish.audio/model')
  const size = 40
  const page = Number(cursor || '1')
  if (moss) {
    if (!personal) url.searchParams.set('language', 'zh-CN')
    url.searchParams.set('limit', size)
    if (cursor) url.searchParams.set('after', cursor)
    if (query) url.searchParams.set('keyword', query)
  } else {
    if (!Number.isSafeInteger(page) || page < 1 || page > 1000)
      throw new Error('音色检索页码无效。')
    url.searchParams.set('page_size', size)
    url.searchParams.set('page_number', page)
    url.searchParams.set(personal ? 'self' : 'sort_by', personal ? 'true' : 'score')
    if (automatic && ['zh', 'en', 'ja', 'ko', 'fr', 'es', 'de', 'ru'].includes(language))
      url.searchParams.set('language', language)
    if (query) url.searchParams.set('title', query)
  }
  function parse(bytes) {
    try {
      const data = JSON.parse(bytes.toString('utf8'))
      const entries = moss ? data.data : data.items
      if (!Array.isArray(entries)) throw new Error()
      const byId = new Map()
      for (const entry of entries.slice(0, 150)) {
        if (!entry) continue
        const id = moss ? entry.id || entry.voice_id : entry._id
        if (
          typeof id !== 'string' ||
          !id.trim() ||
          id.length > 128 ||
          /[\s,，]|sk-|:\/\//i.test(id)
        )
          continue
        if (moss) {
          const status = entry.status || entry.characteristics?.status
          if (status ? String(status).toUpperCase() !== 'ACTIVE' : personal) continue
        } else if (
          !/^[a-f0-9]{32}$/i.test(id) ||
          entry.type !== 'tts' ||
          entry.state !== 'trained' ||
          entry.dmca_taken_down ||
          (!personal && entry.visibility !== 'public')
        )
          continue
        const title = moss ? entry.name || entry.voice_name : entry.title
        const name =
          typeof title === 'string'
            ? title
                .replace(/[\u0000-\u001f]/g, '')
                .trim()
                .slice(0, 80)
            : ''
        if (!moss && !personal && automatic) {
          const tags = (Array.isArray(entry.tags) ? entry.tags : [])
            .filter(
              (s) => typeof s === 'string' && s.length <= 32 && !/[\p{Cc}]|:\/\/|sk-/iu.test(s),
            )
            .slice(0, 8)
            .map((s) => s.toLowerCase())
          const gender = tags.find((s) => ['male', 'female'].includes(s)) || 'neutral'
          const age = tags.includes('child')
            ? 'child'
            : tags.includes('young')
              ? 'adult'
              : tags.includes('old')
                ? 'elder'
                : tags.includes('middle-aged')
                  ? 'middle'
                  : 'unknown'
          byId.set(id.toLowerCase(), {
            id: id.toLowerCase(),
            name: name || id,
            gender,
            age,
            tags: tags.join(' '),
          })
        } else byId.set(id, { id, name: name || id })
      }
      const more = data.has_more ?? (!moss && entries.length === size)
      const next = more ? (moss ? data.next_cursor : String(page + 1)) : ''
      if (more && (next === cursor || (moss ? !validMossCursor(next) : !next || next.length > 512)))
        throw new Error()
      return { voices: [...byId.values()], next }
    } catch {
      throw new Error('音色列表无效，请检查服务配置。')
    }
  }
  return { url: url.href, parse }
}
module.exports = { voiceDirectory, validMossCursor }
