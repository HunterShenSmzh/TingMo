import { panel, textButton } from './dialog.mjs'
import { textEncodings } from './library-encodings.mjs'
import { clearArt } from './visuals.mjs'
import { bookChanges, orderVolumes } from './shelf-actions.mjs'
import { editionOptions } from './collection-edition.mjs'
import { checkedChanges, mergeVolumes, sortShelf } from './shelf-order.mjs'
import { groupImported } from './collection-folders.mjs'
import { rulePanel, refinePanel } from './reader-rules.mjs'
import { mountBookOverview } from './shelf-overview.mjs'
import {
  batchGroups,
  groupNames,
  matchesBook,
  membershipFields,
  membershipPatch,
} from './shelf-groups.mjs'

const q = (s) => document.querySelector(s)
const call = window.tingmo.call

export function visibleBooks(books, group = '', search = '', sort = 'recent', order, reverse) {
  const match = search.trim().toLocaleLowerCase()
  const items = books.filter((book) => matchesBook(book, group, match))
  return sortShelf(items, group.startsWith('s:') ? 'series' : sort, order, reverse)
}

function saveBooks(p, books, allBooks, done, values, submitSeries) {
  const status = document.createElement('p')
  status.className = 'muted'
  status.setAttribute('role', 'status')
  status.hidden = true
  p.get('.panelBody').append(status)
  p.submit(async (form) => {
    const edits = bookChanges(books, allBooks, values ? values(form) : form)
    if (!edits.length) return
    status.hidden = edits.length < 2
    status.scrollIntoView({ block: 'nearest' })
    status.textContent = '正在整理 ' + edits.length + ' 本'
    try {
      const changes = checkedChanges(books, edits)
      if (
        submitSeries &&
        changes.some((row) => row.series != null && row.series !== row.fromSeries)
      )
        await submitSeries({ changes })
      else await call('shelfEdit', { changes })
    } finally {
      status.hidden = true
    }
    const hidden = edits[0].hidden ?? books[0].hidden
    await done(books.length === 1 && !hidden ? books[0].id : undefined, edits.length)
  })
}

