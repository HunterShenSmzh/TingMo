import { panel } from './dialog.mjs'
import { parseRules } from './cast-library.mjs'

export const needsOutline = (lines) =>
  lines.length > 108 || lines.reduce((n, c) => n + c.text.length, 0) > 8500
export async function outlinePlan(lines, revision, call, context) {
  if (!context || !needsOutline(lines)) return null
  return call('planOutline', { cues: lines, revision, context })
}
export async function outlineChapter({ lines, plan, context, invoke }) {
  if (!plan) return context
  let summary = '',
    start = 0
  for (const size of plan.sizes) {
    const result = await invoke('outline', lines.slice(start, start + size), {
      ...context,
      summary,
    })
    if (!result) return null
    summary = result.summary
    start += size
  }
  return { ...context, summary }
}
export const excerpt = (rows) =>
  rows
    .filter((c) => (c.analysisText ?? c.text)?.trim())
    .slice(-8)
    .map(({ role, text, analysisText, speech }) => ({
      role,
      text: (analysisText ?? text).slice(0, 200),
      speech: speech?.slice(0, 200) || '',
    }))
// Learn a smaller page size for this chapter only. Every attempt uses the
// usual reservation and stop checks. Never retry a refusal or transport error.
export async function markBatch({ lines, start, size, context, invoke, notify, page = {} }) {
  const ask = (count) => {
    const end = start + count
    const following = lines.slice(end, end + 4).map((c) => c.text.slice(0, 200))
    const frame = following.length && context ? { ...context, following } : context
    return invoke('analyze', lines.slice(start, end), frame)
  }
  let count = Math.min(size, page.limit ?? size)
  for (let retries = 0; ; retries++) {
    try {
      return await ask(count)
    } catch (error) {
      const truncated = error.message === '台本无法解析，标注在中途截断。'
      if (!truncated && error.message !== '语言模型返回空标注。') throw error
      if ((truncated && count === 1) || (retries && (!truncated || count <= 8 || retries >= 3)))
        throw error
      count = Math.max(1, Math.floor(count / 2))
      if (truncated) page.limit = count
      notify?.((truncated ? '标注被截断' : '模型返回空标注') + '，正在重新标记 ' + count + ' 句…')
    }
  }
}

