import { panel, textButton } from './dialog.mjs'

export function groupsOf(book) {
  if (Array.isArray(book.groups)) return book.groups
  return book.group ? [book.group] : []
}

export function groupNames(books, catalog = []) {
  return [...new Set([...catalog, ...books.flatMap(groupsOf)])]
}

export function matchesBook(book, group, match) {
  if (Boolean(book.hidden) !== (group === 'hidden')) return false
  if (group === 'pinned' && !book.pinned) return false
  const groups = groupsOf(book)
  if (group === 'ungrouped' && groups.length) return false
  if (group.startsWith('g:') && !groups.includes(group.slice(2))) return false
  if (group.startsWith('s:') && book.series !== group.slice(2)) return false
  return (
    !match ||
    [book.title, book.author, book.series, ...groups].some((v) =>
      v?.toLocaleLowerCase().includes(match),
    )
  )
}

// Preserve the primary label and every unrelated group. The old bridge accepts
// a single name only, so use its existing field on older application builds.
export function membershipPatch(book, { add = '', remove = [], clear = false }) {
  const before = groupsOf(book)
  const name = add.trim()
  let groups = clear ? [] : before.filter((g) => !remove.includes(g))
  if (name && !groups.includes(name)) groups.push(name)
  if (!Array.isArray(book.groups)) return { group: name || groups[0] || '' }
  if (groups.length === before.length && groups.every((g, i) => before[i] === g)) return {}
  return { groups, fromGroups: before }
}

export function batchGroups(names, count) {
  const p = panel(
    '批量分组',
    '<p class="muted">已选 ' +
      count +
      ' 本书，系列和卷序保持不变。</p>' +
      '<label>操作<select name="groupOperation"><option value="add">加入分组</option><option value="remove">移出指定分组</option><option value="clear">移出所有分组</option></select></label>' +
      '<label class="groupField">分组名称<input required name="group" maxlength="120" list="batchGroups" placeholder="输入或选择分组"></label><datalist id="batchGroups"></datalist>' +
      '<p class="muted groupHint"></p>',
  )
  p.el.classList.add('batchGroups')
  for (const name of names) p.get('#batchGroups').append(new Option(name, name))
  const action = p.get('[name=groupOperation]')
  const input = p.get('[name=group]')
  const hints = {
    add: '其他分组会保留。输入新名称即可创建分组。',
    remove: '仅移出指定分组，其他分组会保留。',
    clear: '所选书籍会变为未分组，分组本身与书籍内容都会保留。',
  }
  action.onchange = () => {
    input.disabled = p.get('.groupField').hidden = action.value === 'clear'
    p.get('.groupHint').textContent = hints[action.value]
    p.get('.submit').textContent = action.selectedOptions[0].textContent
  }
  action.onchange()
  return {
    p,
    values({ groupOperation, group }) {
      if (groupOperation === 'clear') return { membership: { clear: true } }
      const name = group.trim()
      if (!name) throw new Error('请输入分组名称。')
      if (groupOperation === 'remove' && !names.includes(name)) throw new Error('请选择已有分组。')
      return { membership: groupOperation === 'remove' ? { remove: [name] } : { add: name } }
    },
  }
}

export function membershipFields(p, books, names) {
  const input = p.get('[name=group]')
  for (const name of names) p.get('#groups').append(new Option(name, name))
  const checks = []
  if (books.length === 1) {
    const current = groupsOf(books[0])
    if (current.length) {
      const list = document.createElement('div')
      list.className = 'membershipList'
      list.setAttribute('role', 'group')
      list.setAttribute('aria-label', '已加入的分组，取消勾选即可移出')
      for (const name of current) {
        const label = document.createElement('label')
        const checkbox = document.createElement('input')
        checkbox.type = 'checkbox'
        checkbox.name = 'membership'
        checkbox.checked = true
        checkbox.value = name
        checks.push(checkbox)
        label.append(checkbox, name)
        label.title = '取消勾选可移出「' + name + '」'
        list.append(label)
      }
      input.closest('label').before(list)
    }
  }
  return (values) => {
    const { group, ...rest } = values
    const remove = checks.filter((box) => !box.checked).map((box) => box.value)
    return { ...rest, membership: { add: group, remove } }
  }
}

export function groupManager(names, books, changed) {
  const p = panel(
    '管理分组',
    '<label>新分组<input name="group" required maxlength="120" placeholder="输入分组名称"></label>' +
      '<div class="groupCatalog"></div><p class="muted">每本书可以加入多个分组。在书架多选后可批量加入或移出。</p>',
    '创建分组',
  )
  p.el.classList.add('groupManager')
  const counts = new Map()
  for (const book of books)
    for (const name of groupsOf(book)) counts.set(name, (counts.get(name) || 0) + 1)
  const commit = async (args) => {
    await window.tingmo.call('shelfEdit', args)
    await changed(args)
    p.close()
  }
  const list = p.get('.groupCatalog')
  for (const name of names) {
    const row = document.createElement('div')
    const title = document.createElement('span')
    title.title = title.textContent = name
    const count = document.createElement('small')
    count.textContent = (counts.get(name) || 0) + ' 本'
    const rename = textButton('重命名', () => {
      const view = panel(
        '重命名分组',
        '<label>分组名<input name="to" required maxlength="120"></label>',
      )
      view.el.classList.add('renameGroup')
      view.get('[name=to]').value = name
      view.submit(({ to }) => commit({ groupAction: 'rename', name, to }))
    })
    const remove = textButton('删除', () => {
      const view = panel('删除分组？', '<p></p>', '删除分组')
      view.el.classList.add('deleteGroup')
      view.get('p').textContent =
        '删除「' +
        name +
        '」的分组记录。组内的 ' +
        (counts.get(name) || 0) +
        ' 本书、录音和其他分组都会保留。'
      view.submit(() => commit({ groupAction: 'remove', name }))
    })
    row.append(title, count, rename, remove)
    list.append(row)
  }
  if (!names.length) list.textContent = '暂无自建分组'
  p.submit(({ group }) => commit({ groupAction: 'create', name: group }))
}