function editSeries(books, allBooks, done, suggestion, submitSeries) {
  const p = panel(
    '整理系列',
    '<label>系列名称<input name="series" list="seriesNames" maxlength="120" placeholder="输入名称或选择已有系列" required></label><datalist id="seriesNames"></datalist>' +
      '<label>起始卷号<input name="volume" type="number" min="0" max="1000000" required></label>' +
      '<div class="lineup orderChoices"><button type="button" data-sort="shelf">书架顺序</button><button type="button" data-sort="name">按书名</button><button type="button" data-sort="reverse">反转顺序</button></div>' +
      '<ol class="volumeOrder" aria-label="卷序预览"></ol><p class="muted orderNote"></p>' +
      '<label class="detachSeries">从原系列移出<input type="checkbox" name="detach"></label>',
    '保存卷序',
  )
  const first = p.get('[name=volume]'),
    series = p.get('[name=series]'),
    list = p.get('.volumeOrder')
  const original = suggestion?.append ? [...suggestion.books] : [...books]
  let dragging
  for (const name of new Set(allBooks.map((b) => b.series).filter(Boolean)))
    p.get('#seriesNames').append(new Option(name, name))
  if (books.every((b) => b.series === books[0].series)) series.value = books[0].series || ''
  const discovered = suggestion
  first.value = series.value ? Math.min(...books.map((b) => b.volume)) : 1
  if (discovered) {
    series.value = discovered.name
    first.value = discovered.first
    books = [...discovered.books]
  }
  const chosen = new Set(books.map((b) => b.id))
  series.onchange = () => {
    if (!series.value.trim()) return
    let next = 1
    for (const b of allBooks)
      if (b.series === series.value.trim() && !chosen.has(b.id)) next = Math.max(next, b.volume + 1)
    first.value = next
    renumber()
  }
  p.get('.detachSeries').hidden = !books.some((b) => b.series)
  function render(focus) {
    const fragment = document.createDocumentFragment()
    for (const [i, item] of books.entries()) {
      const row = document.createElement('li')
      const name = document.createElement('span')
      name.textContent = item.title
      name.title = item.title
      row.append(document.createElement('small'), name)
      row.draggable = true
      row.ondragstart = (e) => {
        dragging = item
        e.dataTransfer.effectAllowed = 'move'
        e.dataTransfer.setData('application/x-tingmo-volume', String(item.id))
      }
      row.ondragover = (e) => {
        if (!dragging || dragging === item) return
        e.preventDefault()
        row.dataset.drop = 'move'
      }
      row.ondragleave = () => delete row.dataset.drop
      row.ondragend = () => {
        dragging = null
      }
      row.ondrop = (e) => {
        e.preventDefault()
        delete row.dataset.drop
        if (!dragging || dragging === item) return
        books.splice(books.indexOf(dragging), 1)
        books.splice(i, 0, dragging)
        dragging = null
        render(i)
      }
      for (const delta of [-1, 1]) {
        const move = document.createElement('button')
        move.type = 'button'
        move.textContent = delta < 0 ? '↑' : '↓'
        move.setAttribute('aria-label', (delta < 0 ? '上移' : '下移') + item.title)
        move.disabled = i + delta < 0 || i + delta >= books.length
        move.onclick = () => {
          books.splice(i, 1)
          books.splice(i + delta, 0, item)
          render(i + delta)
        }
        row.append(move)
      }
      fragment.append(row)
    }
    list.replaceChildren(fragment)
    renumber()
    if (focus != null) list.children[focus].querySelector('button:enabled')?.focus()
  }
  function renumber() {
    for (const [i, row] of Array.from(list.children).entries())
      row.firstElementChild.textContent = '卷 ' + (Number(first.value) + i)
    p.get('.orderNote').textContent =
      (discovered?.append && series.value === discovered.name
        ? '保留原有 ' + discovered.append + ' 卷和卷序，只追加下列独立书。'
        : books.some((b) => b.series)
          ? '改名并保留共享资料请使用系列文件夹中的「重命名系列」。'
          : '') +
      '共 ' +
      books.length +
      ' 本 · 拖动或用箭头调整顺序，按此顺序连续编号。'
  }
  first.oninput = renumber
  for (const b of p.el.querySelectorAll('[data-sort]'))
    b.onclick = () => {
      const order = b.dataset.sort
      books.splice(0, books.length, ...orderVolumes(order === 'reverse' ? books : original, order))
      render()
    }
  p.get('[name=detach]').onchange = (e) => {
    const detach = e.target.checked
    series.disabled = first.disabled = list.hidden = p.get('.orderChoices').hidden = detach
    p.get('.submit').textContent = detach ? '移出系列' : '保存卷序'
    if (detach)
      p.get('.orderNote').textContent = '移出系列会清空这些书的卷号，保留书架分组和已有录音。'
    else renumber()
  }
  render()
  saveBooks(
    p,
    books,
    allBooks,
    done,
    (form) => {
      if (form.detach) return { series: '', clear: 'series' }
      if (!form.series.trim()) throw new Error('请输入系列名称。')
      return form
    },
    submitSeries,
  )
}

