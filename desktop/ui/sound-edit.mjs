import { icon } from './art.mjs'
import { panel, textButton } from './dialog.mjs'

export const kindNames = { shots: '动作', stings: '情绪', beds: '环境音', music: '配乐' }
const scoreTitle = (item) => item.name || kindNames[item.kind]
const snippet = (cue) => (cue?.text || '').replace(/\s+/gu, ' ').slice(0, 54)
const intro = (asset) =>
  [
    asset.category,
    asset.description || asset.tags?.slice(0, 4).join('、'),
    asset.seconds >= 120 ? '长配乐' : '',
  ]
    .filter(Boolean)
    .join(' · ')
export function soundPosition(event, cue) {
  const n = Math.min(cue.text.length - 1, Math.round(cue.text.length * event.fraction))
  return (
    (n > 0 ? '第 ' + (n + 1) + ' 字' : '句首') +
    (event.offset ? ' · ' + (event.offset > 0 ? '+' : '') + event.offset + ' ms' : '')
  )
}

export function searchSounds(assets, kind, query) {
  const terms = query.normalize('NFKC').toLowerCase().trim().split(/\s+/u)
  return assets.filter((asset) => {
    if (kind && asset.kind !== kind) return false
    const index = [
      asset.name,
      asset.category,
      asset.description,
      ...(asset.tags || []),
      asset.seconds >= 120 ? '长配乐' : '',
    ]
      .join(' ')
      .normalize('NFKC')
      .toLowerCase()
    return terms.every((t) => index.includes(t))
  })
}
function row(title, detail, click) {
  const button = textButton('', click)
  const bold = document.createElement('strong'),
    hint = document.createElement('small')
  bold.textContent = title
  hint.textContent = detail
  button.append(bold, hint)
  button.className = 'soundTitle'
  return button
}
function previewButton(asset, scope, p) {
  const b = textButton('', async () => {
    p.error('')
    try {
      await scope.preview(asset, b)
    } catch (e) {
      p.error(e.message)
    }
  })
  b.className = 'soundPreview'
  b.setAttribute('aria-label', '试听 · ' + asset.name)
  b.innerHTML = icon('play', 15)
  return b
}
function itemRow(item, details, context, choose, p) {
  const wrapper = document.createElement('div')
  wrapper.className = 'soundRow'
  wrapper.dataset.kind = item.kind
  wrapper.append(row(scoreTitle(item), details, choose))
  if (item.id) wrapper.append(previewButton(item, context, p))
  return wrapper
}

export function soundsList(context, { kind = '', selected = '', choose, stop = false } = {}) {
  const p = panel(
    choose ? '选择' + (kindNames[kind] || '音效') : '试听音库',
    `
    <input class="soundQuery" type="search" placeholder="搜索名称、场景、材质或「长配」" aria-label="搜索音效"/>
    <div class="soundKinds"></div>
    <div class="soundResults"></div><div class="soundPager"></div>`,
    '',
  )
  p.el.classList.add('soundPanel', 'soundBrowser')
  const { assets } = context.state()
  const filter = p.get('.soundQuery'),
    tabs = p.get('.soundKinds'),
    results = p.get('.soundResults'),
    pager = p.get('.soundPager')
  const buttons = new Map()
  let group = kind,
    page = 0
  const select = (item) => async () => {
    if (!choose) return
    try {
      await choose(item)
      p.close()
    } catch (e) {
      p.error(e.message)
    }
  }
  function draw() {
    const rows = searchSounds(assets, group, filter.value)
    const size = 35
    results.replaceChildren()
    if (!filter.value && stop && ['music', 'beds'].includes(group))
      rows.unshift({ kind: group, id: '', name: group === 'beds' ? '结束环境音' : '恢复默认配乐' })
    for (const item of rows.slice(page * size, (page + 1) * size)) {
      const view = itemRow(item, intro(item), context, select(item), p)
      if (!choose) view.firstChild.onclick = () => view.lastChild.click()
      if (selected && item.id === selected) view.classList.add('isSelected')
      results.append(view)
    }
    if (!rows.length) results.textContent = '没有匹配的声音。试试其他关键词。'
    for (const [key, b] of buttons) b.setAttribute('aria-pressed', group === key)
    const prev = textButton('上一页', () => {
      page--
      draw()
    })
    const next = textButton('下一页', () => {
      page++
      draw()
    })
    prev.disabled = page === 0
    next.disabled = (page + 1) * size >= rows.length
    pager.replaceChildren(
      prev,
      page +
        1 +
        ' / ' +
        Math.max(1, Math.ceil(rows.length / size)) +
        ' 页 · ' +
        rows.length +
        ' 条',
      next,
    )
    results.scrollTop = 0
  }
  if (!kind)
    for (const [key, name] of Object.entries({ '': '全部', ...kindNames })) {
      if (key && !assets.some((a) => a.kind === key)) continue
      const b = textButton(name, () => {
        group = key
        page = 0
        draw()
      })
      tabs.append(b)
      buttons.set(key, b)
    }
  filter.oninput = () => {
    page = 0
    draw()
  }
  p.el.addEventListener('close', () => context.stopPreview())
  draw()
  filter.focus()
  return p
}

