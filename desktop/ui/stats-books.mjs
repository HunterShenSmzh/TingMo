import { panel, textButton } from './dialog.mjs'
import { compressionPage } from './stats-compression.mjs'

// A book title alone isn't unique. Include author and volume in storage actions
// too, so a similarly named book can't be mistaken for the intended target.
export function bookChoices(books) {
  const names = new Map()
  const rows = books.map(({ id, title, author, series, volume, hidden }) => {
    const label = [
      title,
      author,
      series && series + (volume != null ? ' 第 ' + volume + ' 卷' : ''),
      hidden && '已隐藏',
    ]
      .filter(Boolean)
      .join(' · ')
    names.set(label, (names.get(label) || 0) + 1)
    return { id, title: label }
  })
  for (const row of rows) if (names.get(row.title) > 1) row.title += ' · #' + row.id
  return rows
}

export function bookOptions(rows, selected) {
  const values = rows.slice(0, 200)
  if (selected && !values.some((row) => row.id === selected)) {
    const active = rows.find((row) => row.id === selected)
    if (active) values.push(active)
  }
  return values
}

export function findStatsBook(rows, selected, choose) {
  const p = panel(
    '选择统计书籍',
    '<section class="audioSelection"><input autofocus type="search" class="compressionSearch" maxlength="160" aria-label="搜索书名、作者或系列" placeholder="搜索书名、作者或系列"><div class="compressionHead"><button type="button" class="showAllBooks">全部书籍</button><span class="available" role="status"></span></div><div class="statsMatches"></div><div class="compressionHead compressionPages"><button type="button" class="previousPage">上一页</button><button type="button" class="nextPage">下一页</button></div></section>',
    '',
  )
  const search = p.get('input')
  const list = p.get('.statsMatches')
  const pick = (id) => {
    p.close()
    choose(id)
  }
  const draw = (page) => {
    const { filtered, pages, current, items } = compressionPage(rows, search.value, page)
    p.get('.available').textContent =
      filtered.length + ' 本' + (pages > 1 ? ' · ' + (current + 1) + ' / ' + pages + ' 页' : '')
    p.get('.compressionPages').hidden = pages <= 1
    p.get('.previousPage').disabled = current === 0
    p.get('.nextPage').disabled = current + 1 >= pages
    p.get('.previousPage').onclick = () => draw(current - 1)
    p.get('.nextPage').onclick = () => draw(current + 1)
    list.replaceChildren(
      ...items.map((row) => {
        const button = textButton(row.title, () => pick(row.id))
        button.setAttribute('aria-pressed', row.id === selected)
        return button
      }),
    )
    if (!items.length) list.textContent = '没有匹配的书籍'
    list.scrollTop = 0
    search.onkeydown = (event) => {
      if (event.isComposing || event.key !== 'Enter') return
      event.preventDefault()
      if (filtered.length === 1) pick(filtered[0].id)
      else list.firstElementChild?.focus()
    }
  }
  p.get('.showAllBooks').onclick = () => pick(null)
  search.oninput = () => draw(0)
  draw(0)
  search.focus()
}
