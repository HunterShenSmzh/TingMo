import { bandNames } from './services-rates.mjs'

const providers = {
  mobileTts: '手机语音服务',
  mobileChat: '手机文字服务',
  moss: 'MOSS',
  fish: 'Fish Audio',
  mimo: 'MiMo 语音',
  'mimo-chat': 'MiMo 文字',
  deepseek: 'DeepSeek',
  hub: 'AudioCppHub',
  openai: 'OpenAI 兼容',
  modern: 'OpenAI 兼容 · 新版',
  anthropic: 'Anthropic 兼容',
  custom: '自定义语音',
  legacy: '早期汇总',
}
const unitNames = {
  tokens: 'Token',
  requests: '次',
  milliseconds: '毫秒',
  characters: '字符',
  bytes: 'UTF-8 字节',
  mixed: '混合用量',
  units: '计量单位',
}
const purposes = {
  mobileTts: '手机语音用量',
  mobileChat: '手机模型用量',
  speech: '朗读合成',
  sample: '独立制样',
  chat: '台本识别',
  direction: 'AI 音效编排',
  translate: '翻译',
  brief: '声音描述',
  design: '声音设计',
  register: '注册音色',
  legacy: '早期汇总',
}
const numbers = [
  'calls',
  'units',
  'reported',
  'local',
  'unknown',
  'input',
  'cached',
  'written',
  'output',
  'characters',
]
const fmt = (n) => n.toLocaleString('zh-CN')
const money = (n) => (n / 1e6).toLocaleString('zh-CN', { maximumFractionDigits: 6 }) + ' 元'
export const providerTitle = (id) => (Object.hasOwn(providers, id) ? providers[id] : id)

const language = new Set(['chat', 'translate', 'brief', 'direction', 'mobileChat'])
const voice = new Set(['speech', 'sample', 'design', 'register', 'mobileTts'])
export function chargeKind(row) {
  if (language.has(row.kind)) return 'language'
  if (voice.has(row.kind)) return 'voice'
  return 'other'
}

// Protocol alone is the historical filter value. Keep it intact and scope
// every model by its provider, even when two providers use the same name.
const modelValue = (provider, model) => 'model:' + JSON.stringify([provider, model])
export function chargeScopes(rows) {
  const models = new Map()
  for (const { protocol, model } of rows) {
    if (!models.has(protocol)) models.set(protocol, new Set())
    if (model) models.get(protocol).add(model)
  }
  const compare = new Intl.Collator('zh-CN', { numeric: true }).compare
  const options = [
    { label: '全部服务', value: '' },
    { label: '语言模型', value: 'kind:language' },
    { label: '语音服务', value: 'kind:voice' },
  ]
  for (const provider of [...models.keys()].sort((a, b) =>
    compare(providerTitle(a), providerTitle(b)),
  )) {
    const title = providerTitle(provider)
    options.push({ label: title, value: provider })
    for (const model of [...models.get(provider)].sort(compare))
      options.push({ label: title + ' · ' + model, value: modelValue(provider, model) })
  }
  return options
}
export function acceptsCharge(row, scope) {
  if (!scope || scope === row.protocol) return true
  if (scope.startsWith('kind:')) return chargeKind(row) === scope.slice(5)
  return scope.startsWith('model:') && scope === modelValue(row.protocol, row.model)
}

