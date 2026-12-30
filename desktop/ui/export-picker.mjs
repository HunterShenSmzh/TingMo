import { panel } from './dialog.mjs'
import { chapterAudio, overviewFilter } from './shelf-overview.mjs'

const fold = (s) => s.normalize('NFKC').trim().toLocaleLowerCase()
const pageSize = 48

// Keep the selection independent of the current filter and of the DOM page.
// The overview is in book order and excludes superseded takes from its counts.
export function exportChoices(chapters, initial) {
  const ready = overviewFilter(chapters, '', 'ready')
  const titles = ready.map((c) => fold(c.title))
  const picked = new Set(initial)
  const checked = (c) => picked.has(c.number)
  const choose = (c, on) => (on ? picked.add(c.number) : picked.delete(c.number))
  function search(query, onlyPicked) {
    const q = fold(query)
    return ready.filter(
      (c, i) =>
        (!onlyPicked || checked(c)) && (!q || String(c.number) === q || titles[i].includes(q)),
    )
  }
  function selection() {
    const result = { chapters: [], durationMs: 0, unknown: 0 }
    for (const c of ready) {
      if (!checked(c)) continue
      result.chapters.push(c.number)
      result.durationMs += c.durationMs || 0
      result.unknown += c.unknown || 0
    }
    return result
  }
  return { search, checked, choose, selection, total: ready.length }
}

export function exportEstimate(selection, format, rate) {
  const parts = ['已选 ' + selection.chapters.length + ' 章', chapterAudio(selection)]
  if (!selection.unknown && selection.durationMs > 0) {
    const bytes = (selection.durationMs / 1000) * (format === 'wav' ? rate * 2 : 12000)
    const mib = bytes / 1024 ** 2
    parts.push('约 ' + (mib < 1 ? Math.ceil(bytes / 1024) + ' KiB' : mib.toFixed(1) + ' MiB'))
  }
  return parts.filter(Boolean).join(' · ')
}

export function pickChapters(chapters, initial, apply) {
  const choices = exportChoices(chapters, initial)
  const p = panel(
    '勾选章节',
    '<input class="exportSearch" type="search" placeholder="搜索章名或序号" aria-label="搜索章名或序号">' +
      '<div class="lineup exportTools"><label><input type="checkbox" class="exportPicked">只看已选</label><button type="button" class="exportMatch">全选</button><button type="button" class="exportClear">清空</button></div>' +
      '<div class="exportList" role="group" aria-label="已配齐的章节"></div>' +
      '<div class="lineup exportPages"><button type="button" class="exportPrev">上一页</button><small></small><button type="button" class="exportNext">下一页</button></div>' +
      '<p class="muted exportCount" role="status"></p>',
    '应用所选',
  )
  p.el.classList.add('exportPicker')
  const field = p.get('.exportSearch')
  const list = p.get('.exportList')
  const only = p.get('.exportPicked')
  const all = p.get('.exportMatch')
  const clear = p.get('.exportClear')
  const prev = p.get('.exportPrev')
  const next = p.get('.exportNext')
  let rows, page

  function update() {
    const { chapters } = choices.selection()
    p.get('.exportCount').textContent =
      '已选 ' + chapters.length + ' 章 · 全书已配齐 ' + choices.total + ' 章 · 按目录顺序导出'
    clear.disabled = p.get('.submit').disabled = !chapters.length
    all.disabled = !rows.length
    all.textContent = rows.length && rows.every(choices.checked) ? '取消全选' : '全选'
    if (field.value.trim()) all.textContent += '匹配项'
  }
  function render(target = 0) {
    rows = choices.search(field.value, only.checked)
    const pages = Math.max(1, Math.ceil(rows.length / pageSize))
    page = Math.max(0, Math.min(target, pages - 1))
    p.get('.exportPages').hidden = pages === 1
    p.get('.exportPages small').textContent = page + 1 + ' / ' + pages + ' · ' + rows.length + ' 章'
    prev.disabled = !page
    next.disabled = page === pages - 1
    list.replaceChildren()
    if (!rows.length)
      list.textContent = !choices.total
        ? '还没有配齐的章节，请先在制作页完成录音。'
        : '没有匹配的章节。'
    for (const c of rows.slice(page * pageSize, (page + 1) * pageSize)) {
      const row = document.createElement('label')
      const box = document.createElement('input')
      box.type = 'checkbox'
      box.checked = choices.checked(c)
      box.value = String(c.number)
      box.onchange = () => {
        choices.choose(c, box.checked)
        if (only.checked) render(page)
        else update()
      }
      const title = document.createElement('span')
      title.title = title.textContent = c.number + ' · ' + c.title
      const duration = document.createElement('small')
      duration.textContent = chapterAudio(c)
      row.append(box, title, duration)
      list.append(row)
    }
    list.scrollTop = 0
    update()
  }
  field.oninput = only.onchange = () => render()
  field.onkeydown = (event) => {
    if (event.key === 'Enter' && !event.isComposing) event.preventDefault()
  }
  all.onclick = () => {
    const on = !rows.every(choices.checked)
    for (const c of rows) choices.choose(c, on)
    render(page)
  }
  clear.onclick = () => {
    for (const c of choices.search('', true)) choices.choose(c, false)
    only.checked = false
    render()
  }
  prev.onclick = () => render(page - 1)
  next.onclick = () => render(page + 1)
  render()
  field.focus()
  p.submit(() => {
    const selection = choices.selection()
    if (!selection.chapters.length) throw new Error('请至少选择一章。')
    apply(selection)
  })
}
