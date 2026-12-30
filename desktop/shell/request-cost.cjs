'use strict'
const { AsyncLocalStorage } = require('node:async_hooks')
const requests = new AsyncLocalStorage()

// Each renderer call owns its own set of persisted service holds. A late
// completion in a sibling task may never release this task's allowance.
async function measure(action) {
  const holds = new Map()
  const result = await requests.run(holds, action)
  const cost = [...holds.values()].reduce((a, b) => a + b, 0)
  return { ...result, costMicros: cost }
}
function held(receipt) {
  requests.getStore()?.set(receipt, receipt.cost)
}
function settled(receipt, actual) {
  const holds = requests.getStore()
  if (holds?.has(receipt)) holds.set(receipt, actual?.cost ?? receipt.cost)
}
module.exports = { measure, held, settled }