export function chargesFor(row) {
  const gross = Math.round(row.spend * 1e6)
  const mixed = row.pending === null && row.unknown > 0
  const pending = mixed ? gross : Math.round((row.pending || 0) * 1e6)
  const difference =
    row.minimum == null ? 0 : Math.max(0, gross - pending - Math.round(row.minimum * 1e6))
  return {
    cost: gross - pending,
    pending,
    mixed: mixed ? 1 : 0,
    ...(difference ? { difference } : {}),
  }
}
function empty() {
  return { ...Object.fromEntries(numbers.map((key) => [key, 0])), cost: 0, pending: 0, mixed: 0 }
}
function add(group, row, charge) {
  for (const k of numbers) group[k] += row[k] ?? 0
  group.cost += charge.cost
  if (charge.difference) group.difference = (group.difference || 0) + charge.difference
  group.pending += charge.pending
  group.mixed += charge.mixed
}
// Aggregate the same dated records used by the chart. Never re-price past
// usage with the current tariff or add unlike service units together.
export function groupCharges(rows) {
  const groups = new Map()
  for (const row of rows) {
    const { protocol, model, unit, kind, band = 'flat' } = row
    const key = JSON.stringify([protocol, model, unit])
    if (!groups.has(key)) groups.set(key, { ...empty(), protocol, model, unit, parts: new Map() })
    const group = groups.get(key),
      partKey = JSON.stringify([kind, band])
    if (!group.parts.has(partKey)) group.parts.set(partKey, { ...empty(), kind, band })
    const charge = chargesFor(row)
    add(group, row, charge)
    add(group.parts.get(partKey), row, charge)
  }
  return [...groups.values()]
    .map((g) => ({ ...g, parts: [...g.parts.values()] }))
    .sort((a, b) => b.cost - a.cost || b.calls - a.calls || a.model.localeCompare(b.model))
}
export function displayCost(row) {
  return (row.calls && row.unknown === row.calls) || (row.mixed && !row.cost)
    ? '待核对'
    : row.difference
      ? money(row.cost - row.difference) + ' 至 ' + money(row.cost)
      : money(row.cost)
}
function quantity(row, unit) {
  if (unit === 'mixed') return fmt(row.calls) + ' 次'
  if (!row.units && row.calls === row.unknown) return '—'
  if (unit === 'milliseconds') return (row.units / 1000).toLocaleString('zh-CN') + ' 秒'
  return fmt(row.units) + ' ' + (unitNames[unit] || unit)
}
export function displayCharges(root, rows) {
  const groups = groupCharges(rows)
  const opened = new Set(
    [...root.querySelectorAll('details[open]')].map((node) => node.dataset.group),
  )
  root.hidden = !groups.length
  root.replaceChildren(
    ...groups.map((row) => {
      const details = document.createElement('details')
      details.dataset.group = JSON.stringify([row.protocol, row.model, row.unit])
      details.open = opened.has(details.dataset.group)
      details.innerHTML =
        '<summary><span><b></b><small></small></span><span></span><strong></strong></summary><div></div>'
      const summary = details.querySelector('summary')
      const heading = providerTitle(row.protocol)
      summary.querySelector('b').textContent = heading
      summary.querySelector('small').textContent = row.model
      summary.children[1].textContent = quantity(row, row.unit)
      summary.querySelector('strong').textContent = displayCost(row)
      summary.title = heading + ' · ' + row.model + ' · 点按查看分项'
      const body = details.querySelector('div')
      for (const part of row.parts) {
        const line = document.createElement('p')
        const heading = document.createElement('b')
        const counts = [
          part.reported && '接口回报 ' + fmt(part.reported),
          part.local && '本机计量 ' + fmt(part.local),
          part.unknown && '待核对 ' + fmt(part.unknown),
        ]
          .filter(Boolean)
          .join(' · ')
        heading.textContent = [
          purposes[part.kind] || part.kind,
          row.unit === 'tokens' && bandNames[part.band],
          quantity(part, row.unit),
          displayCost(part),
        ]
          .filter(Boolean)
          .join(' · ')
        line.append(heading, document.createTextNode(counts + ' 次'))
        if (part.input || part.output) {
          const tokens = document.createElement('span')
          tokens.textContent = [
            '输入 ' + fmt(part.input),
            '命中 ' + fmt(part.cached),
            '未命中 ' + fmt(part.input - part.cached - part.written),
            part.written && '写入 ' + fmt(part.written),
            '输出 ' + fmt(part.output) + ' Token',
          ]
            .filter(Boolean)
            .join(' · ')
          line.append(tokens)
        }
        if (part.pending) {
          const note = document.createElement('span')
          note.textContent =
            (part.mixed ? '旧账与预留未分开，待核对 ' : '未确认的预留 ') +
            money(part.pending) +
            '，未计入费用。'
          line.append(note)
        }
        body.append(line)
      }
      return details
    }),
  )
}