function edit(context, data, line, original, save) {
  const p = panel(
    original ? '编辑音效' : '添加音效',
    `
    <div class="eventPick"></div>
    <label>台词<select name="line" aria-label="触发台词"></select></label>
    <p class="eventWords"></p>
    <label>触发位置<output class="position"></output><input type="range" name="position" min="0" step="1"></label>
    <label>时间微调<output class="shift"></output><input type="range" name="offset" min="-1500" max="1500" step="50"></label>
    <div class="eventDepth"><span>强度</span><div class="soundKinds"></div></div>
    <label class="eventTime">持续秒数<input name="duration" type="number" min="0" max="3600" step="0.1" value="0" /></label>
    <small class="eventTip">填 0 按素材原长播放，环境音持续至下一次切换。</small>`,
    original ? '保存修改' : '添加到本章',
  )
  p.el.classList.add('soundPanel', 'soundEdit')
  const q = p.get
  const list = q('[name=line]'),
    pos = q('[name=position]'),
    offset = q('[name=offset]'),
    duration = q('[name=duration]')
  const { assets } = context.state()
  let item =
    original &&
    (assets.find((a) => a.id === original.id) || {
      id: '',
      kind: original.kind,
      name: original.kind === 'music' ? '恢复默认配乐' : '结束环境音',
    })
  let depth = original?.depth || 2
  function pick() {
    soundsList(context, {
      selected: item?.id,
      stop: true,
      choose: (asset) => {
        item = asset
        draw()
      },
    })
  }
  function draw() {
    const wrap = q('.eventPick')
    wrap.replaceChildren()
    if (item) {
      const view = itemRow(item, kindNames[item.kind] + ' · 点此更换', context, pick, p)
      wrap.append(view)
    } else {
      wrap.append(textButton('选择音效', pick))
    }
    q('.submit').disabled = !item
    q('.eventTime').hidden = q('.eventTip').hidden = !item?.id || item.kind === 'music'
    q('.eventDepth').hidden = !item?.id
  }
  for (const [i, cue] of data.cues.entries())
    list.add(new Option('第 ' + (i + 1) + ' 句 · ' + snippet(cue), String(i + 1)))
  list.value = String(original?.line || line || 1)
  const words = () => Array.from(data.cues[Number(list.value) - 1].text || ' ')
  function anchor() {
    const text = words(),
      n = Number(pos.value),
      mark = document.createElement('mark')
    mark.textContent = text[n] || ''
    q('.eventWords').replaceChildren(text.slice(0, n).join(''), mark, text.slice(n + 1).join(''))
    const view = q('.eventWords')
    if (view.scrollHeight > view.clientHeight)
      view.scrollTop +=
        mark.getBoundingClientRect().top - view.getBoundingClientRect().top - view.clientHeight / 2
    q('.position').textContent = '第 ' + (n + 1) + ' 字'
  }
  function location(fraction = 0) {
    pos.max = Math.max(0, words().length - 1)
    pos.value = Math.round(fraction * words().length)
    anchor()
  }
  list.onchange = () => location()
  pos.oninput = anchor
  location(original?.fraction)
  offset.value = original?.offset || 0
  offset.oninput = () =>
    (q('.shift').textContent = (Number(offset.value) > 0 ? '+' : '') + offset.value + ' ms')
  offset.oninput()
  duration.value = (original?.span || 0) / 1000
  const depthButtons = ['强', '适中', '轻', '极轻'].map((label, i) =>
    textButton(label, () => {
      depth = i + 1
      paint()
    }),
  )
  const paint = () =>
    depthButtons.forEach((b, i) => b.setAttribute('aria-pressed', depth === i + 1))
  q('.soundKinds').append(...depthButtons)
  paint()
  if (original) {
    const remove = textButton('删除音效', async () => {
      p.busy(true)
      try {
        await save(null)
        p.close()
      } catch (e) {
        p.error(e.message)
      } finally {
        p.busy(false)
      }
    })
    remove.className = 'dropEvent'
    q('footer').prepend(remove)
  }
  draw()
  p.el.addEventListener('close', () => context.stopPreview())
  p.submit(async () => {
    if (!item) return false
    await save({
      kind: item.kind,
      id: item.id,
      line: Number(list.value),
      fraction: Number(pos.value) / words().length,
      offset: Number(offset.value),
      span: q('.eventTime').hidden ? 0 : Math.round(Number(duration.value) * 1000),
      depth,
    })
  })
  if (!item) pick()
}

