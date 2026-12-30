import { readRecording } from './services-reference.mjs'

const words = {
  ACTIVE: '可用',
  PENDING: '排队中',
  PROCESSING: '处理中',
  FAILED: '创建失败',
  UNKNOWN: '待核对',
  UNAVAILABLE: '本次未找到',
}

const maxBytes = 256 * 1024
export function readVoiceList(raw, ids) {
  if (
    typeof raw !== 'string' ||
    raw.length > maxBytes ||
    new TextEncoder().encode(raw).length > maxBytes
  )
    throw new Error('清单文件不能超过 256 KB。')
  let data
  try {
    data = JSON.parse(raw.trim())
  } catch {
    throw new Error('请使用 JSON 对象，每个角色名对应一个完整的音色 ID。')
  }
  if (!data || typeof data !== 'object' || Array.isArray(data))
    throw new Error('请使用角色名与音色 ID 对应的 JSON 对象。')
  const entries = Object.entries(data)
  if (!entries.length || entries.length > ids.size)
    throw new Error('清单为空或音色数量超出当前账号的音色库。')
  const names = new Set(),
    result = new Map()
  for (const [role, value] of entries) {
    const name = role.trim()
    const id = typeof value === 'string' && value.trim()
    if (
      !name ||
      name.length > 50 ||
      !name.isWellFormed() ||
      /[\p{Cc}]|:\/\/|sk-|bearer\s|[a-z]:[\\/]|\\\\/iu.test(name)
    )
      throw new Error('角色名须为 1 至 50 字，不能包含控制字符、网址、文件路径或密钥。')
    if (!id || !ids.has(id)) throw new Error('清单包含未找到的完整 ID，请核对账号并刷新私有音色。')
    if (result.has(id)) throw new Error('清单中有重复音色 ID。')
    if (names.has(name)) throw new Error('清单中有重复角色名。')
    names.add(name)
    result.set(id, name)
  }
  // JSON.parse keeps only the last occurrence of a repeated property. Every
  // valid entry above has two strings, so extra tokens mean a lost property.
  if (raw.match(/"(?:[^"\\]|\\.)*"/g)?.length !== 2 * entries.length)
    throw new Error('清单中有重复角色名。')
  return result
}

export function voiceIndex(books, casting, routes, voices) {
  const scopes = new Set(routes.map((r) => [r.id, r.scope].join('/')))
  const known = new Set(voices.map((v) => v.id))
  const index = new Map()
  if (!scopes.size) return index
  const byId = new Map(),
    bySeries = new Map()
  for (const book of books) {
    byId.set(book.id, book)
    if (!book.series) continue
    if (!bySeries.has(book.series)) bySeries.set(book.series, [])
    bySeries.get(book.series).push(book)
  }
  for (const actor of [...(casting.bindings || []), ...(casting.profiles || [])]) {
    const titles = actor.book ? [byId.get(actor.book)].filter(Boolean) : bySeries.get(actor.series)
    if (!titles?.length || typeof actor.role !== 'string') continue
    for (const choice of [
      actor,
      ...(actor.voiceRoutes || []),
      ...(actor.reader ? [actor.reader] : []),
    ]) {
      if (typeof choice.voice !== 'string' || !choice.voice.startsWith('在线 · ')) continue
      const id = choice.voice.slice(5)
      if (!known.has(id)) continue
      // Legacy local entries can pre-date route scopes. Only match a
      // complete ID in the current account and never infer an ID by name.
      if (
        (choice.profileId || choice.routeScope) &&
        !scopes.has([choice.profileId || '', choice.routeScope].join('/'))
      )
        continue
      if (!index.has(id)) index.set(id, { roles: new Set(), books: new Set() })
      const row = index.get(id)
      row.roles.add(actor.role)
      for (const alias of actor.aliases || []) row.roles.add(alias)
      for (const book of titles) {
        row.books.add(book.title)
        if (book.series) row.books.add(book.series)
      }
    }
  }
  return index
}
function info(voice, index, name) {
  const item = index.get(voice.id)
  const roles = [...(item?.roles || [])],
    titles = [...(item?.books || [])]
  const title = name || (voice.name.startsWith('私有音色 · ') && roles[0]) || voice.name
  const context = [...roles.filter((s) => s !== title).slice(0, 2), ...titles.slice(0, 2)].join(
    ' · ',
  )
  const search = [name, voice.name, voice.id, ...roles, ...titles].join(' ').toLowerCase()
  return { title, context, search }
}