export function manageBooks(books, allBooks, done, action, updates) {
  if (!books.length) return
  const multiGroup = Array.isArray(books[0].groups)
  if (action === 'series') {
    const draft = updates?.suggestion || mergeVolumes(books, allBooks)
    if (draft?.error) return updates?.notify(draft.error)
    return editSeries([...books], allBooks, done, draft, updates?.editSeries)
  }
  if (action === 'group') {
    if (multiGroup) {
      const { p, values } = batchGroups(groupNames(allBooks, updates?.groups), books.length)
      return saveBooks(p, books, allBooks, done, values)
    }
    const p = panel(
      '批量分组',
      '<p class="muted">将 ' +
        books.length +
        ' 本书加入分组，留空可取消分组。系列和卷序保持不变。</p>' +
        '<label>分组名称<input name="group" maxlength="120" list="batchGroups" placeholder="输入或选择分组"></label><datalist id="batchGroups"></datalist>',
    )
    for (const name of new Set(allBooks.map((b) => b.group).filter(Boolean)))
      p.get('#batchGroups').append(new Option(name, name))
    saveBooks(p, books, allBooks, done, (values) => ({ ...values, clear: 'group' }))
    return
  }
  if (action === 'hidden' || action === 'pinned') {
    const hidden = action === 'hidden'
    const value = !books.every((b) => b[action])
    const label = hidden ? (value ? '隐藏' : '恢复') : value ? '置顶' : '取消置顶'
    const p = panel(
      label + ' ' + books.length + ' 本书',
      '<p class="muted">' +
        (hidden
          ? value
            ? '可在「已隐藏」中恢复，进度、台本和录音都会保留。'
            : '恢复后，书籍会回到原来的分组和系列。'
          : '调整书架排序，分组和系列卷号保持不变。') +
        '</p>' +
        '<p class="selectionTitles"></p>',
      label,
    )
    p.get('.selectionTitles').textContent =
      books
        .slice(0, 5)
        .map((b) => '《' + b.title + '》')
        .join('、') + (books.length > 5 ? ' 等 ' + books.length + ' 本' : '')
    saveBooks(p, books, allBooks, done, () => ({ [action]: value ? '1' : '0' }))
    return
  }
  const one = books.length === 1,
    first = books[0]
  const p = panel(
    one ? '管理书籍' : '整理 ' + books.length + ' 本书',
    (one
      ? '<label>书名<input name="title" required maxlength="160"></label><label>作者<input name="author" maxlength="120"></label>'
      : '<p class="muted">空白项保持原样。填写系列后，按当前书架顺序编号。</p>') +
      (one && typeof first.description === 'string'
        ? '<label>简介<textarea name="description" maxlength="4000" rows="3" placeholder="写下故事简介或推荐理由"></textarea></label>'
        : '') +
      '<label>' +
      (multiGroup ? '加入分组' : '分组') +
      '<input name="group" list="groups" maxlength="120" placeholder="输入或选择分组"></label><datalist id="groups"></datalist>' +
      '<label>系列<input name="series" list="seriesList" maxlength="120" placeholder="例如，雾港"></label><datalist id="seriesList"></datalist>' +
      '<label>卷序<input name="volume" type="number" min="0" max="1000000"></label>' +
      '<label>置顶<select name="pinned"><option value="keep">保持原样</option><option value="1">置顶</option><option value="0">不置顶</option></select></label>' +
      '<label>书架<select name="hidden"><option value="keep">保持原样</option><option value="0">显示</option><option value="1">移至已隐藏</option></select></label>' +
      '<p class="muted">隐藏会保留进度、台本和录音。可在书架筛选「已隐藏」恢复。</p>',
  )
  const edits = multiGroup
    ? membershipFields(p, books, groupNames(allBooks, updates?.groups))
    : null
  if (!multiGroup)
    for (const name of groupNames(allBooks)) p.get('#groups').append(new Option(name, name))
  for (const name of new Set(allBooks.map((b) => b.series).filter(Boolean)))
    p.get('#seriesList').append(new Option(name, name))
  if (p.get('[name=description]')) p.get('[name=description]').value = first.description
  if (one)
    for (const field of [
      'title',
      'author',
      'series',
      'volume',
      'pinned',
      'hidden',
      ...(multiGroup ? [] : ['group']),
    ])
      p.get('[name=' + field + ']').value = ['hidden', 'pinned'].includes(field)
        ? Number(Boolean(first[field]))
        : (first[field] ?? '')
  if (one && updates?.refresh) editionOptions(p, first, updates)
  if (one && updates?.guard) {
    const tools = document.createElement('div')
    tools.className = 'editionActions bookShortcuts'
    const fields = () => JSON.stringify([...new FormData(p.get('form'))])
    const initial = fields()
    if (updates.openAt)
      mountBookOverview(p, first, updates, () => {
        if (fields() === initial) return true
        p.error('资料尚未保存，请先保存本次修改。')
        return false
      })
    for (const [caption, fn] of [
      ['角色与读音', updates.openCast],
      ['连播设置', updates.openListening],
      ['系列详情', first.series && updates.showFolder],
      ['净化规则', (book) => rulePanel(book, updates)],
      [
        '重新分章',
        (first.format.startsWith('TXT') || first.format === '粘贴文本') &&
          ((book) => refinePanel(book, updates)),
      ],
      ['移出书架', updates.remove],
    ]) {
      if (!fn) continue
      const shortcut = textButton(
        caption,
        updates.guard(() => {
          if (fields() !== initial) return p.error('资料尚未保存，请先保存本次修改。')
          p.close()
          return fn(first)
        }),
      )
      if (fn === updates.remove) shortcut.className = 'removeBook'
      tools.append(shortcut)
    }
    p.get('.panelBody').append(tools)
  }
  saveBooks(p, books, allBooks, done, edits, updates?.editSeries)
}

