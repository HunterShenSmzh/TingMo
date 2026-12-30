// The ID is the stable value stored in scripts and role bindings. Only the
// presentation changes when a private voice is renamed or an account changes.
let directory = new Map()
const bare = (value) => value.replace(/^在线 · /, '')

export function updateVoiceLabels(catalogue) {
  const voices = catalogue?.voices || []
  const seen = new Set(),
    repeated = new Set()
  for (const v of voices) {
    if (seen.has(v.name)) repeated.add(v.name)
    seen.add(v.name)
  }
  directory = new Map(
    voices.map((v) => [
      v.id,
      repeated.has(v.name) ? { ...v, name: v.name + ' · ' + v.id.slice(-6) } : v,
    ]),
  )
}

export function voiceLabel(value) {
  const voice = directory.get(bare(value))
  return voice ? (voice.personal ? '私有 · ' : '公用 · ') + (voice.name || voice.id) : value
}

export function filterVoices(rows, text, kind = '') {
  const term = text.trim().toLowerCase()
  return rows.filter(({ voice, label }) => {
    const id = bare(voice)
    const item = directory.get(id)
    if (kind && (!item || item.personal !== (kind === 'private'))) return false
    return !term || label.toLowerCase().includes(term) || id.toLowerCase().includes(term)
  })
}

// Each actor can have its own picker. Don't materialize the entire cloud
// catalogue for every speaker on every line change.
export function voiceSelect(select, rows, value, lazy = false) {
  const large = rows.length > 100
  function fill(list, current) {
    select.replaceChildren(...list.map((r) => new Option(r.label, r.value)))
    select.value = current
  }
  const wrap = select.parentElement?.classList.contains('voice-select')
    ? select.parentElement
    : null
  select.onfocus = select.onpointerdown = null
  if (!large) {
    if (wrap) wrap.replaceWith(select)
    fill(rows, value)
    return
  }
  if (lazy) {
    fill(
      rows.filter((r) => !r.voice.startsWith('在线 · ') || r.value === value),
      value,
    )
    select.onfocus = select.onpointerdown = () => {
      select.onfocus = select.onpointerdown = null
      fill(rows, select.value)
    }
  } else fill(rows, value)
  const box = wrap || document.createElement('span')
  if (!wrap) {
    box.className = 'voice-select'
    select.replaceWith(box)
    box.append(select, document.createElement('button'))
  }
  const search = box.lastElementChild
  search.type = 'button'
  search.textContent = '查找'
  search.setAttribute('aria-label', '搜索音色')
  search.onclick = (event) => {
    event.preventDefault()
    if (select.disabled) return
    const dialog = document.createElement('dialog')
    dialog.className = 'service-dialog voice-search'
    dialog.setAttribute('aria-label', '搜索音色')
    dialog.innerHTML =
      '<header><h2>选择音色</h2><button aria-label="关闭">×</button></header>' +
      '<section><div class="voice-filters"><input type="search" maxlength="128" aria-label="搜索名称或 ID" placeholder="搜索名称或 ID" autofocus>' +
      '<select aria-label="音色范围"><option value="">全部</option><option value="public">公用</option><option value="private">私有</option></select></div>' +
      '<select size="9" aria-label="匹配的音色"></select><small></small></section>' +
      '<p role="status"></p><footer><button>上一页</button><button>下一页</button><button class="service-primary">使用音色</button></footer>'
    const [close, prev, next, apply] = dialog.querySelectorAll('button')
    const [kind, list] = dialog.querySelectorAll('select')
    const query = dialog.querySelector('input')
    kind.hidden = !directory.size
    const size = 80
    let hits, offset
    function render(start) {
      offset = start
      const page = hits.slice(offset, offset + size)
      fillPage(page)
      prev.disabled = offset === 0
      next.disabled = offset + size >= hits.length
      apply.disabled = !page.length
      dialog.querySelector('[role=status]').textContent = hits.length
        ? offset + 1 + ' – ' + (offset + page.length) + ' / ' + hits.length
        : '没有匹配的音色'
    }
    function fillPage(page) {
      list.replaceChildren(...page.map((r) => new Option(r.label, r.value)))
      if (page.length)
        list.selectedIndex = Math.max(
          0,
          page.findIndex((r) => r.value === select.value),
        )
      list.onchange = () => {
        dialog.querySelector('small').textContent = page[list.selectedIndex]?.voice || ''
      }
      list.onchange()
    }
    function filter() {
      hits = filterVoices(rows, query.value, kind.value)
      render(0)
    }
    query.oninput = kind.onchange = filter
    prev.onclick = () => render(offset - size)
    next.onclick = () => render(offset + size)
    close.onclick = () => dialog.close()
    apply.onclick = list.ondblclick = () => {
      if (list.selectedIndex < 0 || !select.isConnected) return
      const row = hits[offset + list.selectedIndex]
      if (![...select.options].some((o) => o.value === row.value))
        select.add(new Option(row.label, row.value))
      select.value = row.value
      dialog.close()
      select.dispatchEvent(new Event('change', { bubbles: true }))
    }
    dialog.onkeydown = (event) => {
      if (event.key === 'Enter' && (event.target === query || event.target === list)) {
        event.preventDefault()
        apply.click()
      }
    }
    dialog.onclose = () => dialog.remove()
    document.querySelector('#tm-afterglow').append(dialog)
    filter()
    dialog.showModal()
  }
}