export function keptVoices(voices, checked, names) {
  return voices
    .filter((v) => checked.has(v.id))
    .map(({ id }) => ({
      id,
      ...(names.has(id) ? { name: names.get(id) } : {}),
    }))
}

function organizeDialog({ dialog, ask, invoke, current, index, saved }) {
  const { el, q, perform, status } = dialog('批量整理')
  const { organization, voices } = current
  const ids = new Set(voices.map((v) => v.id))
  el.classList.add('service-moss', 'moss-organizer')
  q('section').innerHTML = [
    '<small class="moss-notice">勾选要保留的音色。确认后，其余音色移到「已移除」，以后可恢复。云端音色、已有绑定和录音不变。</small>',
    '<details class="moss-import"><summary>导入角色清单</summary>',
    '<small>选择 JSON 文件或粘贴内容。完整 ID 只在本机匹配当前账号。匹配后仍可调整勾选，保留项的角色名会设为本机显示名。</small>',
    '<textarea aria-label="角色清单内容" maxlength="65536" rows="3" spellcheck="false"></textarea>',
    '<input type="file" hidden accept=".json,.txt,application/json,text/plain">',
    '<div class="service-pair"><button class="moss-json">选择清单文件</button><button class="moss-match">匹配音色</button></div></details>',
    '<div class="moss-filter"><input type="search" aria-label="搜索整理列表" placeholder="角色、书名、系列、名称或 ID"><button class="moss-select">全选匹配</button><button class="moss-clear">取消匹配</button></div>',
    '<div class="moss-checklist" role="group" aria-label="勾选要保留的音色"></div>',
    '<button class="moss-more" hidden>显示更多</button><small class="moss-summary"></small>',
  ].join('')
  q('footer').innerHTML =
    '<button class="moss-cancel">取消</button><button class="service-primary">保留所选</button>'
  const input = q('textarea')
  input.placeholder = '{"许舟":"音色的完整ID","旁白":"另一个音色的完整ID"}'
  const file = q('input[type=file]'),
    search = q('input[type=search]')
  const list = q('.moss-checklist'),
    submit = q('.service-primary')
  const close = () => {
    if (!el.hasAttribute('aria-busy')) el.close()
  }
  q('header button').onclick = q('.moss-cancel').onclick = close
  el.addEventListener('cancel', (event) => {
    if (el.hasAttribute('aria-busy')) event.preventDefault()
  })
  let names = new Map(),
    checked = new Set(),
    matches = [],
    limit = 80
  function summary() {
    const hidden = voices.filter((v) => !v.hidden && !checked.has(v.id)).length
    const restored = voices.filter((v) => v.hidden && checked.has(v.id)).length
    const renamed = voices.filter(
      (v) => checked.has(v.id) && names.has(v.id) && names.get(v.id) !== v.name,
    ).length
    const detail = '移除 ' + hidden + ' 个，恢复 ' + restored + ' 个，改名 ' + renamed + ' 个。'
    submit.disabled = !checked.size
    submit.textContent = '保留所选 · ' + checked.size + '/' + voices.length
    q('.moss-summary').textContent = '匹配 ' + matches.length + ' 个。' + detail
    return detail
  }
  function render(append = false) {
    const term = search.value.trim().toLowerCase()
    if (!append) {
      limit = 80
      list.replaceChildren()
      list.scrollTop = 0
      matches = voices.filter((v) => !term || info(v, index, names.get(v.id)).search.includes(term))
    }
    const fragment = document.createDocumentFragment()
    for (const voice of matches.slice(list.childElementCount, limit)) {
      const { id } = voice
      const { title, context } = info(voice, index, names.get(id))
      const row = document.createElement('label')
      row.className = 'service-toggle'
      const box = document.createElement('input')
      box.type = 'checkbox'
      box.checked = checked.has(id)
      box.onchange = () => {
        if (box.checked) checked.add(id)
        else checked.delete(id)
        summary()
      }
      const text = document.createElement('span'),
        detail = document.createElement('small')
      text.textContent = title + (voice.hidden ? ' · 已移除' : '')
      detail.textContent = [
        context,
        names.has(id) && voice.name !== title ? '原名 ' + voice.name : '',
        id,
      ]
        .filter(Boolean)
        .join(' · ')
      text.append(detail)
      row.append(box, text)
      fragment.append(row)
    }
    list.append(fragment)
    q('.moss-more').hidden = limit >= matches.length
    q('.moss-select').disabled = q('.moss-clear').disabled = !matches.length
    summary()
  }
  search.oninput = () => render()
  q('.moss-more').onclick = () => {
    limit += 80
    render(true)
  }
  for (const on of [true, false])
    q(on ? '.moss-select' : '.moss-clear').onclick = () => {
      for (const { id } of matches) {
        if (on) checked.add(id)
        else checked.delete(id)
      }
      render()
    }
  function match(raw) {
    names = readVoiceList(raw, ids)
    checked = new Set(names.keys())
    search.value = input.value = ''
    q('.moss-import').open = false
    status('已在本机匹配 ' + names.size + ' 个音色，核对后再保存。')
    render()
  }
  q('.moss-match').onclick = perform(async () => match(input.value))
  q('.moss-json').onclick = () => file.click()
  file.onchange = perform(async () => {
    const chosen = file.files?.[0]
    file.value = ''
    if (!chosen) return
    if (chosen.size > maxBytes) throw new Error('清单文件不能超过 256 KB。')
    let raw
    try {
      raw = new TextDecoder('utf-8', { fatal: true }).decode(await chosen.arrayBuffer())
    } catch {
      throw new Error('无法读取清单，请选择 UTF-8 编码的 JSON 文件。')
    }
    match(raw)
  })
  submit.onclick = perform(async () => {
    const keep = keptVoices(voices, checked, names)
    if (!keep.length) throw new Error('请先勾选要保留的音色。')
    const labels = voices
      .filter((v) => checked.has(v.id))
      .slice(0, 6)
      .map((v) => info(v, index, names.get(v.id)).title)
      .join('、')
    if (
      !(await ask(
        '仅保留 ' + keep.length + ' 个音色？',
        '保留「' +
          labels +
          (keep.length > 6 ? '…' : '') +
          '」。' +
          summary() +
          '只改当前账号在听墨中的列表。之后新增的音色正常显示。',
        '确认整理',
      ))
    )
      return
    const next = await invoke('mossOrganize', { organization, keep, confirmed: true })
    saved(next)
    el.close()
  })
  render()
  el.showModal()
}

