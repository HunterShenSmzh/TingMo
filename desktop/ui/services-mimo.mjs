// The renderer only sees profile names and opaque identifiers, never a saved key.
export function mimoSharing(root, kind, onChange) {
  const source = document.createElement('select')
  source.setAttribute('aria-label', 'MiMo 密钥来源')
  const inputs = []
  const refresh = () => {
    for (const box of inputs) {
      box.disabled = box.value === source.value
      if (box.disabled) box.checked = false
    }
    onChange()
  }
  source.onchange = refresh
  return {
    show(state, protocol, enabled) {
      inputs.length = 0
      root.replaceChildren()
      const rows = ['speech', 'chat']
        .filter((k) => k !== kind && state[k])
        .map((id) => ({ ...state[id], id, name: id === 'chat' ? '当前文字模型' : '当前语音服务' }))
      const list = [...rows, ...state.profiles].filter((p) =>
        ['mimo', 'mimo-chat'].includes(p.protocol),
      )
      root.hidden =
        !enabled || !state.secure || !['mimo', 'mimo-chat'].includes(protocol) || !list.length
      source.replaceChildren(new Option('沿用当前栏的密钥或文件', ''))
      if (root.hidden) return
      const summary = document.createElement('summary')
      summary.textContent = 'MiMo 共用密钥'
      const label = document.createElement('label')
      label.append('选用已保存的密钥', source)
      const hint = document.createElement('small')
      hint.textContent =
        '也可以勾选下方的服务，一并更新它们的密钥。只修改这一次。关联文件会继续按需读取。'
      root.append(summary, label, hint)
      for (const row of list) {
        const title = row.name + ' · ' + row.model
        if (row.hasKey) source.add(new Option(title + (row.linked ? ' · 文件' : ''), row.id))
        const option = document.createElement('label')
        option.className = 'service-toggle'
        const box = document.createElement('input')
        box.type = 'checkbox'
        box.value = row.id
        inputs.push(box)
        option.append(box, title)
        root.append(option)
      }
      label.hidden = source.options.length === 1
    },
    usingSaved: () => !!source.value,
    clear() {
      source.value = ''
      for (const box of inputs) box.checked = false
    },
    choice() {
      const targets = inputs.filter((b) => b.checked && !b.disabled).map((b) => b.value)
      if (root.hidden || (!source.value && !targets.length)) return
      return { source: source.value, targets, confirmed: true }
    },
  }
}
