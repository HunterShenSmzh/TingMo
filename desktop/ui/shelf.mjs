import { drawSea, cover, colors, icon } from './art.mjs'
const q = (s) => document.querySelector(s)
const demos = ['雾港来信', '夏日偏航', '深林回响', '环形星夜', '漫游京都', '海的另一面']
const samples = demos.map((title, index) => ({ title, index }))
const scene = q('.artwork canvas')
const lighthouse = document.createElement('canvas')
lighthouse.width = 1920
lighthouse.height = 720
drawSea(lighthouse, 0)
let painted = -1
function styleOf(book) {
  const index = demos.indexOf(book.title)
  if (index >= 0) return index
  return Array.from(book.title).reduce((v, ch) => (v * 31 + ch.codePointAt(0)) >>> 0, 0) % 6
}
export function artwork(book) {
  const i = styleOf(book)
  if (i === painted) return
  if (i === 0) scene.getContext('2d').drawImage(lighthouse, 0, 0)
  else drawSea(scene, i)
  painted = i
}
function titleOf(book) {
  const letters = Array.from(book.title)
  return letters.length <= 9 ? book.title : letters.slice(0, 8).join('') + '…'
}
export function miniature(book) {
  const a = document.createElement('canvas')
  a.width = 432
  a.height = 600
  cover(a, styleOf(book), lighthouse, titleOf(book))
  q('.now canvas').getContext('2d').drawImage(a, 0, 0, 96, 135)
}

export function shelf({ prefs, guard, open, setPref }) {
  let books = [],
    active,
    showSamples = false
  const observer = new IntersectionObserver(
    (entries) => {
      for (const entry of entries) {
        const el = entry.target
        if (entry.isIntersecting) {
          if (el.width !== 432) {
            el.width = 432
            el.height = 600
            cover(el, Number(el.dataset.style), lighthouse, el.dataset.title)
          }
        } else if (el.width === 432) {
          el.width = 1
          el.height = 1
        }
      }
    },
    { root: q('.home'), rootMargin: '250px' },
  )
  const paint = () => {
    const isDemo = showSamples || !books.length
    const featured = isDemo ? samples[0] : active
    const items = isDemo ? samples : books
    const listed = prefs.layout === 'list'
    artwork(featured)
    q('.upper span').textContent = isDemo ? '听墨原创样书' : '上次读到'
    q('.hero h1').textContent = featured.title
    q('.hero h1').title = featured.title
    q('.chapterline').textContent = isDemo
      ? '第一章　最后一班渡船'
      : '第 ' +
        featured.chapter +
        ' 节　·　全 ' +
        featured.count +
        ' 节　·　已读 ' +
        Math.round(featured.progress * 100) +
        '%'
    q('.enter').innerHTML = icon('book') + (isDemo ? '阅读样书' : '继续阅读')
    q('.enter').onclick = guard(() => open(featured))
    q('.listen').onclick = guard(() => open(featured, true))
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
      b.setAttribute('aria-current', featured === book)
      b.innerHTML =
        '<span class="jacket"><canvas width="1" height="1" aria-hidden="true"></canvas></span><span class="volmeta"><strong></strong><small></small></span>'
      b.querySelector('strong').textContent = book.title
      const line = b.querySelector('small')
      if (featured === book) line.innerHTML = icon('eq', 13)
      line.append(
        isDemo
          ? '示例 · TXT'
          : (listed ? '第 ' + book.chapter + ' 节 · ' : '') +
              '已读 ' +
              Math.round(book.progress * 100) +
              '%',
      )
      const canvas = b.querySelector('canvas')
      canvas.dataset.style = styleOf(book)
      canvas.dataset.title = titleOf(book)
      observer.observe(canvas)
      b.onclick = guard(() => open(book))
      grid.append(b)
    }
    q('.covers').replaceChildren(grid)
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
  return {
    refresh(data) {
      books = data.books
      active = books.find((b) => b.id === data.activeBook) || books[0]
      showSamples = false
      paint()
    },
    selected: () => active || samples[0],
  }
}