export function suspicious(lines) {
  const found = new Map()
  let previous
  for (const item of lines) {
    if (item.role === '旁白') continue
    const name = item.role
    if (name !== '对白') {
      if (previous?.role === name && /[?？][”」』" ]*$/.test(previous.text)) {
        found.set(previous.id, '问与答是否来自同一人？')
        found.set(item.id, '问与答是否来自同一人？')
      }
      const text = item.text.replace(/^[“「『"'\s]+/u, '')
      if (
        name.length >= 2 &&
        text.startsWith(name) &&
        /^[！？，、,?!：:\s]/.test(text.slice(name.length))
      )
        found.set(item.id, '说话人似乎在喊自己的名字')
    }
    previous = item
  }
  return found
}

export async function recheck({ lines, results, context, run }) {
  const byId = new Map(results.map((r) => [r.id, r]))
  const merged = lines.map((line) => ({ ...line, ...byId.get(line.id) }))
  const flagged = suspicious(merged)
  if (!flagged.size) return results
  const selected = merged
    .filter((c) => flagged.has(c.id))
    .slice(0, 12)
    .map(({ id, text, role }) => ({ id, text, role }))
  const updates = await run(selected, { ...context, recheck: true })
  if (!updates) return null
  for (const row of updates) byId.set(row.id, { ...byId.get(row.id), ...row })
  return Array.from(byId.values())
}

export function priorEvents(book, volumes, settings) {
  if (!book.series) return []
  const group = volumes
    .filter((b) => b.series === book.series && !b.hidden)
    .sort((a, b) => a.volume - b.volume || a.id - b.id)
  const at = group.findIndex((b) => b.id === book.id)
  if (at < 1) return []
  return group.slice(Math.max(0, at - 2), at).flatMap((b) =>
    (settings[b.id]?.scenes || [])
      .filter((row) => row.chapter <= b.count && typeof row.event === 'string')
      .sort((a, b) => a.chapter - b.chapter)
      .slice(-2)
      .map((row) => row.event.slice(0, 120).toWellFormed()),
  )
}

export function relevantActors(actors, lines, context) {
  const primary = lines.map((c) => c.analysisText ?? c.text).join('\n')
  const earlier = [
    context.previous,
    ...(context.events || []),
    ...context.history.map((c) => c.text),
  ].join('\n')
  return actors
    .map((a) => {
      const names = [a.role, ...(a.aliases || [])].filter(Boolean)
      const weight =
        Number(names.some((n) => primary.includes(n))) * 4 +
        Number(names.some((n) => earlier.includes(n))) * 2 +
        Number(!!a.identity && primary.includes(a.identity))
      return { a, weight }
    })
    .sort((a, b) => b.weight - a.weight)
    .slice(0, 32)
    .map(({ a: { role, aliases, identity, manner, relation } }) => ({
      role,
      aliases,
      identity,
      manner,
      relation,
    }))
}

export function scriptContext({ call, casting, prefs, book, notify, sound }) {
  const name = 'language'
  let books = {}
  const recent = new Map()
  let saving = Promise.resolve()
  function commit(change) {
    const work = saving.then(async () => {
      const next = change({ ...books })
      await call('workState', { name, data: { books: next } })
      books = next
    })
    saving = work.catch(() => {})
    return work
  }
  async function load() {
    await saving
    const saved = await call('workState', { name })
    recent.clear()
    books = saved.books || {}
  }
  function get(data) {
    const setting = books[data.book.id] || {}
    const actors = casting.profileList(data.book)
    const previous = recent.get(data.book.id)
    return {
      protect: !prefs.unquoted,
      captureEvent: !!data.book.series,
      autoReview: prefs.directorReview === true,
      directions: true,
      pronunciation: prefs.pronunciation !== false,
      rhythm: prefs.rhythm !== false,
      actors: actors.slice(0, 32).map(({ role, aliases, identity, manner, relation }) => ({
        role,
        aliases,
        identity,
        manner,
        relation,
      })),
      terms: setting.terms || [],
      director: setting.director || '',
      previous: previous?.chapter === data.chapter - 1 ? previous.summary : '',
      history: previous?.chapter === data.chapter - 1 ? previous.history : [],
    }
  }
  function remember(data, summary = '') {
    recent.set(data.book.id, {
      chapter: data.chapter,
      summary,
      history: excerpt(data.cues.filter((c) => c.text.trim())),
    })
  }
  async function prepare(data) {
    if (data.chapter > 1 && recent.get(data.book.id)?.chapter !== data.chapter - 1) {
      const previous = await call('open', {
        book: data.book.id,
        chapter: data.chapter - 1,
        mode: 'peek',
        readOnly: true,
        compact: true,
      })
      remember(previous)
    }
    const context = get(data)
    if (data.book.series) {
      const { books: volumes } = await call('library')
      context.events = priorEvents(data.book, volumes, books)
    }
    if (!context.previous)
      context.previous =
        books[data.book.id]?.scenes?.find((s) => s.chapter === data.chapter - 1)?.event || ''
    context.actors = relevantActors(casting.profileList(data.book), data.cues, context)
    if (sound) {
      const hints = await sound.hints(data).catch(() => null)
      if (hints) context.soundHints = hints
    }
    return context
  }
  async function complete(data, summary) {
    if (data.soundMarks?.length) await sound?.marks(data, data.soundMarks)
    if (!summary || !data.book.series) return
    const id = data.book.id
    const event = summary.trim().replace(/\s+/gu, ' ').slice(0, 120).toWellFormed()
    if (!event) return
    await commit((next) => {
      const previous = next[id] || {}
      const scenes = [
        ...(previous.scenes || []).filter((s) => s.chapter !== data.chapter),
        { chapter: data.chapter, event },
      ]
        .sort((a, b) => a.chapter - b.chapter)
        .slice(-2)
      next[id] = { ...previous, scenes }
      return next
    })
  }
  function configure() {
    const data = book()
    if (!data) return notify('请先打开一本书。')
    const id = data.book.id
    const p = panel(
      '本书台本与翻译',
      '<p class="muted"></p><label>导演偏好<textarea name="director" rows="4" maxlength="400" placeholder="例如，旁白语气克制，孩子说话活泼"></textarea></label><label>译名和术语<textarea name="terms" rows="6" placeholder="每行一条，原词=译名"></textarea></label><p class="muted">每书最多 100 条。AI 台本会将角色档案、导演偏好、术语及有关前文发给已选模型。台词的手写朗读稿会保留。</p>',
    )
    p.get('p').textContent = data.book.title
    p.get('[name=director]').value = books[id]?.director || ''
    p.get('[name=terms]').value = (books[id]?.terms || [])
      .map((t) => t.from + '=' + t.to)
      .join('\n')
    p.submit(async ({ director, terms }) => {
      const rules = parseRules(terms)
      if (rules.length > 100 || rules.some((r) => r.from.length > 100 || r.to.length > 100))
        throw Error('术语最多 100 条，原词和译名各不超过 100 字。')
      await commit((next) => ({
        ...next,
        [id]: { ...next[id], director: director.trim(), terms: rules },
      }))
      notify('已保存本书的台本设置')
    })
  }
  async function forgetBooks(ids) {
    await commit((next) => {
      for (const id of ids) {
        delete next[id]
        recent.delete(id)
      }
      return next
    })
  }
  function forgetChapters(id, chapters) {
    const selection = new Set(chapters)
    return commit((next) => {
      recent.delete(id)
      if (next[id]?.scenes)
        next[id] = { ...next[id], scenes: next[id].scenes.filter((s) => !selection.has(s.chapter)) }
      return next
    })
  }
  return { load, get, prepare, remember, complete, configure, forgetBooks, forgetChapters }
}
