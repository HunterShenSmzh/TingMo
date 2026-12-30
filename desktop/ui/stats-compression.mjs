import { panel } from './dialog.mjs'

export function compressionRows(chapters, book, labels) {
  const grouped = new Map()
  for (const item of chapters) {
    const key = book ? item.chapter : item.book
    if (!grouped.has(key))
      grouped.set(key, {
        title: book
          ? '第 ' + item.chapter + ' 章 · ' + item.title
          : labels?.get(item.book) || item.bookTitle,
        entries: [],
        bytes: 0,
        extra: 0,
        copies: 0,
        count: 0,
      })
    const group = grouped.get(key)
    group.entries.push({ book: item.book, chapter: item.chapter })
    for (const k of ['bytes', 'extra', 'copies', 'count']) group[k] += item[k]
  }
  const rows = [...grouped.values()]
  return book ? rows : rows.sort((a, b) => b.bytes - b.extra - (a.bytes - a.extra))
}

export function compressionPage(rows, search, index) {
  const normalize = (text) => text.normalize('NFKC').trim().toLowerCase()
  const key = normalize(search)
  const filtered = key ? rows.filter((row) => normalize(row.title).includes(key)) : rows
  const pages = Math.ceil(filtered.length / 60)
  const current = Math.max(0, Math.min(index, pages - 1))
  return { filtered, items: filtered.slice(current * 60, current * 60 + 60), current, pages }
}

export function chooseCompression({ chapters, available, labels, preselected }, book, size, start) {
  const p = panel(
    book ? '按章压缩录音' : '选书转 MP3',
    `
    <section class="audioSelection">
      <p class="compressionTitle"></p>
      <input type="search" class="compressionSearch" maxlength="160"/>
      <div class="compressionHead">
        <button type="button" class="chooseAll">全选</button>
        <button type="button" class="chooseNone">清空选择</button>
        <span class="available"></span>
      </div>
      <div class="compressionList"></div>
      <div class="compressionHead compressionPages" hidden>
        <button type="button" class="previousPage">上一页</button>
        <button type="button" class="nextPage">下一页</button>
        <span class="available"></span>
      </div>
      <label class="compressionRelease">
        <input type="checkbox" name="release" />
        <span>校验后换用 MP3，删除不再使用的 WAV</span>
      </label>
      <p class="compressionHint"></p>
      <p class="compressionTotal" role="status"></p>
    </section>`,
    '生成 MP3 副本',
  )
  const rows = compressionRows(chapters, book, labels)
  const checked = new Set(book || preselected ? rows : [])
  const release = p.get('[name=release]')
  p.get('.compressionTitle').textContent = book
    ? '《' + (labels?.get(book) || chapters[0].bookTitle) + '》 · 仅显示已配齐且含 WAV 的章节。'
    : '按预计释放空间排列。仅处理已配齐的章节，选择单书统计可按章管理。'
  p.get('.available').textContent = available == null ? '' : '可用 ' + size(available)
  const search = p.get('.compressionSearch')
  search.hidden = rows.length <= 5
  search.placeholder = book ? '搜索章名或章号' : '搜索书名、作者或系列'
  search.setAttribute('aria-label', search.placeholder)
  search.onkeydown = (event) => {
    if (event.key === 'Enter') event.preventDefault()
  }
  let page = compressionPage(rows, '', 0)
  const draw = () => {
    const replace = release.checked
    let extra = 0,
      bytes = 0,
      count = 0
    for (const row of checked) {
      extra += row.extra
      bytes += row.bytes
      count += row.entries.length
    }
    p.get('.submit').textContent = replace
      ? '核对并换用 MP3'
      : extra
        ? '生成 MP3 副本'
        : '重新校验副本'
    p.get('.submit').disabled = !count
    p.get('.compressionHint').textContent = replace
      ? '有损压缩，删除后无法还原。保留上一版和其他章节共用的 WAV。正在播放或暂停的章节会在停止或切章后切换。'
      : '保留原音，仍用 WAV 播放。已有 MP3 会重新校验，副本不重复备份。以后勾选上方选项即可换用副本。'
    p.get('.compressionTotal').textContent = count
      ? '已选 ' +
        (book ? '' : checked.size + ' 本 · ') +
        count +
        ' 章 · ' +
        (replace ? '预计最多释放 ' + size(Math.max(0, bytes - extra)) : '预计新增 ' + size(extra)) +
        (available != null && extra > available ? ' · 可用空间可能不足' : '')
      : '请选择' + (book ? '章节' : '书籍')
  }
  const list = p.get('.compressionList')
  const labelFor = (row) => {
    const label = document.createElement('label')
    const box = document.createElement('input')
    const name = document.createElement('span')
    const note = document.createElement('small')
    const space = document.createElement('b')
    box.type = 'checkbox'
    box.checked = checked.has(row)
    name.textContent = row.title
    name.title = row.title
    note.textContent =
      (book ? '' : row.entries.length + ' 章 · ') +
      size(row.bytes) +
      ' WAV · ' +
      (row.copies === row.count
        ? '已有全部副本'
        : row.copies
          ? '已有 ' + row.copies + ' 个副本'
          : '尚无副本')
    space.textContent = '约 ' + size(Math.max(0, row.bytes - row.extra))
    space.title = '换用 MP3 后预计最多可释放的空间，实际以共用录音数量为准'
    name.append(note)
    label.append(box, name, space)
    box.onchange = () => {
      if (box.checked) checked.add(row)
      else checked.delete(row)
      draw()
    }
    return label
  }
  const render = () => {
    const { items, filtered, pages, current } = page
    list.replaceChildren(...items.map(labelFor))
    if (!items.length) list.textContent = '未找到匹配的' + (book ? '章节' : '书籍')
    list.scrollTop = 0
    p.get('.compressionPages').hidden = pages <= 1
    p.get('.previousPage').disabled = !current
    p.get('.nextPage').disabled = current + 1 >= pages
    p.get('.compressionPages span').textContent = current + 1 + ' / ' + pages + ' 页'
    p.get('.chooseAll').disabled = !filtered.length
    p.get('.chooseAll').textContent = search.value.trim() ? '全选结果' : '全选'
    p.get('.chooseNone').textContent = search.value.trim() ? '取消选择结果' : '清空选择'
    p.get('.chooseNone').disabled = !filtered.length
    draw()
  }
  const show = (index) => {
    page = compressionPage(rows, search.value, index)
    render()
  }
  search.oninput = () => show(0)
  p.get('.previousPage').onclick = () => show(page.current - 1)
  p.get('.nextPage').onclick = () => show(page.current + 1)
  for (const [selector, on] of [
    ['.chooseAll', true],
    ['.chooseNone', false],
  ]) {
    p.get(selector).onclick = () => {
      for (const row of page.filtered)
        if (on) checked.add(row)
        else checked.delete(row)
      render()
    }
  }
  release.onchange = draw
  render()
  p.submit(async () => {
    const selection = [...checked].flatMap((r) => r.entries)
    if (!selection.length) throw Error('请至少选择一章。')
    p.close()
    await start({ selection, release: release.checked })
  })
}
