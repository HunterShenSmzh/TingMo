'use strict'

// Sharing is an explicit, one-time change. Each destination gets a newly scoped
// protected value. A linked file remains a reference, never a copy of its key.
function mimoKeys({ data, kind, draft, choice, endpoint, open, seal, validate }) {
  const failure = () => {
    throw Error('请重新核对小米 MiMo 服务和共用密钥的配置。')
  }
  const eligible = (p) =>
    ['mimo', 'mimo-chat'].includes(p?.protocol) && p.url === endpoint && p.auth === 'Bearer'
  const find = (id) => {
    if (!id || typeof id !== 'string' || id === kind) failure()
    const saved = data.profiles.find((x) => x.id === id)
    const row = saved ? saved.value : id === 'speech' || id === 'chat' ? data[id] : null
    if (!eligible(row)) failure()
    return { row, saved }
  }
  const { source, targets } = choice
  if (
    choice.confirmed !== true ||
    !eligible(draft) ||
    typeof source !== 'string' ||
    !Array.isArray(targets) ||
    targets.length > 101 ||
    new Set(targets).size !== targets.length ||
    (!source && !targets.length) ||
    targets.includes(source)
  )
    failure()
  const from = source ? find(source).row : draft
  if (!from.secret) failure()
  const value = open(from)
  const payload = value.path ? { path: value.path } : { key: value.key }
  if (
    value.path
      ? !from.linked || typeof value.path !== 'string'
      : !value.key || from.linked || typeof value.key !== 'string'
  )
    failure()
  const assign = (p) => {
    p.secret = seal(p, payload)
    p.linked = Boolean(value.path)
  }
  if (source) assign(draft)
  for (const id of targets) {
    const { row, saved } = find(id)
    // New credentials never inherit a previous account's reference bindings.
    const p = validate(saved?.kind || id, row)
    assign(p)
    if (saved) saved.value = p
    else data[id] = p
  }
}
module.exports = { mimoKeys }
