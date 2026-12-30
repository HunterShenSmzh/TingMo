import { moveSlot, appendToSeries } from './shelf-order.mjs'
import { seriesDropTargets } from './shelf-transfer.mjs'
import { groupNames, membershipPatch } from './shelf-groups.mjs'

export function shelfDrag({
  books,
  groups,
  enabled,
  slots,
  guard,
  saveOrder,
  manage,
  write,
  notify,
}) {
  const dropGroups = document.createElement('div')
  dropGroups.className = 'shelfDropGroups'
  dropGroups.hidden = true
  document.querySelector('.covers').after(dropGroups)
  let source, highlighted, timer
  const transfer = seriesDropTargets(document.querySelector('.home'), {
    books,
    guard,
    write,
    notify,
    finished: reset,
  })
  function mark(el, action) {
    if (el === highlighted && action === el.dataset.drop) return
    unmark()
    highlighted = el
    el.dataset.drop = action
  }
  function unmark() {
    clearTimeout(timer)
    timer = null
    if (highlighted) delete highlighted.dataset.drop
    highlighted = null
  }
  function reset() {
    transfer.clear()
    unmark()
    source?.button.classList.remove('dragged')
    source = null
    dropGroups.hidden = true
    dropGroups.replaceChildren()
  }
  function showGroups() {
    const names = groupNames(books(), groups?.())
    if (!names.length) return
    const multi = Array.isArray(source.slot.members[0].groups)
    for (const name of ['', ...names]) {
      const label = document.createElement('span')
      label.textContent = name ? (multi ? '加入 · ' : '移到 · ') + name : '移出所有分组'
      label.ondragover = (e) => {
        if (!source) return
        e.preventDefault()
        mark(label, 'group')
      }
      label.ondragleave = unmark
      label.ondrop = guard(async (e) => {
        if (!source) return
        e.preventDefault()
        const edits = source.slot.members.flatMap((b) => {
          const change = membershipPatch(b, { add: name, clear: !name })
          return Object.keys(change).length ? [{ book: b.id, ...change }] : []
        })
        reset()
        if (!edits.length) return notify('分组未变化')
        await write(edits)
        notify(name ? '已加入分组「' + name + '」' : '已移出所有分组')
      })
      dropGroups.append(label)
    }
    dropGroups.hidden = false
  }
  function install(button, slot) {
    button.draggable = true
    button.onkeydown = guard(async (e) => {
      if (!enabled() || !e.altKey || !['ArrowLeft', 'ArrowRight'].includes(e.key)) return
      e.preventDefault()
      const list = slots(),
        after = e.key === 'ArrowRight'
      const order = moveSlot(list, slot, list[list.indexOf(slot) + (after ? 1 : -1)], after)
      if (order) await saveOrder(order, slot.members[0])
    })
    button.ondragstart = (e) => {
      if (!enabled()) return e.preventDefault()
      source = { slot, button }
      e.dataTransfer.setData('application/x-tingmo-slot', String(slot.members[0].id))
      e.dataTransfer.effectAllowed = 'move'
      button.classList.add('dragged')
      showGroups()
    }
    button.ondragend = reset
    button.ondragover = (e) => {
      if (!source || slot === source.slot) return
      e.preventDefault()
      const rect = button.getBoundingClientRect()
      const ratio = (e.clientX - rect.left) / rect.width
      const center = ratio > 0.23 && ratio < 0.77
      const from = source.slot
      const eligible =
        center && !from.name && !from.members[0].series && (slot.name || !slot.members[0].series)
      if (eligible && (slot.name || e.shiftKey || button.dataset.drop === 'join')) {
        mark(button, 'join')
        if (slot.name && !timer)
          timer = setTimeout(() => transfer.begin(from.members[0], slot.name), 480)
        return
      }
      const action = ratio < 0.5 ? 'before' : 'after'
      if (!eligible) return mark(button, action)
      if (button !== highlighted || !timer) {
        mark(button, action)
        timer = setTimeout(() => mark(button, 'join'), 480)
      }
    }
    button.ondragleave = (e) => {
      if (highlighted === button && !button.contains(e.relatedTarget)) unmark()
    }
    button.ondrop = guard(async (e) => {
      if (!source || slot === source.slot) return
      e.preventDefault()
      const from = source.slot,
        action = button.dataset.drop
      reset()
      if (action === 'join') {
        if (!slot.name) return manage([slot.members[0], from.members[0]], 'series')
        await write(appendToSeries(from.members, books(), slot.name))
        notify('已添加到《' + slot.name + '》末尾')
        return
      }
      if (!action) return
      const order = moveSlot(slots(), from, slot, action === 'after')
      if (order) await saveOrder(order, from.members[0])
    })
  }
  return { install, reset }
}
