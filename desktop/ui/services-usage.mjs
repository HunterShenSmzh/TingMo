import { rateEditor, rateFields } from './services-rate-editor.mjs'
import { bandNames } from './services-rates.mjs'
import { priceLabel } from './services-custom.mjs'

const titles = {
  sample: '独立制样',
  speech: '朗读合成',
  chat: '台本识别',
  direction: 'AI 音效编排',
  translate: '翻译朗读稿',
  design: '声音设计',
  register: '注册音色',
  legacy: '历史汇总',
  brief: '拟写声音描述',
}
const number = (n) => n.toLocaleString('zh-CN')
const localDate = (date) => date.toLocaleDateString('sv-SE')
const cost = (rows) => rows.reduce((n, r) => n + Math.round(r.spend * 1e6), 0) / 1e6
const sum = (rows, field) => rows.reduce((s, r) => s + r[field], 0)
const options = (select, items) => {
  const value = select.value
  select.replaceChildren(...items.map(([id, label]) => new Option(label, id)))
  if (items.some(([id]) => id === value)) select.value = value
}

export function ledgerDialog({ dialog, call, state, yuan, providers, book }) {
  const { el, q, status, perform } = dialog('模型用量明细')
  el.classList.add('service-history')
  const field = (name) => q('[name=' + name + ']')
  q('section').innerHTML = [
    '<div class="service-pair"><label>日期范围<select name="period"><option value="week">近 7 天</option><option value="month">近 30 天</option><option value="all">全部日期</option><option value="single">指定日期</option></select></label><label>查看某日<input type="date" name="day"></label></div>',
    '<div class="service-pair"><label>书籍范围<select name="book"></select></label><label>制作批次<select name="batch"></select></label></div>',
    '<div class="service-pair"><label>用途<select name="kind"></select></label><label>模型<select name="model"></select></label></div>',
    '<div class="service-meter"><b></b><span></span><div class="usage-days"></div></div>',
    '<small>金额按请求时的单价估算，费率调整不会改变历史记录。接口回报的是用量，实际收费以服务商账单为准。未确认的请求保留预估金额。</small>',
    '<div class="usage-list"></div>',
  ].join('')
  q('footer').innerHTML =
    '<button class="usage-more">显示更多</button><button class="usage-refresh">刷新</button><button class="service-primary">完成</button>'
  q('.service-primary').onclick = () => el.close()
  field('day').value = state.usage.date
  let rows = [],
    limit = 30
  function before(days) {
    const d = new Date(state.usage.date + 'T12:00:00')
    d.setDate(d.getDate() - days)
    return localDate(d)
  }
  const bookLabel = (id) => (!id ? '未关联书籍' : (id === book ? '当前书籍 #' : '书籍 #') + id)
  function paint() {
    const period = field('period').value
    const selected = rows.filter(
      (r) => !field('book').value || field('book').value === String(r.book),
    )
    options(field('batch'), [
      ['', '所有批次'],
      ...[...new Set(selected.map((r) => r.batchId).filter(Boolean))].map((id) => [id, id]),
    ])
    const visible = selected.filter(
      (r) =>
        (!field('kind').value || field('kind').value === r.kind) &&
        (!field('batch').value || field('batch').value === r.batchId) &&
        (!field('model').value || field('model').value === r.model),
    )
    const from = before(period === 'week' ? 6 : 29)
    const show = visible.filter(
      (r) =>
        period === 'all' || (period === 'single' ? r.day === field('day').value : r.day >= from),
    )
    q('.service-meter b').textContent =
      yuan(cost(show)) + ' · ' + number(sum(show, 'calls')) + ' 次调用'
    q('.service-meter span').textContent =
      number(sum(show, 'characters')) +
      ' 字符 · ' +
      number(sum(show, 'input') + sum(show, 'output')) +
      ' tokens · ' +
      sum(show, 'reported') +
      ' 次接口回报 · ' +
      sum(show, 'local') +
      ' 次本机计量 · ' +
      sum(show, 'unknown') +
      ' 次未确认'

    const weeks = Array.from({ length: 7 }, (_, i) => {
      const day = before(6 - i)
      return { day, amount: cost(visible.filter((r) => r.day === day)) }
    })
    const max = Math.max(...weeks.map((w) => w.amount), 0.000001)
    q('.usage-days').replaceChildren(
      ...weeks.map(({ day, amount }) => {
        const button = document.createElement('button')
        button.innerHTML = '<i></i><small></small>'
        button.querySelector('small').textContent = day.slice(5).replace('-', '/')
        button.querySelector('i').style.height = 3 + (34 * amount) / max + 'px'
        const label = day + ' · ' + yuan(amount)
        button.title = label
        button.setAttribute('aria-label', label)
        button.setAttribute('aria-pressed', period === 'single' && day === field('day').value)
        button.onclick = () => {
          field('day').value = day
          field('day').onchange()
        }
        return button
      }),
    )
    q('.usage-days').hidden = period !== 'week'
    const list = q('.usage-list')
    list.replaceChildren()
    if (!show.length) list.textContent = '这个范围内还没有调用记录。'
    for (const r of show.slice(0, limit)) {
      const item = document.createElement('div')
      item.innerHTML = '<b></b><strong></strong><small></small><small></small>'
      item.querySelector('b').textContent = (titles[r.kind] || r.kind) + ' · ' + r.model
      item.querySelector('strong').textContent = yuan(r.spend)
      const [when, what] = item.querySelectorAll('small')
      when.textContent = [
        r.day,
        providers[r.protocol]?.title || r.protocol,
        r.unit === 'tokens' && bandNames[r.band || 'flat'],
        bookLabel(r.book),
        r.batchId && '批次 ' + r.batchId,
      ]
        .filter(Boolean)
        .join(' · ')
      let measured = number(r.calls) + ' 次'
      if (r.unit === 'tokens' || r.unit === 'mixed') {
        measured += ' · 输入 ' + number(r.input) + ' / 输出 ' + number(r.output) + ' tokens'
        if (r.cached) measured += ' · 命中 ' + number(r.cached)
        if (r.input) measured += ' · 未命中 ' + number(r.input - r.cached - r.written)
        if (r.written) measured += ' · 写入 ' + number(r.written)
      }
      if (r.characters) measured += ' · ' + number(r.characters) + ' 字符'
      if (r.unit === 'bytes') measured += ' · ' + number(r.units) + ' 字节'
      if (r.unit === 'milliseconds')
        measured += ' · ' + (r.units / 1000).toLocaleString('zh-CN') + ' 秒音频'
      if (r.pending) measured += ' · 预留 ' + yuan(r.pending)
      what.textContent = measured + (r.unknown ? ' · ' + r.unknown + ' 次未确认' : '')
    }
    q('.usage-more').hidden = limit >= show.length
    status(
      '今日已预估 ' +
        yuan(state.usage.spend) +
        '，限额' +
        (state.limit ? yuan(state.limit) : '不限') +
        '。',
    )
  }
  function filters() {
    limit = 30
    paint()
  }
  async function load() {
    state = await call('state')
    rows = (await call('usage')).rows
    const values = (key) => [...new Set(rows.map((r) => r[key]))]
    options(field('book'), [
      ['', '所有书籍'],
      ...values('book').map((id) => [String(id), bookLabel(id)]),
    ])
    options(field('kind'), [
      ['', '全部用途'],
      ...values('kind').map((kind) => [kind, titles[kind] || kind]),
    ])
    options(field('model'), [['', '全部模型'], ...values('model').map((id) => [id, id])])
    filters()
  }
  for (const select of el.querySelectorAll('select')) select.onchange = filters
  field('day').onchange = () => {
    field('period').value = 'single'
    filters()
  }
  q('.usage-more').onclick = () => {
    limit += 30
    paint()
  }
  q('.usage-refresh').onclick = perform(load)
  el.showModal()
  perform(load)()
}

