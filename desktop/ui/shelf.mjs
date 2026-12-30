import { colors, icon } from './art.mjs'
import { artwork, drawJacket, jacket } from './visuals.mjs'
import { themes, styleOf } from './palette.mjs'
import { artDialog } from './art-dialog.mjs'
import { manageBooks, visibleBooks } from './collection.mjs'
import { selectRange, selectVisible, shelfColumns } from './shelf-actions.mjs'
import { textButton } from './dialog.mjs'
import { foldShelf, latestVolume } from './shelf-order.mjs'
import { seriesManager } from './shelf-series.mjs'
import { openOverview } from './shelf-overview.mjs'
import { shelfDrag } from './shelf-drag.mjs'
import { removePanel } from './shelf-originals.mjs'
import { groupManager, groupNames } from './shelf-groups.mjs'
import { rulePanel } from './reader-rules.mjs'
const q = (s) => document.querySelector(s)
const samples = themes.map(({ title, chapter }, index) => ({ title, chapter, index }))

export function shelf({
  prefs,
  guard,
  open,
  setPref,
  notify,
  changed,
  canUpdateBook,
  canRemove,
  removed,
  openCast,
  openListening,
  openStorage,
  openExport,
  openQueue,
  openAt,
  editSeries,
  refresh: refreshEdition,
}) {
  let books = [],
    groups,
    active,
    showSamples = false,
    featured,
    previewTimer,
    highlighted
  const cards = new Map()
  const folders = new Map()
  const picked = new Set()
  let multi = false,
    anchor = null,
    items = [],
    slots = [],
    order,
    loadingOrder,
    savingOrder = false
  const search = q('.librarySearch input'),
    group = q('.bookGroup'),
    sort = q('.bookSort')
  const covers = new WeakMap()
  const filters = q('.shelfFilters')
  const fullShelf = () => !group.value && !search.value.trim() && !showSamples && !!books.length
  sort.add(new Option('加入时间', 'added'))
  sort.add(new Option('按作者', 'author'))
  const metricOptions = [new Option('按字数', 'length'), new Option('已缓存章数', 'ready')]
  for (const option of metricOptions) sort.add(option)
  sort.add(new Option('手动排序', 'manual'))
  sort.title = '全部书籍 · 拖放封面或按 Alt + ← / → 自定义顺序'
  const reverse = textButton(
    '↕',
    guard(async () => {
      await setPref('shelfReverse', !prefs.shelfReverse)
      paint()
    }),
  )
  reverse.className = 'reverseShelf'
  reverse.setAttribute('aria-label', '反向排序')
  reverse.title = '反向排序 · 保持置顶优先'
  const fold = textButton(
    '系列文件夹',
    guard(async () => {
      await setPref('seriesFolders', !prefs.seriesFolders)
      paint()
    }),
  )
  fold.title = '收起或展开系列 · 搜索或筛选时分别显示各卷'
  fold.className = 'seriesFolders'
  const seriesButton = textButton(
    '系列管理',
    guard(() => series.showManager()),
  )
  seriesButton.className = 'seriesManage'
  const groupButton = textButton('分组管理', () => {
    groupManager(groups, books, async ({ groupAction, name, to }) => {
      const selected = group.value === 'g:' + name
      await reload()
      if (selected && groupAction === 'rename') {
        group.value = 'g:' + to.trim()
        paint()
      }
      notify('分组已更新')
    })
  })
  groupButton.className = 'manageShelfGroups'
  group.after(groupButton)
  const columns = document.createElement('select')
  columns.className = 'shelfColumns'
  columns.setAttribute('aria-label', '书架封面列数')
  columns.title = '封面列数 · 窄窗口自动减少列数'
  columns.add(new Option('自适应列数', 'auto'))
  for (let n = 2; n <= 10; n++) columns.add(new Option(n + ' 列', String(n)))
  sort.after(reverse, columns, fold, seriesButton)
  const densityLabel = document.createElement('label')
  const density = columns.cloneNode(true)
  density.className = ''
  density.dataset.pref = 'shelfColumns'
  densityLabel.append('书架封面列数', density)
  const globalRules = textButton(
    '全局净化规则',
    guard(() => rulePanel({ id: 0 }, { notify, canUpdateBook, refresh: reload })),
  )
  globalRules.className = 'globalRules'
  q('[data-pref=layout]').closest('label').after(densityLabel, globalRules)
  function densityStyle() {
    columns.value = shelfColumns(prefs.shelfColumns)
    q('.covers').classList.toggle('fixedColumns', columns.value !== 'auto')
    q('.covers').classList.toggle('largeJackets', Number(columns.value) <= 3)
    q('.covers').style.setProperty('--columns', columns.value === 'auto' ? '6' : columns.value)
    columns.hidden = multi || prefs.layout === 'list'
  }
  columns.onchange = guard(async () => {
    await setPref('shelfColumns', columns.value)
    densityStyle()
  })
  const tools = document.createElement('div')
  tools.className = 'lineup shelfTools'
  tools.setAttribute('role', 'group')
  tools.setAttribute('aria-label', '批量整理书架')
  tools.innerHTML =
    '<button data-batch="group">分组</button><button data-batch="series">合为系列</button><button data-batch="pinned">置顶</button><button data-batch="hidden">隐藏</button>'
  if (canRemove && removed) {
    const button = textButton('移出书架')
    button.dataset.batch = 'remove'
    tools.append(button)
  }
  if (openStorage) {
    const button = textButton('缓存管理')
    button.dataset.batch = 'storage'
    tools.querySelector('[data-batch=remove]')?.before(button)
    if (!button.parentElement) tools.append(button)
  }
  filters.append(tools)
  for (const button of tools.children)
    button.onclick = () => manage(selected(), button.dataset.batch)
  q('.bookCount').setAttribute('aria-live', 'polite')
  q('.multiBooks').title = '多选 · Ctrl 点击切换，Shift 点击连选，Esc 结束'
  q('.selectBooks').title = '选择当前筛选结果 · Ctrl+A'
  const selected = () => items.filter((b) => picked.has(b.id))
  function updateFolders() {
    for (const [card, members] of folders) {
      const count = members.filter((b) => picked.has(b.id)).length
      if (multi)
        card.setAttribute(
          'aria-pressed',
          count === members.length ? 'true' : count ? 'mixed' : 'false',
        )
      else card.removeAttribute('aria-pressed')
      card.querySelector('.folderMark').textContent = multi
        ? count + ' / ' + members.length
        : members.length + ' 卷'
    }
  }
  function pickFolder(slot, e) {
    if (e.ctrlKey || e.metaKey || e.shiftKey || (multi && e.target.closest('.folderMark'))) {
      multi = true
      anchor = null
      selectVisible(picked, slot.members)
      updateSelection(true)
      return
    }
    series.showFolder(
      slot.name,
      multi
        ? {
            ids: picked,
            update: () => {
              anchor = null
              updateSelection(true)
            },
          }
        : null,
    )
  }
  function updateSelection(allCards = false) {
    filters.classList.toggle('selecting', multi)
    tools.hidden = q('.selectBooks').hidden = q('.organizeBooks').hidden = !multi
    columns.hidden = multi || prefs.layout === 'list'
    q('.multiBooks').textContent = multi ? '完成' : '多选'
    q('.multiBooks').setAttribute('aria-pressed', String(multi))
    q('.bookCount').textContent = multi
      ? '已选 ' + picked.size + ' / ' + items.length + ' 本'
      : items.length + ' 本'
    q('.selectBooks').disabled = !items.length
    q('.selectBooks').textContent =
      picked.size && picked.size === items.length ? '取消全选' : '全选'
    q('.organizeBooks').disabled = !picked.size
    for (const button of tools.children) button.disabled = !picked.size
    tools.querySelector('[data-batch=pinned]').textContent =
      picked.size && selected().every((b) => b.pinned) ? '取消置顶' : '置顶'
    tools.querySelector('[data-batch=hidden]').textContent =
      group.value === 'hidden' ? '恢复' : '隐藏'
    if (allCards)
      for (const [book, card] of cards) {
        if (folders.has(card)) continue
        if (multi) card.setAttribute('aria-pressed', String(picked.has(book.id)))
        else card.removeAttribute('aria-pressed')
      }
    if (allCards) updateFolders()
  }
  function exitSelection() {
    multi = false
    anchor = null
    picked.clear()
    updateSelection(true)
  }
  function pickBook(book, e = {}) {
    if (!book.id || (!multi && !e.ctrlKey && !e.metaKey && !e.shiftKey)) return open(book)
    const wasMulti = multi
    multi = true
    const range = e.shiftKey && selectRange(picked, items, anchor, book.id)
    if (!range) {
      if (!picked.delete(book.id)) picked.add(book.id)
      anchor = book.id
      cards.get(book).setAttribute('aria-pressed', String(picked.has(book.id)))
    }
    updateSelection(!wasMulti || range)
  }
  themes.forEach((t, i) => q('[data-pref=backdrop]').add(new Option('固定 · ' + t.scene, i)))
  const leave = () => clearTimeout(previewTimer)
  const overview = textButton(
    '',
    guard(async () => {
      const book = featured
      if (!book?.id) return
      overview.disabled = true
      try {
        const summary = await window.tingmo.call('bookOverview', { book: book.id })
        if (q('.home').hidden || !books.includes(book) || document.querySelector('dialog[open]'))
          return
        openOverview(book, summary, { guard, openAt, openExport, openQueue })
      } finally {
        overview.disabled = false
      }
    }),
  )
  overview.className = 'glass quickOverview'
  overview.innerHTML = icon('list', 17) + '<span>目录</span>'
  overview.title = '章节目录、读听进度与播放队列'
  overview.setAttribute('aria-label', overview.title)
  q('.listen').after(overview)
  function feature(book) {
    leave()
    const switched = featured && featured !== book
    featured = book
    artwork(book, prefs.backdrop)
    highlighted?.removeAttribute('data-preview')
    highlighted = cards.get(book)
    highlighted?.setAttribute('data-preview', 'true')
    const demo = !book.id
    q('.bookInfo').hidden = demo
    overview.hidden = demo || !openAt
    const listen = q('.listen')
    listen.innerHTML = icon('phones') + (book.listening ? '继续听<span></span>' : '听书')
    if (book.listening)
      listen.querySelector('span').textContent = '· 第 ' + book.listening.chapter + ' 章'
    listen.title = book.listening
      ? '继续收听第 ' + book.listening.chapter + ' 章，第 ' + book.listening.id + ' 句'
      : '优先播放已有录音，没有录音时按当前阅读位置开始'
    q('.upper span').textContent = demo ? '听墨原创样书' : book === active ? '上次读到' : '书架预览'
    const heading = q('.hero h1')
    heading.textContent = heading.title = book.title
    heading.classList.toggle('longTitle', Array.from(book.title).length > 10)
    q('.chapterline').textContent = demo
      ? '第一章　' + book.chapter
      : '第 ' +
        book.chapter +
        ' 章　·　全 ' +
        book.count +
        ' 章　·　已读 ' +
        Math.round(book.progress * 100) +
        '%'
    q('.enter').innerHTML =
      icon('book') + (demo ? '阅读样书' : book.progress ? '继续阅读' : '开始阅读')
    if (switched && !prefs.reduced && !matchMedia('(prefers-reduced-motion:reduce)').matches)
      for (const el of [heading, q('.chapterline')])
        el.animate(
          [
            { opacity: 0.3, transform: 'translateY(5px)' },
            { opacity: 1, transform: 'none' },
          ],
          { duration: 320 },
        )
  }
  function preview(book) {
    leave()
    if (featured !== book) previewTimer = setTimeout(() => feature(book), 105)
  }
  const edit = artDialog({
    prefs,
    saved: async (book) => {
      changed(book)
      const state = await window.tingmo.call('library')
      refresh(state, book.id)
      notify('已保存本书的封面与背景')
    },
  })
  q('.editArt').onclick = guard(() => edit(featured))
  q('.enter').onclick = guard(() => open(featured))
  q('.listen').onclick = guard(() => open(featured, true))
  const observer = new IntersectionObserver(
    (entries) => {
      for (const entry of entries) {
        const el = entry.target
        if (entry.isIntersecting) {
          if (el.width !== 432) {
            el.width = 432
            el.height = 600
            const book = covers.get(el)
            if (book)
              jacket(book).then((art) => {
                if (!el.isConnected || el.width !== 432) return
                drawJacket(el, book, art)
                if (art)
                  el.closest('.volume').style.setProperty(
                    '--shadow',
                    'hsl(' + art.hue + ' 60% 35% / .45)',
                  )
              })
          }
        } else if (el.width === 432) {
          el.width = 1
          el.height = 1
        }
      }
    },
    { root: q('.home'), rootMargin: '250px' },
  )
  const paint = (chosen = featured) => {
    drag.reset()
    const isDemo = showSamples || !books.length
    const visible = isDemo
      ? samples
      : visibleBooks(books, group.value, search.value, sort.value, order, prefs.shelfReverse)
    slots = foldShelf(visible, fullShelf() && prefs.seriesFolders)
    items = slots.flatMap((slot) => slot.members)
    const listed = prefs.layout === 'list'
    const current = isDemo ? samples[0] : active
    cards.clear()
    folders.clear()
    reverse.disabled = sort.value === 'manual'
    reverse.setAttribute('aria-pressed', String(!reverse.disabled && !!prefs.shelfReverse))
    fold.setAttribute('aria-pressed', String(!!prefs.seriesFolders))
    fold.disabled = !fullShelf()
    q('.samples').hidden = !books.length
    q('.librarySearch').hidden = isDemo
    q('.shelfFilters').hidden = isDemo
    const recent = books
      .filter((b) => !b.hidden && b.listening)
      .sort((a, b) => b.listening.updated - a.listening.updated)[0]
    q('.recentAudio').hidden = isDemo || !recent
    if (recent) {
      q('.recentAudio').innerHTML = icon('phones', 14) + '<span></span>'
      q('.recentAudio span').textContent = '续听 · ' + recent.title
      q('.recentAudio').onclick = guard(() => open(recent, true))
    }
    q('.noBooks').hidden = !!items.length
    densityStyle()
    updateSelection()
    q('.samples').textContent = isDemo ? '我的书架' : '示例书架'
    q('.shelfbar h2').textContent = isDemo ? '示例书架' : '我的书架'
    q('.tiles').setAttribute('aria-pressed', !listed)
    q('.list').setAttribute('aria-pressed', listed)
    q('.covers').classList.toggle('listed', listed)
    observer.disconnect()
    const grid = document.createDocumentFragment()
    for (const [n, slot] of slots.entries()) {
      const { name, members } = slot
      const book = name ? latestVolume(members, 'read') : members[0]
      const pinned = members.some((b) => b.pinned)
      const isCurrent = members.includes(current)
      const b = document.createElement('button')
      b.className = name ? 'volume shelfFolder' : 'volume'
      b.title = name ? name + ' · ' + members.length + ' 卷' : book.title
      if (!name && book.description) b.title += '\n' + book.description
      if (book.id) b.dataset.bookId = book.id
      b.style.setProperty('--shadow', colors[styleOf(book)][1] + '73')
      b.style.setProperty('--lag', Math.min(n, 8) * 0.033 + 's')
      if (multi) b.setAttribute('aria-pressed', picked.has(book.id))
      if (pinned) b.dataset.pin = 'true'
      b.setAttribute('aria-current', isCurrent)
      for (const member of members) cards.set(member, b)
      b.innerHTML =
        '<span class="jacket"></span><span class="volmeta"><strong></strong><small></small></span>'
      b.querySelector('strong').textContent = (pinned ? '置顶 · ' : '') + (name || book.title)
      const line = b.querySelector('small')
      if (isCurrent) line.innerHTML = icon('eq', 13)
      line.append(
        isDemo
          ? '示例 · TXT'
          : name
            ? '系列 · 读至卷 ' + book.volume
            : (sort.value === 'length' && book.chars != null
                ? book.chars.toLocaleString('zh-CN') + ' 字'
                : sort.value === 'ready' && book.ready != null
                  ? '已缓存 ' + book.ready + ' 章'
                  : sort.value === 'author' && book.author
                    ? book.author
                    : book.series
                      ? book.series + ' ' + book.volume
                      : book.author || book.format.split(' · ')[0]) +
              ' · ' +
              (listed ? '第 ' + book.chapter + ' 章 · ' : '') +
              '已读 ' +
              Math.round(book.progress * 100) +
              '%',
      )
      const cover = b.querySelector('.jacket')
      for (const member of members.slice(0, 2).reverse()) {
        const canvas = document.createElement('canvas')
        canvas.width = canvas.height = 1
        canvas.setAttribute('aria-hidden', 'true')
        cover.append(canvas)
        covers.set(canvas, member)
        observer.observe(canvas)
      }
      if (name) {
        folders.set(b, members)
        const mark = document.createElement('span')
        mark.className = 'folderMark'
        mark.title = '多选时点击此处可选择或取消整套'
        cover.append(mark)
      }
      b.onpointerenter = () => preview(book)
      b.onpointerleave = leave
      b.onfocus = () => feature(book)
      b.oncontextmenu = guard((e) => {
        e.preventDefault()
        if (name) return pickFolder(slot, e)
        if (multi) return pickBook(book, e)
        feature(book)
        return edit(book)
      })
      b.onclick = guard((e) => (name ? pickFolder(slot, e) : pickBook(book, e)))
      if (fullShelf()) drag.install(b, slot)
      grid.append(b)
    }
    updateFolders()
    q('.covers').replaceChildren(grid)
    feature(
      items.includes(chosen)
        ? chosen
        : items.includes(current)
          ? current
          : items[0] || current || samples[0],
    )
  }
  const reload = async (id) => {
    const state = await window.tingmo.call('library')
    for (const item of state.books) changed(item)
    refresh(state, id)
  }
  const remove =
    canRemove &&
    removed &&
    guard((items) => removePanel(items, { canRemove, removed, reload, notify }))
  const manage = (items, action, suggestion) =>
    action === 'storage'
      ? guard(() => openStorage(items))()
      : action === 'remove'
        ? remove(items)
        : manageBooks(
            items,
            books,
            async (id, count) => {
              await reload(id)
              notify('已更新 ' + count + ' 本书')
            },
            action,
            {
              canUpdateBook,
              editSeries,
              refresh: refreshEdition,
              notify,
              prefs,
              guard,
              openCast,
              openListening,
              openStorage,
              openExport,
              openQueue,
              openAt,
              remove: remove && ((book) => remove([book])),
              suggestion,
              groups,
              showFolder: (b) => series.showFolder(b.series),
            },
          )
  const series = seriesManager({
    books: () => books,
    open,
    guard,
    notify,
    manage,
    openCast,
    openListening,
    openStorage,
    editSeries,
    changed: reload,
  })
  async function loadOrder() {
    if (order) return
    loadingOrder ??= window.tingmo.call('workState', { name: 'shelf' })
    try {
      const saved = await loadingOrder
      order ??= Array.isArray(saved.order) ? saved.order : []
    } finally {
      loadingOrder = null
    }
  }
  async function saveOrder(next, book) {
    if (savingOrder) return
    savingOrder = true
    try {
      const hidden = books.filter((b) => b.hidden).map((b) => b.id)
      const values = next.concat(hidden)
      await window.tingmo.call('workState', { name: 'shelf', data: { order: values } })
      order = values
      if (sort.value !== 'manual') {
        sort.value = 'manual'
        await setPref('sort', 'manual')
        notify('已保存手动排序。置顶和反向排序仅在自动排序时生效。')
      }
      paint(book)
      cards.get(book)?.focus()
    } finally {
      savingOrder = false
    }
  }
  const drag = shelfDrag({
    books: () => books,
    groups: () => groups,
    enabled: () => !multi && !savingOrder && fullShelf(),
    slots: () => slots,
    guard,
    saveOrder,
    manage,
    write: series.write,
    notify,
  })
  q('.bookInfo').onclick = () => manage([featured])
  q('.organizeBooks').onclick = () => manage(selected())
  q('.selectBooks').onclick = () => {
    if (!multi) return
    selectVisible(picked, items)
    anchor = null
    updateSelection(true)
  }
  q('.multiBooks').onclick = () => {
    if (multi) return exitSelection()
    multi = true
    updateSelection(true)
  }
  document.addEventListener('keydown', (e) => {
    if (
      e.defaultPrevented ||
      e.isComposing ||
      q('.home').hidden ||
      filters.hidden ||
      q('dialog[open]')
    )
      return
    if (e.key === 'Escape' && multi) {
      e.preventDefault()
      exitSelection()
      q('.multiBooks').focus({ preventScroll: true })
      return
    }
    if (e.target.closest?.('input,textarea,select,[contenteditable]')) return
    if (
      (e.ctrlKey || e.metaKey) &&
      !e.altKey &&
      !e.shiftKey &&
      e.key.toLowerCase() === 'a' &&
      items.length
    ) {
      e.preventDefault()
      multi = true
      selectVisible(picked, items, true)
      updateSelection(true)
    }
  })
  group.onchange = search.oninput = () => {
    anchor = null
    picked.clear()
    paint()
  }
  async function loadMetric() {
    const key = sort.value
    if (!groups || !['length', 'ready'].includes(key)) return
    const field = key === 'length' ? 'chars' : 'ready'
    if (books.every((b) => b[field] != null)) return
    const current = books
    const { values } = await window.tingmo.call('bookOverview', { metric: key })
    if (current !== books) return
    for (const book of books) book[field] = values[book.id] || 0
    if (sort.value === key) paint()
  }
  sort.onchange = guard(async () => {
    if (sort.value === 'manual') await loadOrder()
    await setPref('sort', sort.value)
    paint()
    await loadMetric()
  })
  q('.samples').onclick = () => {
    multi = false
    anchor = null
    picked.clear()
    showSamples = !showSamples
    paint()
  }
  for (const key of ['list', 'tiles'])
    q('.' + key).onclick = guard(async () => {
      await setPref('layout', key === 'list' ? 'list' : 'grid')
      paint()
    })
  function refresh(data, id) {
    multi = false
    anchor = null
    picked.clear()
    books = data.books
    groups = data.groups
    groupButton.hidden = !groups
    if (!books.length) q('.openSources').before(groupButton)
    else group.after(groupButton)
    for (const option of metricOptions) option.disabled = option.hidden = !groups
    active =
      books.find((b) => b.id === data.activeBook && !b.hidden) || books.find((b) => !b.hidden)
    const former = group.value
    group.replaceChildren(
      new Option('全部书籍', ''),
      new Option('未分组', 'ungrouped'),
      new Option('已置顶', 'pinned'),
      new Option('已隐藏', 'hidden'),
    )
    for (const name of groupNames(books, groups))
      group.add(new Option('分组 · ' + name, 'g:' + name))
    for (const name of new Set(books.map((b) => b.series).filter(Boolean)))
      group.add(new Option('系列 · ' + name, 's:' + name))
    group.value = id ? '' : former
    if (group.selectedIndex < 0) group.selectedIndex = 0
    if (id) search.value = ''
    sort.value = prefs.sort || 'recent'
    if (!sort.selectedOptions.length || sort.selectedOptions[0].disabled) sort.value = 'recent'
    showSamples = false
    paint(books.find((b) => b.id === id) || active)
    guard(loadMetric)()
    if (sort.value === 'manual' && !order)
      guard(async () => {
        await loadOrder()
        if (sort.value === 'manual') paint()
      })()
  }
  return {
    refresh,
    leave,
    restore: () => feature(showSamples || !active ? samples[0] : active),
    retheme: () => artwork(featured || samples[0], prefs.backdrop),
    selected: () => active || samples[0],
  }
}
