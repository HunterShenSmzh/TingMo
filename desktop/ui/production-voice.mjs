import { voiceLabel, filterVoices } from './voice-labels.mjs'

const pageSize = 48
export function voicePage(rows, chosen, query = '', page = 0, kind = '') {
  const found = filterVoices(rows, query, kind)
  const pages = Math.max(1, Math.ceil(found.length / pageSize))
  const index = Math.min(pages - 1, Math.max(0, page))
  const choices = found.slice(pageSize * index, pageSize * (index + 1))
  const present = choices.some((row) => row.voice === chosen)
  if (chosen && !present) choices.unshift({ voice: chosen, label: '已选 · ' + voiceLabel(chosen) })
  return { choices, page: index, pages, total: found.length }
}

// Keep the actual option values stable across search, paging and label updates.
// Hidden multi-role forms never create the catalogue or its option elements.
export function productionVoice(select, voices, preferred) {
  const label = select.closest('label')
  const tools = document.createElement('div')
  tools.className = 'productionVoice'
  tools.hidden = true
  tools.innerHTML =
    '<input type="search" aria-label="按名称或 ID 搜索音色" placeholder="查找音色名称或 ID"><select aria-label="音色类型"><option value="">全部</option><option value="private">私有</option><option value="public">公用</option></select><button type="button" aria-label="上一页音色">‹</button><small></small><button type="button" aria-label="下一页音色">›</button>'
  label.before(tools)
  const [search, kind, prev, counter, next] = tools.children
  let rows,
    chosen = '',
    current = 0
  function render(page) {
    const found = voicePage(rows, chosen, search.value, page, kind.value)
    current = found.page
    const options = []
    if (!chosen) options.push(new Option('请选择音色', ''))
    for (const { voice, label } of found.choices) {
      const option = new Option(label, voice)
      option.title = voice
      options.push(option)
    }
    select.replaceChildren(...options)
    select.value = chosen
    select.title = chosen
    prev.disabled = current === 0
    next.disabled = current === found.pages - 1
    counter.textContent = found.total
      ? current + 1 + ' / ' + found.pages + ' · ' + found.total + ' 项'
      : '无匹配'
  }
  select.onchange = () => {
    chosen = select.value
    select.title = chosen
  }
  search.oninput = kind.onchange = () => render(0)
  search.onkeydown = (e) => {
    if (e.key === 'Enter') {
      e.preventDefault()
      select.focus()
    }
  }
  prev.onclick = () => render(current - 1)
  next.onclick = () => render(current + 1)
  return (visible) => {
    label.hidden = select.disabled = !visible
    if (visible && !rows) {
      const values = [...new Set(voices())]
      chosen = values.includes(preferred) ? preferred : preferred ? '' : values[0] || ''
      rows = values.map((voice) => ({ voice, label: voiceLabel(voice) }))
      render(0)
    }
    tools.hidden = !visible || rows.length <= pageSize
  }
}
