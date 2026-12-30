import { panel, textButton } from './dialog.mjs'
import { jacket, drawJacket } from './visuals.mjs'
import { selectVisible } from './shelf-actions.mjs'
import { seriesDropTargets } from './shelf-transfer.mjs'
import { showSeriesStats } from './shelf-series-stats.mjs'
import {
  appendToSeries,
  byVolume,
  checkedChanges,
  discoverSeries,
  latestVolume,
  moveVolume,
  placeInSeries,
} from './shelf-order.mjs'

const call = (method, payload) => window.tingmo.call(method, payload)
const countPerPage = 8

function coverButton(book, click) {
  const button = textButton('', click)
  button.className = 'folderVolume'
  button.title = book.title
  button.dataset.bookId = book.id
  button.innerHTML =
    '<canvas width="216" height="300" aria-hidden="true"></canvas><small></small><strong></strong>'
  button.querySelector('strong').textContent = book.title
  button.querySelector('small').textContent =
    '卷 ' + book.volume + ' · ' + Math.round(book.progress * 100) + '%'
  jacket(book).then((art) => {
    if (button.isConnected) drawJacket(button.firstChild, book, art)
  })
  return button
}
function searchList(p, items, label, click, selected) {
  const search = p.get('input[type=search]'),
    list = p.get('.seriesList')
  let page = 0
  function draw() {
    const term = search.value.trim().toLowerCase()
    const matches = items.filter((item) => label(item).toLowerCase().includes(term))
    list.replaceChildren()
    if (!matches.length) list.textContent = '没有匹配的书籍或系列'
    for (const item of matches.slice(page * 30, (page + 1) * 30)) {
      const button = textButton(label(item), () => {
        click(item)
        if (selected) button.setAttribute('aria-pressed', selected.has(item))
      })
      if (selected) button.setAttribute('aria-pressed', selected.has(item))
      list.append(button)
    }
    const nav = p.get('.seriesNav')
    nav.hidden = matches.length <= 30
    nav.firstChild.disabled = !page
    nav.lastChild.disabled = (page + 1) * 30 >= matches.length
    nav.querySelector('span').textContent = page + 1 + ' / ' + Math.ceil(matches.length / 30)
  }
  search.oninput = () => {
    page = 0
    draw()
  }
  p.get('.seriesNav').firstChild.onclick = () => {
    page--
    draw()
  }
  p.get('.seriesNav').lastChild.onclick = () => {
    page++
    draw()
  }
  draw()
}
const nav =
  '<div class="seriesNav"><button type="button" aria-label="上一页">‹</button><span></span><button type="button" aria-label="下一页">›</button></div>'