async function selectArchive(entries) {
  if (!entries.length) throw new Error('压缩包内没有可导入的书籍。')
  const p = panel(
    '从压缩包导入',
    '<div class="lineup"><span class="muted archiveCount" role="status"></span><button type="button" class="archiveToggle"></button></div><div class="castList"></div>',
    '导入所选',
  )
  p.el.classList.add('archivePreview')
  const toggle = p.get('.archiveToggle')
  const checks = []
  const update = () => {
    const count = checks.filter((el) => el.checked).length
    p.get('.archiveCount').textContent = '已选 ' + count + ' / ' + checks.length + ' 本'
    p.get('.submit').textContent = '导入 ' + count + ' 本'
    p.get('.submit').disabled = !count
    toggle.textContent = checks.every((el) => el.checked) ? '全部取消' : '全选'
  }
  toggle.onclick = () => {
    const target = !checks.every((el) => el.checked)
    for (const input of checks) input.checked = target
    update()
  }
  for (const [index, title] of entries.entries()) {
    const label = document.createElement('label')
    const input = document.createElement('input')
    input.type = 'checkbox'
    input.checked = true
    input.value = index
    input.onchange = update
    checks.push(input)
    const name = document.createElement('span')
    name.textContent = title
    label.append(name, input)
    p.get('.castList').append(label)
  }
  update()
  return new Promise((resolve) => {
    p.el.addEventListener('close', () => resolve(null))
    p.submit(() => {
      const ids = Array.from(p.el.querySelectorAll('input:checked'), (el) => Number(el.value))
      if (!ids.length) throw new Error('请至少选择一本书。')
      resolve(ids)
    })
  })
}
export function importTools({ prefs, savePrefs, guard, notify, refresh, open, editSeries }) {
  let busy = false
  async function addGroup(ids, name) {
    if (!name || !ids.size) return
    const { books } = await call('library')
    const changes = []
    for (const book of books) {
      if (!ids.has(book.id)) continue
      const patch = membershipPatch(book, { add: name })
      if (Object.keys(patch).length) changes.push({ book: book.id, ...patch })
    }
    for (let i = 0; i < changes.length; i += 500)
      await call('shelfEdit', { changes: changes.slice(i, i + 500) })
  }
  async function batch(folder, files, { group, remember, force, last } = {}) {
    if (busy) return
    busy = true
    let cancelled = false
    let paused = false,
      resume
    const p = panel(
      '导入本地书籍',
      '<p class="batchStatus muted">正在选择文件…</p><progress max="1" value="0"></progress><div class="importErrors"></div>',
      '停止导入',
    )
    const status = p.get('.batchStatus'),
      progress = p.get('progress')
    const pause = textButton('暂停导入', () => {
      paused = !paused
      pause.textContent = paused ? '继续导入' : '暂停导入'
      if (paused) status.textContent = '当前文件处理完成后暂停…'
      else resume?.()
    })
    pause.className = 'pauseImport'
    pause.hidden = true
    p.get('.submit').before(pause)
    const cancel = () => {
      cancelled = true
      resume?.()
      call('endImport').catch(() => {})
    }
    p.submit(cancel)
    p.el.oncancel = cancel
    p.get('.dismiss').onclick = () => {
      cancel()
      p.close()
    }
    p.get('.cancelPanel').hidden = true
    const errorList = p.get('.importErrors')
    let success = 0,
      duplicate = 0,
      unchanged = 0,
      failed = 0,
      single
    function error(message) {
      if (++failed > 30) return
      const line = document.createElement('p')
      line.textContent = message
      errorList.append(line)
    }
    try {
      status.textContent = folder ? '正在扫描文件夹…' : '请选择书籍…'
      const batch = files
        ? await window.tingmo.dropBooks(files)
        : await call('chooseBooks', { folder, remember, last })
      if (!batch || cancelled) {
        p.close()
        return
      }
      const { files: items, token } = batch
      const known = new Map((await call('library')).books.map((b) => [b.id, b]))
      const scanned = []
      const grouped = new Set()
      for (const failure of batch.failures) error(failure + ' · 无法读取')
      progress.max = Math.max(1, items.length)
      pause.hidden = items.length < 2
      for (const [index, file] of items.entries()) {
        if (paused && !cancelled) {
          status.textContent = '已暂停 · 完成 ' + index + ' / ' + items.length + ' 份文件'
          await new Promise((done) => {
            resume = done
          })
          resume = null
        }
        if (cancelled) break
        if (index === items.length - 1) pause.hidden = true
        status.textContent = index + 1 + ' / ' + items.length + '　' + file.name
        try {
          let selected
          if (items.length === 1 && !folder && /\.zip$/i.test(file.name)) {
            const { entries } = await call('archiveContents', { token, index })
            if (cancelled) return
            selected = await selectArchive(entries)
            if (selected === null) {
              p.close()
              return
            }
          }
          const result = await call('importNext', {
            token,
            index,
            selected,
            force,
            encoding: prefs.encoding || '自动',
          })
          if (result.unchanged) unchanged++
          for (const failure of result.failures || []) error(failure.name + ' · ' + failure.error)
          for (const entry of result.entries || [result]) {
            const { id } = entry
            if (group) grouped.add(id)
            const old = known.get(id)
            if (old) duplicate++
            else success++
            known.set(id, folder && old ? old : { id })
            single = { id }
            if (!result.unchanged) clearArt(single)
            if (prefs.autoSeries) scanned.push({ ...file, ...entry })
            if (!folder && old?.hidden) await call('updateBook', { book: id, hidden: false })
          }
        } catch (e) {
          error(file.name + ' · ' + e.message)
        }
        progress.value = index + 1
      }
      if (grouped.size) {
        try {
          await addGroup(grouped, group)
        } catch (e) {
          error('书籍已导入，加入分组未完成。' + e.message)
        }
      }
      if (!cancelled && scanned.length) {
        try {
          const { books } = await call('library')
          const state = await call('workState', { name: 'folders' })
          const plan = groupImported(scanned, books, state)
          if (plan.changes.length) {
            const changes = checkedChanges(books, plan.changes)
            if (editSeries) await editSeries({ ...plan, changes })
            else await call('shelfEdit', { ...plan, changes })
          }
        } catch (e) {
          error('书籍已导入，自动整理系列未完成。' + e.message)
        }
      }
      await refresh(folder && known.get(single?.id)?.hidden ? undefined : single?.id)
      if (cancelled) {
        notify('已停止导入，已完成的书籍保留在书架。')
        return
      }
      if (success + duplicate === 1 && !failed && single && !folder) {
        p.close()
        await open(single)
        return
      }
      status.textContent =
        items.length || failed
          ? '新增 ' +
            success +
            ' 本 · 已在书库 ' +
            duplicate +
            ' 本 · 失败 ' +
            failed +
            ' 项' +
            (unchanged ? ' · 跳过重复解析 ' + unchanged + ' 份' : '')
          : '没有找到支持的书籍。'
      p.get('.submit').textContent = '完成'
      p.submit(() => true)
    } catch (e) {
      p.close()
      throw e
    } finally {
      await call('endImport').catch(() => {})
      busy = false
    }
  }
  q('.import').onclick = guard(() => batch(false))
  q('.moreImport').onclick = () => {
    const p = panel(
      '导入书籍',
      '<section class="importDrop"><strong>拖入书籍文件，或从本机选择</strong><button class="folderImport" type="button">扫描文件夹</button><small class="muted">TXT、EPUB、DOCX、网页、FB2、MOBI、AZW3、UMD、ZIP</small></section>' +
        '<div class="importFields"><label>TXT 编码<select class="encoding"></select></label></div>' +
        '<div class="importPaste"><strong>粘贴正文</strong></div><label>标题<input name="title" maxlength="160" placeholder="留空使用「未命名」"></label><textarea name="text" rows="4" required placeholder="在这里粘贴正文"></textarea><label>导入后打开原文直读<input type="checkbox" name="direct"></label>',
      '导入粘贴的正文',
    )
    p.el.classList.add('importBooks')
    const paste = p.get('[name=text]')
    const ready = () => {
      p.get('.submit').disabled = !paste.value.trim()
    }
    paste.addEventListener('input', ready)
    ready()
    const encoding = p.get('.encoding')
    const grouping = document.createElement('label')
    grouping.textContent = '本次加入分组'
    const group = document.createElement('select')
    group.className = 'importGroup'
    group.add(new Option('不更改分组', ''))
    grouping.append(group)
    encoding.closest('label').after(grouping)
    const scans = document.createElement('div')
    scans.className = 'folderOptions'
    scans.innerHTML =
      '<label>强制重扫所有文件<input type="checkbox" class="forceScan"></label><label hidden>记住此文件夹<input type="checkbox" class="rememberScan"></label><small class="muted">包含子目录，按正文去重，保留进度和录音。默认跳过未变文件，ZIP 除外。目录仅记在本机，手动扫描时使用。</small><div class="editionActions scanAgain" hidden></div>'
    const force = scans.querySelector('.forceScan')
    const remember = scans.querySelector('.rememberScan')
    const again = scans.querySelector('.scanAgain')
    const scan = (last) => {
      p.close()
      return batch(true, null, {
        group: group.value,
        force: force.checked,
        remember: !last && remember.checked,
        last,
      })
    }
    guard(async () => {
      const library = await call('library')
      for (const name of groupNames(library.books, library.groups))
        group.add(new Option(name, name))
      const status = await call('chooseBooks', { folder: true, last: 'status' })
      if (!p.el.open || !status) return
      remember.closest('label').hidden = !status.secure
      if (!status.remembered) return
      const repeat = textButton(
        status.name ? '再次扫描 · ' + status.name : '上次目录不可用',
        guard(() => scan('scan')),
      )
      repeat.disabled = !status.name
      repeat.className = 'scanLast'
      const forget = textButton(
        '忘记目录',
        guard(async () => {
          await call('chooseBooks', { folder: true, last: 'forget' })
          again.hidden = true
          notify('已忘记扫描目录，未改动书籍或原文件。')
        }),
      )
      forget.className = 'forgetScan'
      again.replaceChildren(repeat, forget)
      again.hidden = false
    })()
    const local = textButton(
      '选择文件',
      guard(() => {
        p.close()
        return batch(false, null, { group: group.value })
      }),
    )
    local.className = 'pickLocalBooks'
    const online = textButton('网络书源与追更', () => {
      p.close()
      q('.openSources').click()
    })
    online.className = 'pickSourceBooks'
    const pickers = document.createElement('div')
    pickers.className = 'editionActions importChoices'
    const folder = p.get('.folderImport')
    folder.before(pickers)
    local.title = '选择一个或多个文件'
    folder.title = '扫描文件夹及子目录'
    pickers.append(local, folder)
    p.get('header h2').after(online)
    p.get('.importFields').after(scans)
    p.el.ondragover = (e) => {
      if (!e.dataTransfer.types.includes('Files')) return
      e.preventDefault()
      e.stopPropagation()
      p.el.classList.add('dropping')
    }
    p.el.ondragleave = (e) => {
      if (!p.el.contains(e.relatedTarget)) p.el.classList.remove('dropping')
    }
    p.el.ondrop = guard(async (e) => {
      if (!e.dataTransfer.files.length) return
      e.preventDefault()
      e.stopPropagation()
      p.el.classList.remove('dropping')
      if (p.get('form').inert) return
      if (p.get('[name=text]').value.trim()) {
        p.error('已有粘贴的正文。请先导入或清空正文，再拖入文件。')
        return
      }
      const files = Array.from(e.dataTransfer.files)
      p.close()
      await batch(false, files, { group: group.value })
    })
    for (const v of textEncodings) encoding.add(new Option(v, v))
    encoding.value = prefs.encoding || '自动'
    encoding.onchange = () => {
      prefs.encoding = encoding.value
      savePrefs()
    }
    p.get('.folderImport').onclick = guard(() => scan())
    p.submit(async ({ title, text, direct }) => {
      if (!text.trim()) throw Error('请粘贴需要导入的正文。')
      if (text.length > 12 * 1024 * 1024) throw Error('粘贴的正文过长，请分卷导入或选择 TXT 文件。')
      const book = await call('importText', { title: title.trim(), text })
      await addGroup(new Set([book.id]), group.value)
      await refresh(book.id)
      p.close()
      await open(book, !!direct)
    })
  }
  const shelf = q('.home')
  document.addEventListener('dragover', (e) => {
    if (!e.dataTransfer.types.includes('Files')) return
    e.preventDefault()
    if (!shelf.hidden) shelf.classList.add('drop')
  })
  document.addEventListener('dragleave', (e) => {
    if (!e.relatedTarget) shelf.classList.remove('drop')
  })
  document.addEventListener(
    'drop',
    guard(async (e) => {
      e.preventDefault()
      shelf.classList.remove('drop')
      if (shelf.hidden || !e.dataTransfer.files.length || q('dialog[open]')) return
      await batch(false, Array.from(e.dataTransfer.files))
    }),
  )
}