export async function chapterSounds(context, initial, line = 1) {
  const { call, state, ask, player } = context
  if (!state().assets.length) return context.library()
  const p = panel(
    '章节音效',
    `
    <div class="scoreHeader"><select aria-label="选择音效章节"></select><button type="button" class="mixLink">声音混合</button></div>
    <div class="scoreState"></div>
    <div class="scoreTools">
      <button type="button" class="primary addSound">添加音效</button>
      <button type="button" class="arrangeAI">AI 编排</button>
      <button type="button" class="autoSound">恢复自动音效</button>
    </div>
    <div class="scoreEvents"></div><div class="trackHelp"><small class="scoreTip"></small><button type="button" class="enableSounds" hidden>开启</button></div>`,
    '',
  )
  p.el.classList.add('soundPanel', 'scorePanel')
  const q = p.get,
    select = q('select')
  const book = initial.book.id
  let data = initial,
    plan
  const request = (action, extra = {}) =>
    call(action, { book, chapter: data.chapter, revision: plan?.revision, ...extra })
  for (const ch of initial.chapters)
    select.add(new Option(ch.number + ' · ' + ch.title, String(ch.number)))
  select.value = String(data.chapter)
  const perform = (fn) => async () => {
    p.busy(true)
    p.error('')
    try {
      await fn()
    } catch (e) {
      p.error(e.message)
    } finally {
      p.busy(false)
    }
  }
  const load = perform(async () => {
    if (Number(select.value) !== data.chapter) {
      data = await window.tingmo.call('open', {
        book,
        chapter: Number(select.value),
        mode: 'peek',
        compact: true,
        readOnly: true,
      })
      line = 1
    }
    plan = null
    plan = await request('plan')
    draw()
  })
  function change(i) {
    if (!plan) return
    edit(context, data, line, plan.events[i], async (event) => {
      const events = plan.events.slice()
      if (event) events[i] = event
      else events.splice(i, 1)
      if (
        plan.missing &&
        !(await ask(
          '部分声音已移除',
          '保存将略过 ' + plan.missing + ' 条未安装的音效。也可先恢复音效包。',
          '仍然保存',
        ))
      )
        throw Error('尚未保存。')
      plan = await request('manual', { events })
      draw()
      player.refresh(true)
    })
  }
  function draw() {
    const { assets } = state()
    const byId = new Map(assets.map((a) => [a.id, a]))
    q('.autoSound').hidden = !plan.manual
    q('.arrangeAI').hidden = plan.manual
    q('.scoreState').textContent =
      (plan.manual ? '手动编排' : plan.directed ? 'AI 编排' : '本机匹配') +
      ' · ' +
      plan.events.length +
      ' 条' +
      (plan.missing ? ' · ' + plan.missing + ' 条素材未安装' : '')
    const rows = q('.scoreEvents')
    rows.replaceChildren()
    q('.addSound').textContent = '为第 ' + line + ' 句添加音效'
    if (!plan.events.length) {
      const preview = document.createElement('p')
      preview.textContent = snippet(data.cues[line - 1])
      rows.append('本章还没有音效 · 已选第 ' + line + ' 句', preview)
    }
    for (const [i, event] of plan.events.entries()) {
      const asset = byId.get(event.id) || {
        name: event.kind === 'music' ? '恢复默认配乐' : '结束环境音',
        kind: event.kind,
        id: '',
      }
      const view = itemRow(asset, snippet(data.cues[event.line - 1]), context, () => change(i), p)
      const n = document.createElement('span')
      n.textContent = '第 ' + event.line + ' 句'
      const info = document.createElement('small')
      info.textContent =
        kindNames[event.kind] + ' · ' + soundPosition(event, data.cues[event.line - 1])
      const title = view.querySelector('.soundTitle')
      title.title = '编辑音效'
      title.querySelector('strong').insertAdjacentHTML('beforeend', icon('pencil', 13))
      view.prepend(n)
      view.firstElementChild.after(info)
      rows.append(view)
    }
    p.el.updateTracks()
  }
  p.el.updateTracks = () => {
    if (!plan) return
    const { settings: s } = state()
    const change = {},
      missing = []
    for (const { kind, id } of plan.events) {
      if (!id) continue
      const track = kind === 'beds' ? 'scene' : kind === 'music' ? 'score' : 'effects'
      if (s[track] || change[track]) continue
      missing.push(track === 'effects' ? '动作与情绪' : kindNames[kind])
      change[track] = track === 'effects' ? true : 'auto'
    }
    const button = q('.enableSounds')
    button.hidden = !s.pureVoice && !missing.length
    button.textContent = s.pureVoice ? '关闭纯人声' : '开启'
    button.onclick = perform(() => context.save(s.pureVoice ? { pureVoice: false } : change))
    q('.scoreTip').textContent = s.pureVoice
      ? '纯人声已开启，附加音轨已静音。'
      : missing.length
        ? missing.join('、') + '音轨未开启。'
        : '编辑仅影响本章。环境音和配乐选择「自动匹配」后按编排播放。'
  }
  select.onchange = load
  q('.addSound').onclick = () => {
    if (plan) change(plan.events.length)
  }
  q('.mixLink').onclick = () => context.mixer()
  q('.autoSound').onclick = perform(async () => {
    if (await ask('恢复自动音效？', '将撤销本章的手动调整，保留已有录音和 AI 编排。', '恢复')) {
      plan = await request('reset')
      draw()
      player.refresh(true)
    }
  })
  q('.arrangeAI').onclick = perform(async () => {
    if (!plan) return
    const next = await context.arrange(data, plan)
    if (next) {
      plan = next
      draw()
    }
  })
  p.el.addEventListener('close', () => context.stopPreview())
  await load()
}
