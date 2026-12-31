'use strict'
const { AsyncLocalStorage } = require('node:async_hooks')
const requests = new AsyncLocalStorage()

// Each renderer call owns its own set of persisted service holds. A late
// completion in a sibling task may never release this task's allowance.
async function measure(action) {
  const holds = new Map()
  const result = await requests.run(holds, action)
  const cost = [...holds.values()].reduce((a, b) => a + b.cost, 0)
  const outcomeUnknown = result.error && [...holds.values()].some((hold) => hold.pending)
  return { ...result, costMicros: cost, ...(outcomeUnknown ? { outcomeUnknown: true } : {}) }
}
function held(receipt) {
  requests.getStore()?.set(receipt, { cost: receipt.cost, pending: true })
}
function settled(receipt, actual) {
  const holds = requests.getStore()
  if (holds?.has(receipt))
    holds.set(receipt, { cost: actual?.cost ?? receipt.cost, pending: false })
}
module.exports = { measure, held, settled }