export function profileDialog({ dialog, state, call, paint, ask, providers, openTransfer }) {
  const { el, q, status, perform } = dialog('常用配置与费率')
  el.classList.add('service-profiles')
  const field = (name) => q('[name=' + name + ']')
  q('section').innerHTML = [
    '<div class="service-mode"><button data-kind="speech">在线语音</button><button data-kind="chat">文字模型</button></div>',
    '<div class="service-meter"><b></b><span></span><button class="service-balance" hidden>查询 DeepSeek 余额</button></div>',
    '<div class="profile-current">',
    '<div class="service-pair"><label><span></span><input name="price" type="number" min="0" max="1000000" step="any" required></label>',
    '<label>每百万输出 tokens（元）<input name="outputPrice" type="number" min="0" max="1000000" step="any" required></label>',
    '<label>缓存命中／百万 tokens（元）<input name="cachedPrice" type="number" min="0" max="1000000" step="any" placeholder="沿用输入单价"></label>',
    '<label>缓存写入／百万 tokens（元）<input name="writePrice" type="number" min="0" max="1000000" step="any" placeholder="沿用输入单价"></label>',
    '<label>音色设计／万字符（元）<input name="designPrice" type="number" min="0" max="1000000" step="any" required></label></div>',
    rateFields,
    '<button class="profile-rates">更新当前费率</button>',
    '<small>费率从下次调用生效，填 0 不占用每日限额。常用配置保留保存时的费率。</small>',
    '<div class="profile-new"><input name="title" maxlength="40" aria-label="配置名称" placeholder="给当前已保存配置起个名字"><button class="profile-save">存为常用</button></div>',
    '</div>',
    '<label>常用配置<select size="4" name="profiles"></select></label>',
    '<small class="profile-summary"></small>',
    '<small>常用配置在本机独立保存模型、音色、费率和受系统保护的密钥或文件关联。移除当前服务不会删除常用配置。</small>',
    '<details class="profile-transfer"><summary>导入与导出 · 无密钥设置</summary>',
    '<small>仅保留协议、受支持的内置模型和选项、费率。地址、凭据、档案名称、自定义模板、音色描述、样音和使用授权留在本机。导入后先核对草稿。</small>',
    '<div class="service-pair"><button class="profile-export-active">导出当前服务</button><button class="profile-export-saved">导出选中配置</button></div>',
    '<button class="profile-import">从 JSON 导入设置</button></details>',
  ].join('')
  q('footer').innerHTML =
    '<button class="service-remove">删除配置</button><button class="profile-close">完成</button><button class="service-primary">切换配置</button>'
  const rates = rateEditor(q, field)
  const current = () => state[kind]
  const saved = () =>
    state.profiles.find((p) => p.kind === kind && p.id === field('profiles').value)
  let kind = state.speech ? 'speech' : state.chat ? 'chat' : 'speech'
  function summary() {
    const p = saved()
    q('.service-primary').disabled = q('.service-remove').disabled = !p
    q('.profile-export-saved').disabled = !p
    q('.profile-export-active').disabled = !current()
    q('.profile-summary').textContent = p
      ? [
          p.host,
          p.model,
          p.voices ? p.voices + ' 个音色' : '',
          p.linked ? '关联文件' : p.hasKey ? '已保存密钥' : '未保存密钥',
        ]
          .filter(Boolean)
          .join(' · ')
      : '该类别还没有常用配置。'
  }
  function render() {
    for (const tab of el.querySelectorAll('[data-kind]'))
      tab.setAttribute('aria-pressed', tab.dataset.kind === kind)
    const p = current()
    const chat = kind === 'chat'
    q('.service-meter b').textContent = p
      ? '当前 · ' + p.model
      : '尚未配置' + (chat ? '文字模型' : '在线语音')
    q('.service-meter span').textContent = p
      ? providers[p.protocol].title + ' · ' + new URL(p.url).host
      : '请先在服务设置中保存，或从常用配置中选择。'
    q('.service-balance').hidden = p?.protocol !== 'deepseek' || p.disabled
    q('.profile-current').hidden = !p
    rates.load(p)
    if (p) {
      field('price').closest('label').querySelector('span').textContent = chat
        ? '每百万输入 tokens（元）'
        : priceLabel(p)
      field('price').readOnly = p.metering === 'NONE'
      for (const [name, show] of Object.entries({
        price: true,
        outputPrice: chat,
        cachedPrice: chat,
        writePrice: p.protocol === 'anthropic',
        designPrice: p.protocol === 'moss',
      })) {
        const node = field(name)
        node.closest('label').hidden = !show
        node.value = p[name] ?? ''
      }
    }
    field('title').value = ''
    options(
      field('profiles'),
      state.profiles.filter((s) => s.kind === kind).map((s) => [s.id, s.name + ' · ' + s.model]),
    )
    if (field('profiles').selectedIndex < 0) field('profiles').selectedIndex = 0
    summary()
  }
  async function update(op, params, text) {
    state = await call(op, { kind, revision: state.revision, ...params })
    if (
      op === 'profileApply' &&
      kind === 'speech' &&
      state.speech?.protocol === 'moss' &&
      state.speech.hasKey &&
      !state.mossCatalogue
    ) {
      status('正在同步 MOSS 公用和私有音色…')
      try {
        state = await call('mossRefresh', { revision: state.revision })
      } catch (error) {
        paint(state)
        render()
        status('已切换服务，音色未能同步。' + error.message, true)
        return
      }
    }
    paint(state)
    render()
    status(text)
  }
  for (const tab of el.querySelectorAll('[data-kind]'))
    tab.onclick = () => {
      kind = tab.dataset.kind
      status('')
      render()
    }
  field('profiles').onchange = summary
  for (const active of [true, false]) {
    q(active ? '.profile-export-active' : '.profile-export-saved').onclick = perform(async () => {
      const p = active ? current() : saved()
      if (
        !p ||
        !(await ask(
          '导出无密钥服务设置？',
          '仅保存 ' +
            providers[p.protocol].title +
            ' 的可移植参数与费率。不会写入账号、接口地址、目录、模板、样音、密钥或授权。',
          '选择保存位置',
        ))
      )
        return
      const result = await call('transferExport', {
        kind,
        id: active ? '' : p.id,
        revision: state.revision,
        confirmed: true,
      })
      if (result) status('导出完成，已保留' + result.retained + '。')
    })
  }
  q('.profile-import').onclick = perform(async () => {
    const result = await call('transferRead', { revision: state.revision })
    if (!result || !el.open) return
    if (
      !(await ask(
        '载入 ' + providers[result.protocol].title + ' 的设置草稿？',
        '文件已通过检查，包含' +
          result.retained +
          '。请补充缺少的接口和密钥，保存前当前服务保持不变。',
        '查看草稿',
      ))
    )
      return
    el.close()
    openTransfer(result)
  })
  q('.service-balance').onclick = perform(async () => {
    status('正在向 DeepSeek 查询余额…')
    const { available, currencies } = await call('balance', { revision: state.revision })
    status(
      [
        available ? '账户可用' : '账户不可用',
        ...currencies.map((c) => c.currency + ' ' + c.total),
      ].join(' · '),
      !available,
    )
  })
  q('.profile-rates').onclick = perform(async () => {
    const values = {}
    for (const node of el.querySelectorAll('input[type=number]')) {
      if (node.closest('label').hidden || node.closest('.service-bands')) continue
      if (!node.checkValidity()) throw new Error('请填写有效费率，免费填 0。')
      values[node.name] = node.value ? node.valueAsNumber : null
    }
    if (current()?.protocol === 'deepseek') values.offPeak = rates.read()
    if (
      values.price === 0 &&
      !(await ask('基础单价设为 0？', '服务商仍可能收费，零单价用量不占本机限额。', '确认更新'))
    )
      return
    await update('rates', values, '已更新当前费率。历史账单保持原值。')
  })
  q('.profile-save').onclick = perform(async () => {
    const name = field('title').value.trim()
    if (!name) throw new Error('请先填写配置名称。')
    if (
      !(await ask(
        '保存当前配置？',
        '保存当前生效的模型、音色、费率及其加密凭据或文件关联。未更新的费率不会保存。',
        '存为常用',
      ))
    )
      return
    await update('profileSave', { name, confirmed: true }, '已加入常用配置。')
    field('profiles').value = state.profiles.find((p) => p.kind === kind && p.name === name).id
    summary()
  })
  q('.service-primary').onclick = perform(async () => {
    const p = saved()
    if (!p) return
    if (
      !(await ask(
        '切换到「' + p.name + '」？',
        '当前配置将被替换。之后的' +
          (kind === 'chat' ? '文字请求' : '在线合成') +
          '将发送到 ' +
          p.host +
          ' 并使用 ' +
          p.model +
          '，沿用该配置的费率。' +
          (p.protocol === 'moss' ? '没有本机目录时将同步音色。' : '') +
          (state[kind]?.protocol !== p.protocol
            ? '切换协议时，本机保留原协议的设置与加密凭据，切回时可选择忘记。'
            : '需要保留的当前配置请先存为常用。'),
        '切换',
      ))
    )
      return
    await update(
      'profileApply',
      { id: p.id, confirmed: true, remember: true },
      '已切换到「' + p.name + '」。',
    )
  })
  q('.service-remove').onclick = perform(async () => {
    const p = saved()
    if (
      !p ||
      !(await ask(
        '删除常用配置「' + p.name + '」？',
        '同时删除这份配置中的凭据或文件关联。当前生效的服务、外部文件和云端音色都会保留。',
        '删除配置',
      ))
    )
      return
    await update('profileDelete', { id: p.id, confirmed: true }, '已删除这份常用配置。')
  })
  q('.profile-close').onclick = () => el.close()
  render()
  el.showModal()
}
