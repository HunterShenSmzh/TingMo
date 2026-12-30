import { panel, textButton } from './dialog.mjs'
import { icon } from './art.mjs'
import { soundPlayer, enabled, automatic } from './sound-player.mjs'
import { chapterSounds, kindNames, soundsList } from './sound-edit.mjs'

const tracks = [
  ['effects', '动作与情绪', 'eq', 'shots'],
  ['scene', '环境音', 'phones', 'beds'],
  ['score', '背景音乐', 'audio', 'music'],
]
const MB = (n) => (n / 1e6).toFixed(1) + ' MB'
const scope = (data) => ({ book: data.book.id, chapter: data.chapter })
const canArrange = ({ assets, settings: s }) =>
  s.directed &&
  automatic(s) &&
  assets.some((a) =>
    a.kind === 'music' ? s.score === 'auto' : a.kind === 'beds' ? s.scene === 'auto' : s.effects,
  )

export function immersion({ services, ask, notify, guard, book, index, flush }) {
  const q = (s) => document.querySelector(s)
  const call = (action, p = {}) => window.tingmo.call('sound', { action, ...p })
  let store = { settings: {}, assets: [], packs: [] },
    sample,
    sampleTicket = 0,
    packTask,
    loading
  const state = () => store
  const setup = textButton('', guard(library))
  setup.className = 'soundSetup'
  setup.innerHTML = icon('eq', 17) + '沉浸音效<small></small>'
  q('.service-tools').insertBefore(setup, q('.service-history-open'))
  const player = soundPlayer({
    state,
    call,
    notify,
    display: (value) => {
      const status = q('.focusSounds')
      if (status) {
        status.hidden = !value
        status.textContent = value
        status.title = value
      }
      q('.mixOpen').title = value ? '声音混合 · ' + value : '声音混合'
      for (const live of document.querySelectorAll('.mixLive')) {
        live.textContent = value
        live.hidden = !value
      }
    },
  })
  const context = {
    state,
    call,
    player,
    library,
    mixer,
    preview,
    stopPreview,
    ask,
    arrange,
    save: (patch) => save(patch),
  }
  function paint() {
    const { assets, settings } = store
    setup.querySelector('small').textContent = !assets.length
      ? '未安装'
      : (store.version || assets.length + ' 条') +
        ' · ' +
        (settings.directed ? 'AI 编排' : '本机匹配')
    const b = q('.mixOpen')
    b.setAttribute('aria-pressed', String(!!assets.length && enabled(settings)))
    for (const d of document.querySelectorAll('.soundMixer[open]')) d.redraw?.()
    for (const d of document.querySelectorAll('.scorePanel[open]')) d.updateTracks?.()
  }
  async function load() {
    loading = call('state')
      .then((value) => {
        store = value
        paint()
        player.reset()
      })
      .catch((e) => notify('音效包暂不可用 · ' + e.message))
    return loading
  }
  function stopPreview() {
    ++sampleTicket
    if (!sample) return
    const { media, button, url } = sample
    sample = null
    media.pause()
    button.removeAttribute('aria-pressed')
    button.innerHTML = icon('play', 15)
    URL.revokeObjectURL(url)
  }
  async function preview(asset, button) {
    const same = sample?.button === button
    stopPreview()
    if (same) return
    const ticket = sampleTicket
    const { bytes } = await call('read', { id: asset.id })
    if (ticket !== sampleTicket || !button.isConnected) return
    const url = URL.createObjectURL(new Blob([bytes]))
    const media = new Audio(url)
    sample = { media, button, url }
    button.setAttribute('aria-pressed', 'true')
    button.innerHTML = 'Ⅱ'
    media.volume = 0.55
    media.onended = media.onerror = () => {
      if (sample?.media === media) stopPreview()
    }
    try {
      await media.play()
    } catch {
      if (sample?.media === media) stopPreview()
      throw Error('这条录音暂时无法试听。')
    }
  }
  const save = async (patch) => {
    const next = { ...store.settings, ...patch }
    const previous = store.settings
    store.settings = next
    paint()
    if (!('directed' in patch)) player.refresh()
    try {
      await call('settings', { settings: next })
      if ('directed' in patch) player.refresh(true)
    } catch (e) {
      if (store.settings === next) {
        store.settings = previous
        paint()
        player.refresh(true)
      }
      throw e
    }
  }
  async function toggleAI(checked) {
    if (checked) {
      const { chat } = await services.refresh()
      if (!chat || chat.disabled) throw Error('请先到「模型与服务」保存语言模型。')
    }
    await save({ directed: checked })
  }

  async function showGaps() {
    const { gaps } = await call('gaps')
    const p = panel(
      '音效缺口统计',
      '<p>按已编排的章节计数。「未入选」表示当时音库中存在相应标签，「待补」表示没有找到。重复收听不计数。</p><div class="gapRows"></div>',
      '',
    )
    p.el.classList.add('soundPanel')
    const list = p.get('.gapRows')
    if (!gaps.length) list.textContent = '暂无缺口记录。AI 编排后，这里会列出模型需要的声音。'
    for (const gap of gaps) {
      const row = document.createElement('div')
      row.className = 'soundRow'
      const title = document.createElement('strong'),
        info = document.createElement('small')
      title.textContent = gap.name
      info.textContent = [
        kindNames[gap.kind],
        gap.filtered ? '未入选' : '待补',
        gap.count + ' 章',
      ].join(' · ')
      row.append(title, info)
      list.append(row)
    }
  }
  function refreshPackPanels() {
    for (const d of document.querySelectorAll('.soundLibrary[open]')) d.drawTask()
  }
  async function library() {
    await loading
    const p = panel(
      '沉浸音效',
      `
      <div class="packHero"><div><strong></strong><p></p></div><div class="soundActions">
        <button class="soundDownload primary" type="button">下载</button><button type="button" class="soundImport">导入 ZIP</button>
      </div></div>
      <div class="packProgress" hidden><span></span><button type="button" hidden>取消下载</button></div>
      <div class="packList"></div>
      <div class="soundActions"><button type="button" class="testSounds">试听音库</button><button type="button" class="goMix">声音混合</button></div>
      <div class="soundDivider"></div>
      <label>AI 编排<input type="checkbox" class="soundAI"></label>
      <p class="aiNote"></p>
      <button type="button" class="gaps">音效缺口统计</button>
      <small>音效包仅供非商业使用。安装在本机，播放和手动编辑无需联网。</small>`,
      '',
    )
    p.el.classList.add('soundPanel', 'soundLibrary')
    const g = p.get
    function draw() {
      const { assets, settings, packs, version } = store
      const ready = assets.length > 0
      g('.packHero strong').textContent = ready
        ? (version ? '资源包 ' + version : '已装分包') +
          ' · ' +
          assets.length.toLocaleString() +
          ' 条声音'
        : '沉浸音效包 v2'
      g('.packHero p').textContent = ready
        ? '占用 ' + MB(packs.reduce((n, item) => n + item.bytes, 0)) + ' · 更换后保留已有编排'
        : '2,000 条声音 · 约 404 MB，安装时建议预留 1.5 GB。'
      g('.soundImport').textContent = ready ? '更换 ZIP' : '导入 ZIP'
      g('.soundDownload').hidden = version === 'v2'
      g('.testSounds').disabled = g('.goMix').disabled = !ready
      g('.soundAI').checked = settings.directed
      g('.aiNote').textContent =
        settings.directed && !canArrange(store)
          ? '请安装素材并开启至少一条自动音轨，配乐和环境音可选「自动匹配」。'
          : '制作多角色章节时，将本章台本及候选音效发给已保存的语言模型，另计用量。关闭后使用本机匹配，手动编排保留。'
      const list = g('.packList')
      list.replaceChildren()
      for (const { id, name, bytes, count, error } of packs) {
        const row = document.createElement('div'),
          title = document.createElement('strong'),
          info = document.createElement('small')
        row.className = 'soundRow'
        title.textContent = name
        info.textContent = error || (count ? count + ' 条 · ' + MB(bytes) : '未安装')
        row.append(title, info)
        if (bytes || error) row.append(textButton('移除', () => install('remove', id, name)))
        list.append(row)
      }
    }
    p.el.drawTask = () => {
      const progress = g('.packProgress')
      for (const child of g('.panelBody').children) if (child !== progress) child.inert = !!packTask
      progress.hidden = !packTask
      g('.packProgress button').hidden = packTask?.phase !== 'download'
      if (packTask) progress.firstChild.textContent = packTask.label
      else draw()
    }
    async function install(action, pack, name) {
      if (packTask) return
      if (
        action === 'remove' &&
        !(await ask(
          '移除' + name + '？',
          '仅移除本机素材，保留书内录音与音效编排。重新安装后可继续使用。',
          '移除',
        ))
      )
        return
      if (
        action === 'download' &&
        !(await ask(
          '下载沉浸音效包 v2？',
          '从 GitHub 下载约 404 MB，将校验后安装。请预留约 1.5 GB 空间。',
          '下载并安装',
        ))
      )
        return
      if (packTask) return
      stopPreview()
      p.error('')
      const task = {
        phase: action,
        label:
          action === 'download'
            ? '正在连接…'
            : action === 'import'
              ? '正在校验音效包…'
              : '正在移除…',
      }
      packTask = task
      refreshPackPanels()
      let polling = false
      const timer = setInterval(async () => {
        if (polling) return
        polling = true
        try {
          const { phase, received, total } = await call('progress')
          if (task !== packTask || !phase) return
          task.phase = phase
          if (phase === 'download')
            task.label = '正在下载 · ' + MB(received) + (total ? ' / ' + MB(total) : '')
          if (phase === 'verify' || phase === 'import') task.label = '正在校验和安装…'
          refreshPackPanels()
        } catch {
        } finally {
          polling = false
        }
      }, 600)
      try {
        const result = await call(action, { pack })
        if (!result.canceled) {
          store = result
          player.reset()
          paint()
          if (!q('.soundLibrary[open]')) notify(action === 'remove' ? '音效已移除' : '音效包已安装')
        }
      } catch (e) {
        if (p.el.open) p.error(e.message)
        else notify(e.message)
      } finally {
        packTask = null
        clearInterval(timer)
        refreshPackPanels()
      }
    }
    g('.soundImport').onclick = () => install('import')
    g('.soundDownload').onclick = () => install('download')
    g('.packProgress button').onclick = guard(() => call('cancel'))
    g('.soundAI').onchange = async (e) => {
      p.error('')
      try {
        await toggleAI(e.target.checked)
      } catch (err) {
        p.error(err.message)
      } finally {
        draw()
      }
    }
    g('.goMix').onclick = guard(() => {
      p.close()
      return mixer()
    })
    g('.testSounds').onclick = () => soundsList(context)
    g('.gaps').onclick = guard(showGaps)
    if (store.error) p.error(store.error)
    p.el.addEventListener('close', () => stopPreview())
    draw()
    if (packTask) p.el.drawTask()
  }

  async function mixer() {
    await loading
    if (!store.assets.length) return library()
    const p = panel(
      '声音混合',
      `
      <label class="pureRow">纯人声<input class="pureVoice" type="checkbox" /></label>
      <small class="mixLive" hidden></small>
      <div class="mixTracks"></div>
      <div class="soundActions"><button type="button" class="manageSounds">管理音效包</button><small>实时生效，自动保存</small></div>`,
      '',
    )
    p.el.classList.add('soundPanel', 'soundMixer')
    const g = p.get
    g('.mixLive').textContent = q('.focusSounds')?.textContent || ''
    g('.mixLive').hidden = !g('.mixLive').textContent
    g('.manageSounds').onclick = guard(() => {
      p.close()
      return library()
    })
    g('.pureVoice').onchange = guard((e) => save({ pureVoice: e.target.checked }))
    const redraw = []
    for (const [key, title, glyph, kind] of tracks) {
      const block = document.createElement('section')
      block.className = 'mixTrack'
      block.dataset.track = key
      block.innerHTML =
        '<label><strong>' +
        icon(glyph, 18) +
        title +
        '</strong><input type="checkbox" aria-label="' +
        title +
        '"></label><div class="mixLevel"><input type="range" min="0" max="100" step="1" aria-label="' +
        title +
        '音量"><output></output></div><div class="soundKinds"></div>'
      g('.mixTracks').append(block)
      const toggle = block.querySelector('[type=checkbox]'),
        level = block.querySelector('[type=range]'),
        output = block.querySelector('output')
      const fixed = key !== 'effects'
      let last = store.settings[key] || 'auto'
      toggle.onchange = guard(() =>
        save({ [key]: fixed ? (toggle.checked ? last : '') : toggle.checked }),
      )
      level.oninput = guard(() => save({ [key + 'Volume']: Number(level.value) / 100 }))
      const auto = textButton(
        '自动匹配',
        guard(() => save({ [key]: 'auto' })),
      )
      const choose = textButton('选择曲目', () =>
        soundsList(context, {
          kind,
          selected: store.settings[key],
          choose: (asset) => save({ [key]: asset.id }),
        }),
      )
      if (fixed) block.querySelector('.soundKinds').append(auto, choose)
      redraw.push(() => {
        const { assets, settings: s } = store,
          active = s[key]
        const available = assets.some((a) => a.kind === kind || (!fixed && a.kind === 'stings'))
        if (active && fixed) last = active
        toggle.checked = !!active
        toggle.disabled = !available && !active
        level.value = Math.round(s[key + 'Volume'] * 100)
        level.disabled = !active
        output.textContent = available ? level.value + '%' : '未安装'
        block.classList.toggle('off', !active)
        if (fixed) {
          auto.setAttribute('aria-pressed', active === 'auto')
          choose.setAttribute('aria-pressed', !!active && active !== 'auto')
          choose.textContent =
            active && active !== 'auto'
              ? (assets.find((a) => a.id === active)?.name || '素材已移除') + '  ›'
              : '手动选择  ›'
          choose.disabled = auto.disabled = !available
        }
      })
    }
    p.el.redraw = () => {
      g('.pureVoice').checked = store.settings.pureVoice
      g('.mixTracks').classList.toggle('pure', store.settings.pureVoice)
      for (const draw of redraw) draw()
    }
    p.el.redraw()
  }
  const pending = new Set()
  async function arrange(data, plan, options) {
    if (!canArrange(store)) throw Error('请在「沉浸音效」开启 AI 编排，并打开至少一条自动音轨。')
    const key = data.book.id + '/' + data.chapter
    if (pending.has(key)) throw Error('本章正在编排，请稍后查看。')
    pending.add(key)
    try {
      const result = await services.directSound(
        { ...scope(data), cues: data.cues, memory: plan.memory, batchId: data.batchId },
        options,
      )
      if (!result) return
      const next = await call('directed', {
        ...scope(data),
        revision: plan.revision,
        events: result.events,
        gaps: result.gaps,
      })
      player.refresh(true)
      return next
    } finally {
      pending.delete(key)
    }
  }
  const eligible = (data, task) =>
    canArrange(store) &&
    !task.directVoice &&
    !task.soloVoice &&
    !task.trial &&
    !task.recast &&
    !task.follow &&
    (task.auto || (!task.scriptOnly && data.cues.some((c) => !c.current)))
  async function quote(data, task) {
    if (!eligible(data, task)) return
    try {
      const plan = await call('plan', scope(data))
      if (plan.manual || plan.hasAI) return
      const info = await window.tingmo.call('services', { op: 'state' })
      const result = await window.tingmo.call('services', {
        op: 'planDirection',
        revision: info.revision,
        ...scope(data),
        memory: plan.memory,
        cues: data.cues.map((c) => ({
          role: c.role,
          text: c.analysisText ?? c.text,
          durationMs: c.durationMs,
        })),
      })
      return { cost: result.cost, state: info }
    } catch {
      return
    }
  }
  async function produce(data, task, options) {
    if (!eligible(data, task)) return
    try {
      const plan = await call('plan', scope(data))
      if (!plan.manual && !plan.hasAI) await arrange(data, plan, options)
    } catch (e) {
      notify('本章音效改用本机匹配 · ' + e.message)
    }
  }
  async function hints(data) {
    const { settings: s } = store
    if (
      !store.assets.length ||
      s.directed ||
      s.pureVoice ||
      (s.scene !== 'auto' && s.score !== 'auto')
    )
      return
    const { memory } = await call('plan', scope(data))
    return {
      scene: s.scene === 'auto',
      score: s.score === 'auto',
      previousScene: memory.scene,
      previousScore: memory.score,
    }
  }
  async function marks(data, rows) {
    if (!rows?.length) return
    try {
      await call('marks', { ...scope(data), marks: rows })
      player.refresh(true)
    } catch (e) {
      notify('未能保存音效标记 · ' + e.message)
    }
  }
  async function offer(data) {
    if (
      !data ||
      !automatic(store.settings) ||
      !store.assets.length ||
      !data.cues.every((c) => c.current)
    )
      return
    const plan = await call('plan', scope(data))
    if (
      book() !== data ||
      plan.manual ||
      plan.choice ||
      plan.marked ||
      plan.hasAI ||
      document.querySelector('dialog[open]')
    )
      return
    const p = panel(
      '为本章匹配音效？',
      '<p>保留原有录音，按本章台词添加音效。本机匹配无需联网。</p>',
      '本机匹配',
    )
    p.el.classList.add('soundPanel', 'soundOffer')
    p.get('.cancelPanel').textContent = '暂不添加'
    p.get('.cancelPanel').onclick = guard(async () => {
      p.close()
      await call('later', { ...scope(data), revision: plan.revision })
    })
    p.submit(async () => {
      await call('local', { ...scope(data), revision: plan.revision })
      player.refresh(true)
    })
    if (canArrange(store))
      p.get('footer').append(
        textButton('AI 编排', async () => {
          p.busy(true)
          try {
            if (await arrange(data, plan)) p.close()
          } catch (e) {
            p.error(e.message)
          } finally {
            p.busy(false)
          }
        }),
      )
  }

  q('.mixOpen').onclick = guard(mixer)
  q('.scoreOpen').onclick = guard(async () => {
    if (!book() || !(await flush())) return
    await loading
    return chapterSounds(context, book(), index() + 1)
  })
  return { load, player, quote, produce, hints, marks, offer, stopPreview }
}
