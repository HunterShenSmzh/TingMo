'use strict'

// One remembered configuration per protocol. It can be selected for encrypted
// export, but cannot be used as a synthesis route or billed while inactive.
function read(data, validate) {
  const rows = (data.providers ??= [])
  if (!Array.isArray(rows) || rows.length > 11) throw new Error()
  const used = new Set()
  for (const item of rows) {
    const { kind, value } = item
    if (!['chat', 'speech'].includes(kind)) throw new Error()
    const id = kind + '/' + value.protocol
    if (used.has(id) || data[kind]?.protocol === value.protocol) throw new Error()
    used.add(id)
    item.value = { ...validate(kind, value), secret: value.secret, linked: value.linked === true }
  }
}
function previous(data, kind, protocol) {
  return data[kind]?.protocol === protocol
    ? data[kind]
    : data.providers?.find((item) => item.kind === kind && item.value.protocol === protocol)?.value
}
function remove(data, kind, protocol) {
  const i = data.providers?.findIndex(
    (item) => item.kind === kind && item.value.protocol === protocol,
  )
  if (!(i >= 0)) return false
  data.providers.splice(i, 1)
  return true
}

function activate(data, kind, value, remember) {
  const current = data[kind]
  if (current && current.protocol !== value.protocol && remember === true) {
    // A stored reference never implies consent to send that sample again.
    const { references, emotionId, narratorRef, mossOwner, ...settings } = current
    if (settings.protocol === 'moss') settings.voices = settings.voices.slice(0, 1)
    ;(data.providers ??= []).push({ kind, value: settings })
  }
  remove(data, kind, value.protocol)
  data[kind] = value
}
module.exports = { read, previous, remove, activate }
