import { panel, textButton } from './dialog.mjs'

export function chapterOrder(raw, chapters) {
  const allowed = new Set(chapters)
  const values = Array.isArray(raw) ? raw : []
  return [...new Set(values.filter((n) => Number.isSafeInteger(n) && n > 0 && allowed.has(n)))]
}

// An absent current chapter means ordinary catalogue order. A queue boundary is
// different: stop there even if another volume or an unrecorded chapter follows.
export function queueTarget(order, current, delta, ready) {
  const at = order.indexOf(current)
  if (at < 0) return undefined
  const available = new Set(ready)
  const direction = delta < 0 ? -1 : 1
  for (let i = at + direction; i >= 0 && i < order.length; i += direction) {
    if (available.has(order[i])) return order[i]
  }
  return null
}

export function moveChapter(order, from, to) {
  const next = order.slice()
  if (from < 0 || from >= order.length || to < 0 || to >= order.length) return next
  next.splice(to, 0, ...next.splice(from, 1))
  return next
}

export function listenQueue({ call, book, play, changed, guard, notify }) {
  let saved, loading
  let writes = Promise.resolve()
  async function load() {
    if (saved) return
    loading ??= call('workState', { name: 'listenQueue' })
      .then((state) => {
        if (state.version != null && state.version !== 1)
          throw new Error('请使用新版听墨管理播放队列。')
        saved = state.books || {}
        changed()
      })
      .finally(() => {
        loading = null
      })
    await loading
  }
  function update(edit) {
    const task = writes.then(async () => {
      await load()
      const books = { ...saved }
      if (edit(books) === false) return
      await call('workState', { name: 'listenQueue', data: { version: 1, books } })
      saved = books
      changed()
    })
    writes = task.catch(() => {})
    return task
  }
  function forgetBooks(ids) {
    return update((books) => {
      let removed = false
      for (const id of ids) {
        if (!Number.isSafeInteger(id) || id < 1 || !Object.hasOwn(books, id)) continue
        delete books[id]
        removed = true
      }
      return removed
    })
  }
  const order = (data) => {
    const entries = saved?.[data?.book.id]
    return Array.isArray(entries) ? entries : []
  }
  const ready = async (data) => {
    const state = await call('readyChapters', { book: data.book.id })
    const list = chapterOrder(
      state.chapters,
      data.chapters.map((ch) => ch.number),
    )
    return list.sort((a, b) => a - b)
  }
  // A book can be cleared after its queue was saved. Missing recordings should
  // not trap a manual visit in a stale queue or prevent local temporary reading.
  const active = (data) => order(data).includes(data?.chapter) && data.cues.every((c) => c.current)
  async function target(data, delta) {
    await load()
    if (!active(data)) return undefined
    return queueTarget(order(data), data.chapter, delta, await ready(data))
  }
  async function open() {
    const data = book()
    if (!data) return
    return openFor(data, play, () => book()?.book.id === data.book.id)
  }
  // Book details can edit the same queue without opening a reading session or
  // replacing another book's running audio. Both entry points share one writer.
  async function openFor(data, startChapter, validContext) {
    const [available] = await Promise.all([ready(data), load()])
    if (!validContext()) return
    let draft = chapterOrder(order(data), available)
    const initial = order(data)
    const id = data.book.id
    const view = panel(
      '播放队列',
      `
      <p class="playlistGuide"></p>
      <div class="playlistHead"><strong class="playlistCount"></strong><button type="button" class="playlistClear">清空队列</button></div>
      <div class="playlistItems"></div>
      <div class="playlistHead"><strong>已完成录音</strong><button type="button" class="playlistAll">按目录加入全部</button></div>
      <input type="search" class="playlistSearch" aria-label="查找已完成录音的章节" placeholder="查找章名或序号"/>
      <div class="playlistChoices"></div>
      <p class="muted">只收录本书已有完整录音的章节。点队列中的章名保存并播放。开启连播后，队尾自动停止。清空后恢复目录顺序。</p>`,
      '保存队列',
    )
    view.el.classList.add('listeningQueue')
    const get = view.get
    get('.playlistGuide').textContent = data.book.title
    const title = (n) => n + ' · ' + data.chapters[n - 1].title
    const search = get('.playlistSearch')
    let first = 0,
      other = 0
    const pageSize = 50
    async function save(start) {
      if (!validContext()) throw new Error('书籍已经切换，请重新打开队列。')
      const latest = await ready(data)
      const valid = chapterOrder(draft, latest)
      if (valid.length !== draft.length) throw new Error('部分章节录音已变化，请重新打开队列。')
      await update((books) => {
        if (!validContext()) throw new Error('书籍已经切换，请重新打开队列。')
        if (initial.length !== order(data).length || initial.some((n, i) => n !== order(data)[i]))
          throw new Error('播放队列已变化，请重新打开核对。')
        if (draft.length) books[id] = draft.slice()
        else delete books[id]
      })
      if (start != null) {
        view.close()
        if (validContext()) await startChapter(start)
      } else notify(draft.length ? '播放队列已保存' : '已恢复目录顺序')
    }
    function action(label, run, description, disabled = false) {
      const button = textButton(label, run)
      button.title = description
      button.setAttribute('aria-label', description)
      button.disabled = disabled
      return button
    }
    function orderedRow(n, i) {
      const line = document.createElement('div')
      const name = title(n)
      const start = textButton(
        name,
        guard(async () => {
          view.busy(true)
          try {
            await save(n)
          } catch (error) {
            if (view.el.open) view.error(error.message)
            else throw error
          } finally {
            view.busy(false)
          }
        }),
      )
      start.title = '保存并播放 ' + name
      start.className = 'playQueueItem'
      if (n === data.chapter) start.setAttribute('aria-current', 'true')
      const move = (to) => {
        draft = moveChapter(draft, i, to)
        first = Math.floor(to / pageSize) * pageSize
        render()
        get('.playlistItems').children[to - first]?.querySelector('button')?.focus()
      }
      line.append(
        start,
        action('↑', () => move(i - 1), '上移 ' + name, i === 0),
        action('↓', () => move(i + 1), '下移 ' + name, i === draft.length - 1),
        action(
          '×',
          () => {
            draft = draft.filter((v) => v !== n)
            render()
          },
          '移出队列 ' + name,
        ),
      )
      return line
    }
    function list(selector, items, offset, row, empty, go) {
      const root = get(selector)
      root.replaceChildren()
      if (!items.length) root.textContent = empty
      const end = Math.min(items.length, offset + pageSize)
      for (let i = offset; i < end; i++) root.append(row(items[i], i))
      if (items.length > pageSize) {
        const pages = document.createElement('div')
        pages.className = 'playlistPages'
        const show = (index) => {
          go(index)
          root.scrollTop = 0
        }
        pages.append(
          action('上一页', () => show(offset - pageSize), '上一页', !offset),
          offset + 1 + '–' + end + ' / ' + items.length,
          action('下一页', () => show(end), '下一页', end === items.length),
        )
        root.append(pages)
      }
    }
    function render() {
      const added = new Set(draft)
      const keyword = search.value.trim().toLowerCase()
      const choices = available.filter(
        (n) => !added.has(n) && (!keyword || title(n).toLowerCase().includes(keyword)),
      )
      if (first >= draft.length) first = Math.max(0, first - pageSize)
      if (other >= choices.length) other = 0
      get('.playlistCount').textContent = '播放顺序 · ' + draft.length + ' 章'
      get('.playlistClear').disabled = !draft.length
      get('.playlistAll').disabled = !available.length
      search.hidden = !available.length
      list('.playlistItems', draft, first, orderedRow, '目前按目录顺序播放。', (n) => {
        first = n
        render()
      })
      list(
        '.playlistChoices',
        choices,
        other,
        (n) =>
          textButton('＋ ' + title(n), () => {
            draft.push(n)
            render()
          }),
        !available.length
          ? '尚无完整录音，可先在有声书制作中合成。'
          : keyword
            ? '没有更多匹配的章节。'
            : '已全部加入。',
        (n) => {
          other = n
          render()
        },
      )
    }
    get('.playlistClear').onclick = () => {
      draft = []
      first = 0
      render()
    }
    get('.playlistAll').onclick = () => {
      draft = available.slice()
      first = 0
      render()
    }
    search.oninput = () => {
      other = 0
      render()
    }
    search.onkeydown = (event) => {
      if (event.key === 'Enter') event.preventDefault()
    }
    view.submit(() => save())
    render()
  }
  function forgetChapters(id, chapters) {
    const selected = new Set(chapters)
    return update((books) => {
      if (!books[id]?.some((n) => selected.has(n))) return false
      books[id] = books[id].filter((n) => !selected.has(n))
      if (!books[id].length) delete books[id]
    })
  }
  return { load, order, active, target, open, openFor, forgetBooks, forgetChapters }
}