export function seriesManager({
  books,
  manage,
  open,
  guard,
  notify,
  openCast,
  openListening,
  openStorage,
  editSeries,
  changed,
}) {
  const allMembers = (name) =>
    books()
      .filter((b) => b.series === name)
      .sort(byVolume)
  const names = () =>
    new Set(
      books()
        .map((b) => b.series)
        .filter(Boolean),
    )
  async function archiveNames() {
    const saved = await call('workState', { name: 'casting' })
    return new Set([
      ...names(),
      ...[...(saved.profiles || []), ...(saved.seriesRules || [])]
        .map((p) => p.series)
        .filter(Boolean),
    ])
  }
  async function write(edits) {
    if (!edits.length) return
    const changes = checkedChanges(books(), edits)
    if (editSeries && changes.some((row) => row.series != null && row.fromSeries !== row.series))
      await editSeries({ changes })
    else await call('shelfEdit', { changes })
    await changed()
  }
  function rename(parent, from) {
    const members = allMembers(from)
    const p = panel(
      '重命名系列',
      '<label>新系列名称<input name="series" maxlength="120" required></label>' +
        '<p class="muted renameScope"></p><p>保留卷序、角色音色、共享词典、连播授权和目录扫描关联。原名称可用于另一套书。</p>',
      '保存名称',
    )
    p.el.classList.add('renameSeries')
    const input = p.get('input')
    input.value = from
    input.select()
    const hidden = members.filter((v) => v.hidden).length
    p.get('.renameScope').textContent =
      '《' +
      from +
      '》共 ' +
      members.length +
      ' 卷' +
      (hidden ? '，含已隐藏的 ' + hidden + ' 卷' : '')
    p.submit(async ({ series }) => {
      const to = series.trim()
      if (to === from) return
      if (!to) throw Error('请填写新系列名称。')
      if ((await archiveNames()).has(to)) throw Error('该系列名已被占用，请换一个名称。')
      await editSeries({ renameSeries: { from, to, books: members.map((v) => v.id) } })
      parent.close()
      await changed()
      notify('系列已改名为《' + to + '》')
    })
  }
  function dissolve(parent, name) {
    const members = allMembers(name)
    const hidden = members.filter((b) => b.hidden).length
    const p = panel(
      '解散系列？',
      '<p class="seriesName"></p><p>移除卷序、系列角色档案、共享词典及系列连播授权。各卷原文、进度、角色绑定、独立读音、台本和录音会保留。</p><p class="muted">只想调整成员时，可在系列详情移出单卷。</p>',
      '解散系列',
    )
    p.el.classList.add('confirmDissolve')
    p.get('.seriesName').textContent =
      '《' +
      name +
      '》 · ' +
      members.length +
      ' 本' +
      (hidden ? '，含已隐藏的 ' + hidden + ' 本' : '')
    p.submit(async () => {
      await editSeries({ dissolveSeries: { name, books: members.map((b) => b.id) } })
      parent.close()
      await changed()
      notify('已解散《' + name + '》，书籍和录音已保留。')
    })
  }
  function chooseMembers(name = '') {
    const available = books().filter((b) => !b.hidden && !b.series)
    const p = panel(
      name ? '添加到《' + name + '》' : '新建系列',
      '<input type="search" placeholder="搜索独立书籍" aria-label="搜索独立书籍"><div class="seriesList"></div>' +
        nav +
        '<p class="muted memberCount"></p>',
      '核对卷序',
    )
    p.el.classList.add('seriesManager')
    const selected = new Set()
    const drawCount = () => {
      p.get('.memberCount').textContent = '已选 ' + selected.size + ' 本 · 按选择顺序加入'
      p.get('.submit').disabled = selected.size < (name ? 1 : 2)
    }
    const title = (book) => book.title + (book.author ? ' · ' + book.author : '')
    searchList(
      p,
      available,
      title,
      (item) => {
        if (!selected.delete(item)) selected.add(item)
        drawCount()
      },
      selected,
    )
    drawCount()
    p.submit(() => {
      const chosen = [...selected]
      const suggestion = name
        ? { name, books: chosen, first: appendToSeries(chosen, books(), name)[0].volume }
        : undefined
      manage(chosen, 'series', suggestion)
    })
  }
  async function showManager() {
    const archived = await archiveNames()
    const counts = new Map()
    for (const book of books())
      if (book.series) counts.set(book.series, (counts.get(book.series) || 0) + 1)
    const suggestions = discoverSeries(books())
    const p = panel(
      '系列管理',
      '<div class="editionActions"><button type="button" class="newSeries">新建系列</button><button type="button" class="discoverSeries"></button></div><input type="search" placeholder="按系列名搜索" aria-label="搜索系列"><div class="seriesList"></div>' +
        nav +
        '<p class="muted">在全部书籍中拖动封面排序。拖到独立书籍中央，停留片刻后松手可建系列。拖到文件夹中央可追加。</p>',
      null,
    )
    p.el.classList.add('seriesManager')
    p.get('.newSeries').onclick = () => {
      p.close()
      chooseMembers()
    }
    const discover = p.get('.discoverSeries')
    discover.textContent = '发现系列 · ' + suggestions.length
    discover.disabled = !suggestions.length
    const draw = (suggested) => {
      const label = suggested
        ? (item) =>
            item.name + ' · ' + (item.existing ? '追加 ' : '新建 ') + item.books.length + ' 本'
        : (name) => name + ' · ' + (counts.get(name) ? counts.get(name) + ' 本' : '空档案')
      searchList(
        p,
        suggested
          ? suggestions
          : [...archived].sort((a, b) => a.localeCompare(b, 'zh-CN', { numeric: true })),
        label,
        (entry) => {
          p.close()
          if (suggested) manage(entry.books, 'series', entry)
          else showFolder(entry)
        },
      )
      discover.setAttribute('aria-pressed', String(suggested))
    }
    discover.onclick = () => {
      p.get('input').value = ''
      draw(discover.getAttribute('aria-pressed') !== 'true')
    }
    draw(!archived.size && suggestions.length > 0)
  }
  async function destination(parent, book) {
    const list = await archiveNames()
    if (!parent.el.open) return
    const p = panel(
      '移动分卷',
      '<p class="volumeName"></p><label>移到<select name="series"></select></label><label hidden>放置位置<select name="before"></select></label><p class="muted">插入到指定的卷之前会顺移后面的可见卷，隐藏卷和预留卷号保持不变。保留原文、进度、台本、录音和本卷独立设置。</p>',
      '确认移动',
    )
    p.get('.volumeName').textContent = '《' + book.title + '》'
    const select = p.get('select')
    select.add(new Option('移回书架，成为独立书籍', ''))
    for (const name of list) if (name !== book.series) select.add(new Option(name, name))
    const position = p.get('[name=before]')
    select.onchange = () => {
      position.parentElement.hidden = !select.value
      position.replaceChildren(new Option('放在系列末尾', ''))
      if (select.value)
        for (const b of allMembers(select.value))
          if (!b.hidden)
            position.add(new Option('第 ' + b.volume + ' 卷《' + b.title + '》前', b.id))
    }
    p.submit(async (values) => {
      await write(placeInSeries(book, books(), values.series, Number(values.before)))
      parent.close()
      notify(values.series ? '已移到《' + values.series + '》' : '已移回书架')
    })
  }
  function showFolder(name, selection) {
    const p = panel(
      name,
      '<p class="muted folderSummary"></p>' +
        '<div class="seriesStats" role="group" aria-label="全系列统计" aria-live="polite">' +
        '<div><small>已读字数占比</small><strong>…</strong></div>' +
        '<div><small>已缓存章节</small><strong>…</strong></div>' +
        '<div><small>累计费用</small><strong>…</strong></div></div>' +
        '<div class="editionActions folderQuick"></div>' +
        '<div class="folderGrid"></div>' +
        nav +
        '<p class="muted folderHelp"></p><div class="editionActions folderActions"></div>',
      null,
    )
    p.el.classList.add('seriesFolder')
    const transfer = seriesDropTargets(p.el, { books, guard, write, notify, finished: p.close })
    const grid = p.get('.folderGrid'),
      quick = p.get('.folderQuick'),
      actions = p.get('.folderActions'),
      pager = p.get('.seriesNav')
    let index = 0,
      drag,
      timer,
      selectedId
    const closeTo = (fn) =>
      guard(() => {
        p.close()
        return fn()
      })
    function draw() {
      const members = allMembers(name)
      const visible = members.filter((b) => !b.hidden)
      const read = visible.length && latestVolume(visible, 'read')
      const listen = visible.length && latestVolume(visible, 'listen')
      const total = Math.max(1, Math.ceil(visible.length / countPerPage))
      index = Math.max(0, Math.min(index, total - 1))
      grid.replaceChildren()
      quick.replaceChildren()
      actions.replaceChildren()
      const hidden = members.length - visible.length
      p.get('.folderSummary').textContent =
        visible.length +
        ' 卷' +
        (hidden ? ' · 统计含 ' + hidden + ' 本隐藏卷' : '') +
        (read ? ' · 读至卷 ' + read.volume + ' 第 ' + read.chapter + ' 章' : '') +
        (listen?.listening
          ? ' · 听至卷 ' + listen.volume + ' 第 ' + listen.listening.chapter + ' 章'
          : '')
      p.get('.folderHelp').textContent = selection
        ? '点按封面选择单卷，关闭后可批量整理。'
        : visible.length
          ? '拖动卷册调整顺序。拖到下方目标，或点击「移动」换系列、指定卷序或移回书架。'
          : '没有可见卷册。可添加独立书籍，或回到「已隐藏」恢复。'
      if (selection) {
        quick.append(
          textButton(
            visible.every((b) => selection.ids.has(b.id)) ? '取消整套' : '选择整套',
            () => {
              selectVisible(selection.ids, visible)
              selection.update()
              draw()
            },
          ),
        )
      } else {
        if (read) {
          quick.append(
            textButton(
              '继续阅读',
              closeTo(() => open(read)),
            ),
            textButton(
              listen.listening ? '继续收听' : '听书',
              closeTo(() => open(listen, true)),
            ),
          )
          if (openCast)
            quick.append(
              textButton(
                '角色与读音',
                closeTo(() => openCast(visible[0])),
              ),
            )
          if (openListening)
            quick.append(
              textButton(
                '连播设置',
                closeTo(() => openListening(listen)),
              ),
            )
          if (openStorage)
            quick.append(
              textButton(
                '系列缓存',
                closeTo(() => openStorage(visible)),
              ),
            )
          actions.append(
            textButton(
              '调整卷序',
              closeTo(() => manage(visible, 'series')),
            ),
          )
        }
        actions.append(
          textButton(
            '添加分卷',
            closeTo(() => chooseMembers(name)),
          ),
        )
        if (editSeries && members.length)
          actions.append(textButton('重命名系列', () => rename(p, name)))
        const remove = textButton('解散系列', () => dissolve(p, name))
        remove.className = 'dissolveSeries'
        actions.append(remove)
      }
      pager.hidden = total < 2
      pager.firstChild.disabled = !index
      pager.lastChild.disabled = index + 1 === total
      pager.querySelector('span').textContent = index + 1 + ' / ' + total
      for (const [i, button] of [...pager.querySelectorAll('button')].entries()) {
        const delta = i ? 1 : -1
        button.onclick = () => {
          index += delta
          draw()
        }
        button.ondragover = (e) => {
          if (!drag || button.disabled) return
          e.preventDefault()
          if (!timer)
            timer = setTimeout(() => {
              timer = null
              index += delta
              draw()
            }, 500)
        }
        button.ondragleave = () => {
          clearTimeout(timer)
          timer = null
        }
      }
      async function reorder(book, target) {
        p.error('')
        p.busy(true)
        try {
          await write(moveVolume(visible, book, target))
          selectedId = book.id
          draw()
        } catch (error) {
          p.error(error.message)
        } finally {
          p.busy(false)
        }
      }
      for (const book of visible.slice(index * countPerPage, (index + 1) * countPerPage)) {
        const entry = document.createElement('div')
        const button = coverButton(
          book,
          selection
            ? () => {
                selectVisible(selection.ids, [book])
                selection.update()
                button.setAttribute('aria-pressed', selection.ids.has(book.id))
                quick.firstChild.textContent = visible.every((b) => selection.ids.has(b.id))
                  ? '取消整套'
                  : '选择整套'
              }
            : closeTo(() => open(book)),
        )
        entry.append(button)
        if (selection) button.setAttribute('aria-pressed', selection.ids.has(book.id))
        else {
          if (selectedId === book.id) button.dataset.moved = true
          const move = textButton(
            '移动',
            guard(() => destination(p, book)),
          )
          move.className = 'moveVolume'
          move.setAttribute('aria-label', '移动《' + book.title + '》')
          entry.append(move)
          button.draggable = true
          button.ondragstart = (e) => {
            drag = book
            e.dataTransfer.effectAllowed = 'move'
            e.dataTransfer.setData('application/x-tingmo-volume', String(book.id))
            transfer.begin(book)
          }
          entry.ondragover = (e) => {
            if (!drag || drag === book) return
            e.preventDefault()
            entry.dataset.drop = true
          }
          entry.ondragleave = (e) => {
            if (!entry.contains(e.relatedTarget)) delete entry.dataset.drop
          }
          entry.ondrop = (e) => {
            e.preventDefault()
            delete entry.dataset.drop
            const from = drag
            clearDrag()
            if (from && from !== book) reorder(from, book)
          }
        }
        grid.append(entry)
      }
    }
    function clearDrag() {
      transfer.clear()
      drag = null
      clearTimeout(timer)
      timer = null
      for (const entry of grid.children) delete entry.dataset.drop
    }
    document.addEventListener('dragend', clearDrag)
    p.el.addEventListener('close', () => {
      clearDrag()
      document.removeEventListener('dragend', clearDrag)
    })
    draw()
    showSeriesStats(p, allMembers(name), call)
  }
  return { showFolder, showManager, write }
}
