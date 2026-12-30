import { panel, textButton } from './dialog.mjs'

// Keep the original query for SQL/Kotlin and DOM offsets. Lowercasing can
// expand a single character (e.g. dotted I) and change the highlighted range.
export function searchTerm(text) {
  const input = text.trim()
  const end = /[\uD800-\uDBFF]/.test(input[255] || '') ? 255 : 256
  return input.slice(0, end)
}

export function matchedExcerpt(label, query) {
  const term = query.trim().replaceAll('\n', ' ')
  if (!term) return [label]
  const result = new RegExp(term.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'iu').exec(label)
  if (!result) return [label]
  return [label.slice(0, result.index), result[0], label.slice(result.index + result[0].length)]
}

export function searchResult(button, item, query) {
  const label = document.createElement('span')
  const head = document.createElement('small')
  head.textContent = '第 ' + item.chapter + ' 章 · ' + item.title
  const [before, match, after] = matchedExcerpt(item.label, query)
  label.append(head, before)
  if (match) {
    const emphasis = document.createElement('mark')
    emphasis.textContent = match
    label.append(emphasis, after)
  }
  button.classList.add('textResult')
  button.replaceChildren(label)
}

export function bookmarkRow(button, item, update, guard) {
  function edit() {
    const p = panel(
      '书签笔记',
      '<p class="quote muted"></p><label>笔记<textarea name="note" maxlength="1000" rows="5" placeholder="写下想法"></textarea></label>',
    )
    p.get('.quote').textContent = item.label
    p.get('textarea').value = item.note || ''
    p.submit(({ note }) => update(true, note))
  }
  const row = document.createElement('div')
  row.className = 'readerBookmark'
  button.title = '点击跳转，右键编辑笔记'
  button.oncontextmenu = (e) => {
    e.preventDefault()
    edit()
  }
  const change = textButton('编辑', edit)
  const remove = textButton(
    '删除',
    guard(() => update(false)),
  )
  for (const action of [change, remove])
    action.setAttribute('aria-label', action.textContent + '书签 · ' + item.label)
  row.append(button, change, remove)
  return row
}
