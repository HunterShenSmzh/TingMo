const measured = new Set(['services', 'speakCue', 'speakGroup', 'retakeCue'])

// One reservation may cover a group, parallel requests or a local cancellation.
// Closing a wave is the only point where unused credit becomes available.
export function allowance(call, metered, commit) {
  let wave
  function begin(estimate) {
    if (wave) throw Error('上一组用量尚未结算。')
    if (!Number.isSafeInteger(estimate) || estimate < 0) throw Error('预估金额无效。')
    wave = { estimate, cost: 0, unknown: false }
  }
  async function send(method, p) {
    if (!wave || !measured.has(method) || !metered) return call(method, p)
    const current = wave
    let response
    try {
      response = await metered(method, p)
    } catch (e) {
      current.unknown = true
      throw Object.assign(Error(e.message, { cause: e }), { outcomeUnknown: true })
    }
    const { value, error, status, costMicros, outcomeUnknown } = response
    if (!Number.isSafeInteger(costMicros) || costMicros < 0) current.unknown = true
    else current.cost += costMicros
    if (error)
      throw Object.assign(Error(error), {
        httpStatus: status,
        outcomeUnknown: !!(outcomeUnknown || !Number.isSafeInteger(costMicros) || costMicros < 0),
      })
    return value
  }
  async function finish() {
    if (!wave) return
    const { cost, estimate, unknown } = wave
    wave = null
    if (!metered) return
    const delta = (unknown ? Math.max(cost, estimate) : cost) - estimate
    if (delta) await commit(delta)
  }
  return { begin, send, finish }
}

export async function reconcileAllowance(entry, delta, save) {
  const prior = entry.spent || 0
  const next = prior + delta
  if (!Number.isSafeInteger(next) || next < 0) throw Error('请核对这批服务用量。')
  entry.spent = next
  try {
    await save()
  } catch (e) {
    // Retain the more conservative amount even when a settings write fails.
    entry.spent = Math.max(prior, next)
    throw e
  }
}
