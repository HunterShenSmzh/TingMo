'use strict'

// Aggregate only numeric counters and public model identifiers. Never include
// the speech/analysis object, role names, source text, headers or URLs.
const million = 1_000_000
const counters = [
  'calls',
  'spend',
  'characters',
  'units',
  'input',
  'output',
  'cached',
  'written',
  'reported',
  'local',
  'unknown',
]
const keys = ['day', 'kind', 'protocol', 'model', 'unit', 'book', 'batchId']
const bands = ['flat', 'peak', 'off', 'weekday']
const empty = () => Object.fromEntries(counters.map((key) => [key, 0]))

function usageScope({ book, batchId } = {}) {
  if (book != null && (!Number.isSafeInteger(book) || book < 0)) throw new Error('书籍编号无效。')
  if (batchId != null && (typeof batchId !== 'string' || !/^[a-z0-9._-]{0,96}$/i.test(batchId)))
    throw new Error('批次编号无效。')
  return { book: book || 0, batchId: batchId || '' }
}
function total(n, amount) {
  const value = n + amount
  if (!Number.isSafeInteger(value) || value < 0)
    throw new Error('用量统计超出范围，请检查服务计价。')
  return value
}
function apply(data, row, changes) {
  for (const [key, n] of Object.entries(changes)) {
    row[key] = total(row[key], n)
    if (
      data.usage.date === row.day &&
      ['calls', 'characters', 'input', 'output', 'spend'].includes(key)
    )
      data.usage[key] = total(data.usage[key], n)
  }
}
function initLedger(data) {
  if (data.ledger === undefined) {
    data.ledger = []
    const { date, calls, spend, characters, input, output } = data.usage
    if (calls || spend)
      data.ledger.push({
        ...empty(),
        day: date,
        kind: 'legacy',
        protocol: 'legacy',
        model: '早期汇总',
        unit: 'mixed',
        book: 0,
        batchId: '',
        calls,
        spend,
        characters,
        input,
        output,
        unknown: calls,
      })
    return
  }
  if (
    !Array.isArray(data.ledger) ||
    data.ledger.some(
      (row) =>
        !counters.every((key) => Number.isSafeInteger(row[key]) && row[key] >= 0) ||
        !keys.every((key) =>
          key === 'book' ? Number.isSafeInteger(row.book) : typeof row[key] === 'string',
        ) ||
        row.model.includes('://') ||
        !bands.includes(row.band ?? 'flat') ||
        (row.separate !== undefined && row.separate !== true) ||
        (row.pending != null &&
          (!Number.isSafeInteger(row.pending) || row.pending < 0 || row.pending > row.spend)) ||
        row.model.length > 160 ||
        row.calls !== row.reported + row.local + row.unknown,
    )
  )
    throw new Error('用量记录格式有误。')
  for (const row of data.ledger) {
    row.band ??= 'flat'
    // Older mixed rows do not distinguish provisional charges from settled
    // amounts. Never split them by an assumed proportion.
    if (!row.unknown) row.pending = 0
    else if (row.pending === undefined)
      row.pending = row.calls === row.unknown && row.kind !== 'legacy' ? row.spend : null
  }
}
function find(data, receipt) {
  return data.ledger.find(
    (row) =>
      row.separate === receipt.separate &&
      (row.band ?? 'flat') === (receipt.band ?? 'flat') &&
      keys.every((key) => row[key] === receipt[key]),
  )
}
function hold(data, source, cost) {
  const { kind, protocol, model, unit = 'characters', characters = 0, units = characters } = source
  const receipt = {
    day: data.usage.date,
    kind,
    protocol,
    model,
    unit,
    band: source.band ?? 'flat',
    ...usageScope(source),
    cost,
    characters,
    units,
  }
  let row = find(data, receipt)
  // A pre-migration receipt (for example a queued Hub job) must still
  // settle against its original row. Put only later holds in a fresh row.
  if (row?.pending === null) {
    receipt.separate = true
    row = find(data, receipt)
  }
  if (!row) {
    row = {
      ...empty(),
      ...(receipt.separate ? { separate: true } : {}),
      day: receipt.day,
      kind,
      protocol,
      model,
      unit,
      book: receipt.book,
      batchId: receipt.batchId,
      band: receipt.band,
      pending: 0,
    }
    data.ledger.push(row)
  }
  apply(data, row, { calls: 1, spend: cost, characters, units, unknown: 1 })
  if (row.pending != null) row.pending = total(row.pending, cost)
  return receipt
}
// A confirmed refusal never became a billable call. Undo only this receipt,
// preserving other in-flight requests sharing the same book and ledger row.
function release(data, receipt) {
  const row = find(data, receipt)
  apply(data, row, {
    calls: -1,
    spend: -receipt.cost,
    characters: -receipt.characters,
    units: -receipt.units,
    unknown: -1,
  })
  if (row.pending != null) row.pending = total(row.pending, -receipt.cost)
  if (!row.calls) data.ledger.splice(data.ledger.indexOf(row), 1)
}

