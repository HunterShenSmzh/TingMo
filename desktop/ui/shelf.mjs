import { colors, icon } from './art.mjs'
import { artwork, drawJacket, jacket } from './visuals.mjs'
import { themes, styleOf } from './palette.mjs'
import { artDialog } from './art-dialog.mjs'
const q = (s) => document.querySelector(s)
const samples = themes.map(({ title, chapter }, index) => ({ title, chapter, index }))

export function shelf({ prefs, guard, open, setPref, notify, changed }) {
  let books = [],
    active,
    showSamples = false,
    featured,
    previewTimer,
    highlighted
  const cards = new Map()
  const covers = new WeakMap()
  themes.forEach((t, i) => q('[data-pref=backdrop]').add(new Option('固定 · ' + t.scene, i)))
  const leave = () => clearTimeout(previewTimer)
  function feature(book) {
    leave()
    const switched = featured && featured !== book
    featured = book
    artwork(book, prefs.backdrop)
    highlighted?.removeAttribute('data-preview')
    highlighted = cards.get(book)
    highlighted?.setAttribute('data-preview', 'true')
    const demo = !book.id
    q('.upper span').textContent = demo ? '听墨原创样书' : book === active ? '上次读到' : '书架预览'
    const heading = q('.hero h1')
    heading.textContent = heading.title = book.title
    heading.classList.toggle('longTitle', Array.from(book.title).length > 10)
    q('.chapterline').textContent = demo
      ? '第一章　' + book.chapter
      : '第 ' +
        book.chapter +
        ' 节　·　全 ' +
        book.count +
        ' 节　·　已读 ' +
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
    const isDemo = showSamples || !books.length
    const items = isDemo ? samples : books
    const listed = prefs.layout === 'list'
    const current = isDemo ? samples[0] : active
    cards.clear()
    q('.samples').hidden = !books.length
    q('.samples').textContent = isDemo ? '我的书架' : '示例书架'
    q('.shelfbar h2').textContent = isDemo ? '示例书架' : '最近打开'
    q('.tiles').setAttribute('aria-pressed', !listed)
    q('.list').setAttribute('aria-pressed', listed)
    q('.covers').classList.toggle('listed', listed)
    observer.disconnect()
    const grid = document.createDocumentFragment()
    for (const [n, book] of items.entries()) {
      const b = document.createElement('button')
      b.className = 'volume'
      b.title = book.title
      b.style.setProperty('--shadow', colors[styleOf(book)][1] + '73')
      b.style.setProperty('--lag', Math.min(n, 8) * 0.033 + 's')
      b.setAttribute('aria-current', current === book)
      cards.set(book, b)
      b.innerHTML =
        '<span class="jacket"><canvas width="1" height="1" aria-hidden="true"></canvas></span><span class="volmeta"><strong></strong><small></small></span>'
      b.querySelector('strong').textContent = book.title
      const line = b.querySelector('small')
      if (current === book) line.innerHTML = icon('eq', 13)
      line.append(
        isDemo
          ? '示例 · TXT'
          : book.format.split(' · ')[0] +
              ' · ' +
              (listed ? '第 ' + book.chapter + ' 节 · ' : '') +
              '已读 ' +
              Math.round(book.progress * 100) +
              '%',
      )
      const canvas = b.querySelector('canvas')
      covers.set(canvas, book)
      observer.observe(canvas)
      b.onpointerenter = () => preview(book)
      b.onpointerleave = leave
      b.onfocus = () => feature(book)
      b.oncontextmenu = guard((e) => {
        e.preventDefault()
        feature(book)
        return edit(book)
      })
      b.onclick = guard(() => open(book))
      grid.append(b)
    }
    q('.covers').replaceChildren(grid)
    feature(items.includes(chosen) ? chosen : current)
  }
  q('.samples').onclick = () => {
    showSamples = !showSamples
    paint()
  }
  for (const key of ['list', 'tiles'])
    q('.' + key).onclick = guard(async () => {
      await setPref('layout', key === 'list' ? 'list' : 'grid')
      paint()
    })
  function refresh(data, id) {
    books = data.books
    active = books.find((b) => b.id === data.activeBook) || books[0]
    showSamples = false
    paint(books.find((b) => b.id === id) || active)
  }
  return {
    refresh,
    leave,
    restore: () => feature(showSamples || !active ? samples[0] : active),
    retheme: () => artwork(featured || samples[0], prefs.backdrop),
    selected: () => active || samples[0],
  }
}
