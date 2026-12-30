// An explicit user action retrieves one page. No catalogue query is made while
// opening settings, changing providers, or typing in the search field.
export function voiceFinder({ input, q, status, perform, call, revision, ticket }) {
  const box = q('.service-catalogue')
  box.innerHTML = [
    '<summary>从服务商查找音色</summary>',
    '<div class="service-query"><select aria-label="音色范围"><option value="public">公用音色</option><option value="private">我的音色</option></select>',
    '<input aria-label="音色名称" maxlength="80" placeholder="名称或关键词"><button>查询</button></div>',
    '<div class="service-matches" hidden><select size="4" aria-label="音色查询结果"></select>',
    '<div><button class="service-more" hidden>下一页</button><button class="service-add">加入音色</button><button class="service-first">设为首选</button></div></div>',
  ].join('')
  const query = q('.service-query input'),
    type = q('.service-query select')
  const results = q('.service-matches select')
  const more = q('.service-more'),
    add = q('.service-add'),
    first = q('.service-first')
  let cursor = ''
  function clear() {
    cursor = ''
    results.replaceChildren()
    q('.service-matches').hidden = true
  }
  function reset(protocol) {
    clear()
    box.open = false
    box.hidden = protocol !== 'fish'
    query.value = ''
    type.value = 'public'
    q('.service-query button').textContent = '查询 Fish'
  }
  async function search(page) {
    const params = {
      protocol: input('protocol').value,
      key: input('credential').value.trim(),
      ticket: ticket(),
      clear: input('clear').checked,
      revision: revision(),
      personal: type.value === 'private',
      query: query.value.trim(),
      cursor: page,
    }
    status('正在查询音色…')
    const { voices, next } = await call('voices', params)
    cursor = next
    results.replaceChildren(
      ...voices.map(({ id, name }) => new Option(name === id ? id : name + ' · ' + id, id)),
    )
    if (voices.length) results.selectedIndex = 0
    q('.service-matches').hidden = false
    more.hidden = !next
    add.disabled = first.disabled = !voices.length
    status(
      voices.length
        ? '本页 ' + voices.length + ' 个音色。加入后保存，便可为角色选用。'
        : '本页没有匹配的可用音色。',
    )
    box.scrollIntoView({ block: 'nearest' })
  }
  q('.service-query button').onclick = perform(() => search(''))
  more.onclick = perform(() => search(cursor))
  query.oninput = clear
  type.onchange = clear
  input('credential').oninput = clear
  input('clear').addEventListener('change', clear)
  function select(preferred) {
    if (input('protocol').value !== 'fish' || !results.value) return
    const voices = input('voices')
    const ids = [
      ...new Set(
        voices.value
          .split(/[,，\n]/)
          .map((v) => v.trim())
          .filter(Boolean),
      ),
    ]
    const id = results.value
    const index = ids.findIndex((v) => v.toLowerCase() === id.toLowerCase())
    if (index < 0 && ids.length >= 150) return status('最多同时使用 150 个音色。', true)
    if (index >= 0 && !preferred) return status('当前音色已在列表中。')
    if (preferred) ids.unshift(index < 0 ? id : ids.splice(index, 1)[0])
    else ids.push(id)
    voices.value = ids.join(', ')
    voices.dispatchEvent(new Event('input', { bubbles: true }))
    status((preferred ? '已设为 Fish 首选音色。' : '已加入音色。') + '点击「保存」后生效。')
  }
  add.onclick = () => select(false)
  first.onclick = () => select(true)
  return reset
}