// Corrections always refer to the original day, including replies crossing
// midnight. Amounts are stored in millionths of a yuan at request-time rates.
function settle(data, receipt, actual = {}) {
  const row = find(data, receipt)
  const {
    input = 0,
    output = 0,
    cached = 0,
    written = 0,
    characters = receipt.characters,
    units = receipt.units,
    cost = receipt.cost,
    reported = false,
  } = actual
  apply(data, row, {
    input,
    output,
    cached,
    written,
    characters: characters - receipt.characters,
    units: units - receipt.units,
    spend: cost - receipt.cost,
    unknown: -1,
    [reported ? 'reported' : 'local']: 1,
  })
  if (row.pending != null) row.pending = total(row.pending, -receipt.cost)
  if (!row.unknown) row.pending = 0
}
// History is immutable. It must never participate in reservations, invoice
// settlement, job resumption, or the current device's daily spending ceiling.
function portable(rows = []) {
  if (!Array.isArray(rows) || rows.length > 100000) throw Error('历史用量格式有误。')
  const fail = () => {
    throw Error('历史用量格式有误。')
  }
  const result = rows.map((row) => {
    const { day, kind, protocol, unit, book, band = 'flat' } = row
    if (
      !/^\d{4}-\d{2}-\d{2}$/.test(day) ||
      !Number.isFinite(Date.parse(day)) ||
      !new Date(day).toISOString().startsWith(day) ||
      !Number.isSafeInteger(book) ||
      book < 0 ||
      ![kind, protocol, unit].every(
        (v) =>
          typeof v === 'string' &&
          /^[a-zA-Z][a-zA-Z0-9-]{0,31}$/.test(v) &&
          !['constructor', 'prototype', 'toString'].includes(v),
      )
    )
      fail()
    const name = row.model
    const model =
      typeof name === 'string' &&
      /^[\p{L}\p{N} _+.()-]{1,160}$/u.test(name) &&
      !/(?:sk-|bearer\s|[a-z0-9_-]{40,})/i.test(name)
        ? name
        : '其他模型'
    const projected = {
      day,
      kind,
      protocol,
      unit,
      model,
      book,
      band,
      batchId: '',
      pending: row.pending,
    }
    for (const field of counters) projected[field] = row[field]
    if (row.minimum != null) {
      if (!Number.isSafeInteger(row.minimum) || row.minimum < 0 || row.minimum > row.spend) fail()
      projected.minimum = row.minimum
    }
    return projected
  })
  initLedger({ ledger: result })
  return result
}
function report(data, params) {
  const rows = (data.history?.length ? [...data.history, ...data.ledger] : data.ledger).filter(
    (row) =>
      (params.band == null || params.band === (row.band ?? 'flat')) &&
      keys.every((key) => params[key] == null || params[key] === row[key]),
  )
  const totals = empty()
  for (const row of rows) for (const key of counters) totals[key] += row[key]
  totals.pending = rows.some((r) => r.pending == null && r.unknown)
    ? null
    : rows.reduce((n, r) => n + (r.pending || 0), 0)
  const currency = (record) => ({
    ...record,
    spend: record.spend / million,
    ...(record.minimum != null ? { minimum: record.minimum / million } : {}),
    pending: record.pending == null ? null : record.pending / million,
  })
  return {
    rows: rows.sort((a, b) => b.day.localeCompare(a.day)).map(currency),
    totals: currency(totals),
  }
}

function balance(bytes) {
  try {
    const result = JSON.parse(bytes.toString('utf8'))
    if (
      typeof result?.is_available !== 'boolean' ||
      !Array.isArray(result.balance_infos) ||
      result.balance_infos.length > 12
    )
      throw new Error()
    const currencies = result.balance_infos.map((item) => {
      const currency = item.currency
      const raw = item.total_balance
      if (
        typeof currency !== 'string' ||
        !/^[A-Z]{3}$/.test(currency) ||
        !['number', 'string'].includes(typeof raw) ||
        !/^-?\d{1,12}(\.\d{1,10})?$/.test(String(raw))
      )
        throw new Error()
      return { currency, total: Number(raw) }
    })
    return { available: result.is_available, currencies }
  } catch {
    throw new Error('无法读取 DeepSeek 余额，请稍后再试。')
  }
}
module.exports = { usageScope, initLedger, hold, release, settle, report, balance, portable }