export function mossStudio({
  dialog,
  ask,
  call,
  yuan,
  refresh,
  credentials,
  available,
  addVoice,
  state,
  designPrice,
  model,
  speechPrice,
  name = '',
  brief = '',
  examples = [],
  actor = false,
  afterClose,
  initialClip,
}) {
  const { el, q, perform, status } = dialog(actor ? '为角色选声 · MOSS' : '声音工作室 · MOSS')
  const field = (name) => q('[name=' + name + ']')
  const narrator = !name || name === '旁白'
  let voices = [],
    index = new Map(),
    pending = [],
    mode = '',
    clip,
    url,
    example = 0
  el.classList.add('service-moss')
  q('section').innerHTML = [
    '<div class="service-mode"><button data-mode="library">私有音色</button><button data-mode="design">设计音色</button><button data-mode="register">注册录音</button></div>',
    '<small class="moss-notice"></small>',
    '<div data-pane="library">',
    '<div class="moss-pending"></div>',
    '<div class="moss-filter"><input name="search" type="search" aria-label="查找私有音色" placeholder="角色、书名、系列、名称或 ID"><select name="scope" aria-label="音色范围"><option value="all">常用</option><option value="hidden">已移除</option></select><button class="moss-sync">刷新私有音色</button></div>',
    '<select aria-label="私有音色" name="private" size="6" multiple></select>',
    '<small class="moss-current"></small>',
    '<div class="moss-manage"><input name="label" aria-label="本机音色名称" maxlength="50" placeholder="本机音色名称"><button class="moss-rename">改名</button><button class="moss-hide">移除</button></div>',
    '<div class="moss-actions"><small>按住 Ctrl 或 Shift 可多选。改名、移除和恢复只影响本机列表。</small><button class="moss-organize">批量整理</button></div>',
    '</div>',
    '<div data-pane="design" hidden>',
    '<label>音色名称 · 仅在本机显示<input name="name" maxlength="50" placeholder="保存时必填"></label>',
    '<label>声音描述<textarea name="brief" rows="3" maxlength="800"></textarea></label>',
    '<label>试听文本<textarea rows="2" name="sample" maxlength="300"></textarea></label>',
    '<button class="moss-example" hidden>填入本书台词</button>',
    '<div class="service-pair"><label>设计单价（元／万字符）<input name="price" type="number" step="any" min="0" max="1000000" value="0.20"></label><small class="moss-estimate"></small></div>',
    '<small>MOSS Voice Design 2.0 会接收描述和试听词。每次生成单独计费。试听后再生成，声音可能变化。若要保留同一次生成的音色，请直接选「生成并保存」。</small>',
    '</div>',
    '<div data-pane="register" hidden>',
    '<small>请选择本人或已获授权的清晰独白。支持 WAV、MP3、FLAC、M4A，单段最多 30 秒、10 MB。</small>',
    '<input type="file" accept=".wav,.mp3,.flac,.m4a" hidden><button class="moss-pick">选择本机录音</button>',
    '<div class="moss-local" hidden><audio controls aria-label="试听待注册录音"></audio><button class="moss-remove">移除</button></div>',
    '<small>在本机转为单声道 WAV，不上传原文件名和标签。关闭后清空本次录音。</small>',
    '<div class="service-pair"><label>云端音色名称 · 可选<input name="title" maxlength="50"></label><label>注册费用（元／次）<input name="amount" type="number" step="any" min="0" max="1000000" placeholder="按账户报价，免费填 0"></label></div>',
    '<label class="service-clear"><input type="checkbox" name="rights">我已获授权将这段录音上传至 MOSS 并注册私有音色</label>',
    '</div>',
    '<audio class="moss-player" controls hidden aria-label="试听声音"></audio>',
  ].join('')
  q('footer').innerHTML = [
    '<button class="moss-back">返回</button>',
    '<button class="moss-listen">试听</button><button class="moss-use service-primary"></button>',
    '<button class="moss-preview">仅生成试听</button><button class="moss-create service-primary">生成并保存</button>',
    '<button class="moss-register service-primary">上传并注册私有音色</button>',
  ].join('')
  q('.moss-use').textContent = actor ? '为角色选用' : initialClip ? '完成' : '设为首选音色'
  field('name').value = field('title').value = name.slice(0, 50)
  field('brief').value = (
    brief ||
    (narrator
      ? '从容温暖的成年旁白，标准普通话，吐字清晰，语速适中，留白自然。'
      : '日常对话感，标准普通话，吐字清晰，语气放松，节奏有轻重。')
  ).slice(0, 800)
  field('sample').value = narrator
    ? '傍晚，路灯一盏盏亮起来。远处的站台上，列车缓缓驶进了车站。'
    : '雨已经停了，我们一起出门走走吧。小路尽头有一家新开的书店。'
  const local = q('.moss-local audio'),
    player = q('.moss-player')
  field('price').value = designPrice
  const close = () => {
    if (!el.hasAttribute('aria-busy')) el.close()
  }
  q('header button').onclick = q('.moss-back').onclick = close
  el.addEventListener('cancel', (e) => {
    if (el.hasAttribute('aria-busy')) e.preventDefault()
  })
  function stop() {
    local.pause()
    player.pause()
  }
  function release(audio) {
    audio.pause()
    if (audio.src) URL.revokeObjectURL(audio.src)
    audio.removeAttribute('src')
  }
  function clearReference() {
    release(local)
    clip = null
    field('rights').checked = false
    q('.moss-local').hidden = true
    q('.moss-pick').textContent = '选择本机录音'
    q('.moss-register').disabled = true
  }
  el.addEventListener(
    'close',
    () => {
      clearReference()
      release(player)
      afterClose?.()
    },
    { once: true },
  )
  async function play(sample) {
    stop()
    release(player)
    player.src = URL.createObjectURL(new Blob([sample.bytes], { type: sample.mime }))
    player.hidden = false
    player.scrollIntoView({ block: 'nearest' })
    try {
      await player.play()
      return true
    } catch (error) {
      status('暂时无法播放，请尝试本机播放控件。', true)
      return error.name !== 'NotSupportedError' && !player.error
    }
  }
  function notice() {
    q('.moss-notice').textContent = available
      ? '今日已预估 ' +
        yuan(state.usage.spend) +
        '，上限' +
        (state.limit ? yuan(state.limit) : '不限') +
        '。请按账户实际报价填写单价，填 0 不计入限额。'
      : '请返回设置填写 MOSS 密钥或关联密钥文件。可在本机选择并试听录音。'
  }
  const invoke = (op, p = {}) => call(op, { ...credentials(), ...p })
  const select = field('private')
  const selected = () => Array.from(select.selectedOptions, (o) => voices[Number(o.value)])
  function updateSelection() {
    const items = selected()
    const one = items.length === 1 ? items[0] : null
    field('label').disabled = q('.moss-rename').disabled = !one
    field('label').value = one ? info(one, index).title.slice(0, 50) : ''
    q('.moss-organize').disabled = !voices.length
    q('.moss-listen').disabled = !one
    q('.moss-use').disabled = !one || one.hidden || one.status !== 'ACTIVE'
    q('.moss-hide').textContent = field('scope').value === 'hidden' ? '恢复' : '移除'
    q('.moss-hide').disabled = !items.length
    q('.moss-current').textContent = one
      ? [info(one, index).context, 'ID · ' + one.id].filter(Boolean).join(' · ')
      : items.length
        ? '已选 ' + items.length + ' 个音色'
        : select.options.length
          ? '选择音色后可试听和整理。'
          : voices.length
            ? '当前没有匹配的音色。'
            : '点击「刷新私有音色」从 MOSS 获取列表。'
  }
  function filter(id) {
    const hidden = field('scope').value === 'hidden'
    const term = field('search').value.trim().toLowerCase()
    const options = []
    for (const [i, v] of voices.entries()) {
      const { title, context, search } = info(v, index)
      if (v.hidden !== hidden || !search.includes(term)) continue
      const option = new Option(
        [title, words[v.status], context].filter(Boolean).join(' · '),
        String(i),
      )
      option.selected = v.id === id
      options.push(option)
    }
    select.replaceChildren(...options)
    if (options.length && select.selectedIndex < 0) select.selectedIndex = 0
    updateSelection()
  }

  function show(data, id) {
    voices = data.voices
    pending = data.pending
    field('scope').options[0].textContent = '常用 ' + voices.filter((v) => !v.hidden).length
    field('scope').options[1].textContent = '已移除 ' + voices.filter((v) => v.hidden).length
    const list = q('.moss-pending')
    list.replaceChildren()
    for (const task of pending) {
      const row = document.createElement('div')
      const msg = document.createElement('small')
      msg.textContent = '「' + task.name + '」创建结果待确认。请先刷新并核对。'
      const resolve = document.createElement('button')
      resolve.textContent = '已核对'
      resolve.onclick = perform(async () => {
        if (
          !(await ask(
            '已核对「' + task.name + '」的创建结果？',
            '此操作只清除本机待核对标记。若云端已有结果，请直接选用，避免重复创建和扣费。',
            '清除标记',
          ))
        )
          return
        show(await invoke('mossResolve', { id: task.id, confirmed: true }))
        status('已清除本次待核对标记。')
      })
      row.append(msg, resolve)
      if (task.forActor) {
        const bind = document.createElement('button')
        bind.textContent = '关联选中音色'
        bind.onclick = perform(async () => {
          const current = selected()
          if (current.length !== 1 || current[0].hidden || current[0].status !== 'ACTIVE')
            throw new Error('请先在私有列表中选中一个可用音色。')
          const voice = current[0]
          if (
            !(await ask(
              '关联已创建的音色？',
              '将「' +
                voice.name +
                '」认作「' +
                task.name +
                '」的创建结果。再次制作时可恢复角色绑定，不会重新购买。',
              '确认关联',
            ))
          )
            return
          show(
            await invoke('mossResolve', { id: task.id, voice: voice.id, confirmed: true }),
            voice.id,
          )
          status('已核对创建结果，继续制作时可恢复绑定。')
        })
        row.append(bind)
      }
      list.append(row)
    }
    filter(id)
  }
  async function readIndex(data) {
    if (!data.searchRoutes.length || !data.voices.length) return new Map()
    try {
      const [library, casting] = await Promise.all([
        window.tingmo.call('library'),
        window.tingmo.call('workState', { name: 'casting' }),
      ])
      return voiceIndex(library.books, casting, data.searchRoutes, data.voices)
    } catch {
      status('暂时无法读取本机绑定，仍可按音色名或 ID 查找。', true)
      return new Map()
    }
  }
  async function reload(id) {
    const current = await invoke('mossList', { context: true })
    index = await readIndex(current)
    show(current, id)
  }
  select.onchange = () => {
    stop()
    player.hidden = true
    updateSelection()
  }
  field('search').oninput = field('scope').onchange = () => {
    stop()
    player.hidden = true
    filter()
  }
  q('.moss-sync').disabled = !available
  q('.moss-sync').onclick = perform(async () => {
    stop()
    status('正在刷新私有音色…')
    const current = selected()[0]?.id
    await invoke('mossSync')
    await reload(current)
    status(
      '已刷新，当前账号有 ' + voices.filter((v) => v.status === 'ACTIVE').length + ' 个可用音色。',
    )
  })
  q('.moss-organize').onclick = perform(async () => {
    stop()
    player.hidden = true
    const current = await invoke('mossOrganizeStart')
    index = await readIndex(current)
    show(current, selected()[0]?.id)
    organizeDialog({
      dialog,
      ask,
      invoke,
      current,
      index,
      saved(next) {
        field('scope').value = 'all'
        field('search').value = ''
        show(next)
        status('已整理当前账号的本机列表，可在「已移除」恢复音色。')
      },
    })
  })
  q('.moss-rename').onclick = perform(async () => {
    const id = selected()[0].id
    show(await invoke('mossEdit', { ids: [id], name: field('label').value.trim() }), id)
    status('已更新本机名称。')
  })
  q('.moss-hide').onclick = perform(async () => {
    const ids = selected().map((v) => v.id)
    const hidden = field('scope').value !== 'hidden'
    if (
      hidden &&
      !(await ask(
        '从常用列表移除 ' + ids.length + ' 个音色？',
        '可在「已移除」恢复。云端音色、现有绑定与录音都会保留。',
        '移除',
      ))
    )
      return
    stop()
    player.hidden = true
    show(await invoke('mossEdit', { ids, hidden, confirmed: true }))
    status(hidden ? '已从本机常用列表移除。' : '已恢复。')
  })
  q('.moss-use').onclick = perform(async () => {
    const [v] = selected()
    if (v && !v.hidden && v.status === 'ACTIVE' && (await addVoice(v.id, v.name)) !== false)
      el.close()
  })

  function pane(value) {
    mode = value
    stop()
    player.hidden = true
    status('')
    for (const node of el.querySelectorAll('[data-pane]')) node.hidden = node.dataset.pane !== mode
    for (const node of el.querySelectorAll('[data-mode]'))
      node.setAttribute('aria-pressed', node.dataset.mode === mode)
    q('.moss-listen').hidden = q('.moss-use').hidden = mode !== 'library'
    q('.moss-preview').hidden = q('.moss-create').hidden = mode !== 'design'
    q('.moss-register').hidden = mode !== 'register'
    q('section').scrollTop = 0
  }
  for (const node of el.querySelectorAll('[data-mode]'))
    node.onclick = () => pane(node.dataset.mode)

  async function submit(options, headline, info, yes) {
    stop()
    const { planId, cost } = await invoke('mossPlan', options)
    try {
      if (
        !(await ask(headline, info + ' 本次预估 ' + yuan(cost) + '，实际以服务商账单为准。', yes))
      )
        return
      status('正在等待 MOSS 返回结果…')
      const result = await invoke('mossSubmit', { planId, confirmed: true })
      if (result.sample) {
        status('试听已生成，可在本机重复播放。')
        await play(result.sample)
      }
      if (result.voice) {
        if (options.mode === 'register') clearReference()
        field('search').value = ''
        field('scope').value = result.voice.hidden ? 'hidden' : 'all'
        pane('library')
        await reload(result.voice.id)
        status('已写入 MOSS 私有音色库。可试听或选用，处理中时请稍后刷新。')
      }
    } catch (e) {
      if (['create', 'register'].includes(options.mode)) {
        await reload().catch(() => {})
        if (pending.length) pane('library')
      }
      throw e
    } finally {
      await call('mossDiscard', { planId }).catch(() => {})
      const next = await refresh().catch(() => null)
      if (next) state = next
      notice()
    }
  }
  q('.moss-listen').onclick = perform(async () => {
    stop()
    const [v] = selected()
    status('正在检查已有样音…')
    const query = { voice: v.id, localRole: actor ? name : '' }
    const sample = await invoke('mossSample', query)
    if (sample) {
      status(sample.local ? '正在试听本机已配短句，未重新合成。' : '正在播放已有样音。')
      if (!(await play(sample)) && !sample.local) {
        const local = await invoke('mossLocalSample', query)
        if (local) {
          status('现有样音无法解码，正在试听本机已配短句。')
          await play(local)
        }
      }
      return
    }
    status('暂无可用样音。')
    if (v.status !== 'ACTIVE' || v.hidden) return
    if (!Number.isFinite(speechPrice)) throw new Error('若需生成试听，请先在语音设置填写合成单价。')
    await submit(
      { mode: 'speak', voice: v.id, price: speechPrice, model },
      '没有可用样音，生成一句试听？',
      '将音色 ID 和「你好，今天的故事从这里开始。」交给 MOSS 合成，本次不会重新设计音色。',
      '生成试听',
    )
  })
  function estimate() {
    const n = Array.from(field('sample').value.trim()).length
    q('.moss-estimate').textContent =
      n + ' 字符 · 每次约 ' + yuan((n * field('price').valueAsNumber) / 10000)
  }
  field('sample').oninput = field('price').oninput = estimate
  estimate()
  q('.moss-example').hidden = !examples.length
  q('.moss-example').onclick = () => {
    field('sample').value = examples[example++ % examples.length].slice(0, 300)
    q('.moss-example').textContent = '换一句本书台词'
    estimate()
    status('已填入本书台词，确认生成后才会发送给 MOSS。')
  }
  for (const save of [true, false]) {
    const button = q(save ? '.moss-create' : '.moss-preview')
    button.disabled = !available
    button.onclick = perform(() =>
      submit(
        {
          mode: save ? 'create' : 'preview',
          price: field('price').valueAsNumber,
          name: field('name').value.trim(),
          brief: field('brief').value.trim().replace(/\r?\n/g, ' '),
          sample: field('sample').value.trim().replace(/\r?\n/g, ' '),
        },
        save ? '生成并保存 MOSS 私有音色？' : '仅生成试听？',
        '将声音描述和试听文本交给 MOSS。' +
          (save
            ? '会直接创建一个私有音色，声音可能与上次试听不同。'
            : '本次不保存音色，之后保存需要重新生成并计费。'),
        save ? '生成并保存' : '生成试听',
      ),
    )
  }
  const file = q('input[type=file]')
  function showClip(bytes) {
    clearReference()
    clip = bytes
    local.src = URL.createObjectURL(new Blob([clip], { type: 'audio/wav' }))
    q('.moss-local').hidden = false
    q('.moss-pick').textContent = '重新选择录音'
    q('.moss-register').disabled = !available
  }
  q('.moss-pick').onclick = () => file.click()
  file.onchange = perform(async () => {
    const [f] = file.files
    file.value = ''
    if (!f) return
    clearReference()
    if (!f.size || f.size > 10000000 || !/\.(wav|mp3|m4a|flac)$/i.test(f.name))
      throw new Error('请选择 10 MB 以内的 WAV、MP3、M4A 或 FLAC 录音。')
    status('正在本机检查录音…')
    showClip(await readRecording(f, new OfflineAudioContext(1, 1, 24000)))
    status('已在本机检查，尚未上传。')
  })
  q('.moss-remove').onclick = () => {
    clearReference()
    status('')
  }
  q('.moss-register').onclick = perform(() =>
    submit(
      {
        mode: 'register',
        name: field('title').value.trim(),
        clip,
        authorized: field('rights').checked,
        price: field('amount').valueAsNumber,
      },
      '上传录音并注册私有音色？',
      'MOSS 将收到你授权的录音和填写的名称，在当前账户注册私有音色，可能占用名额。',
      '确认上传',
    ),
  )
  clearReference()
  notice()
  filter()
  pane(initialClip ? 'register' : actor ? 'design' : 'library')
  if (initialClip) {
    showClip(initialClip)
    status('已载入独立制样候选，尚未上传。请试听并确认使用授权。')
  }
  el.showModal()
  if (available)
    perform(async () => {
      await reload()
      if (pending.length) pane('library')
    })()
}
