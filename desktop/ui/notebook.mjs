import { panel } from './dialog.mjs'

export async function notebook({ notify, guard, jump }) {
  const call = window.tingmo.call
  const p = panel(
    '书摘与笔记',
    '<input type="search" maxlength="256" placeholder="查找书名、原文或笔记"><div class="noteList"></div><div class="lineup"><button type="button" class="pageBack">上一页</button><button type="button" class="pageNext">下一页</button><small class="muted">点击原文回到书中</small></div>',
    '导出匹配项 · Markdown',
  )
  let start = 0,
    serial = 0,
    timer
  const query = p.get('input'),
    list = p.get('.noteList')
  const load = guard(async () => {
    const id = ++serial
    const { notes, more } = await call('notebook', { query: query.value, start })
    if (id !== serial || !p.el.open) return
    list.replaceChildren()
    p.get('.pageNext').disabled = !more
    p.get('.pageBack').disabled = !start
    p.get('.submit').disabled = !notes.length
    if (!notes.length)
      list.textContent = query.value
        ? '没有找到匹配的书摘。'
        : '在阅读页点书签，即可在这里整理笔记。'
    for (const note of notes) {
      const row = document.createElement('article')
      row.innerHTML =
        '<button class="noteOpen" type="button"><strong></strong><span></span><small class="muted"></small></button><button type="button" class="noteEdit">写笔记</button>'
      row.querySelector('strong').textContent = note.title + ' · ' + note.heading
      row.querySelector('span').textContent = note.label
      row.querySelector('small').textContent = note.note
      row.querySelector('.noteOpen').onclick = guard(() => {
        p.close()
        return jump(note)
      })
      row.querySelector('.noteEdit').onclick = () => {
        const edit = panel(
          '编辑笔记',
          '<p class="muted"></p><textarea name="note" maxlength="1000" rows="5"></textarea>',
        )
        edit.get('p').textContent = note.label
        edit.get('textarea').value = note.note || ''
        edit.submit(async (fields) => {
          await call('bookmark', { ...note, enabled: true, note: fields.note })
          await load()
        })
      }
      list.append(row)
    }
    list.scrollTop = 0
  })
  query.oninput = () => {
    clearTimeout(timer)
    serial++
    start = 0
    timer = setTimeout(load, 160)
  }
  p.get('.pageNext').onclick = () => {
    start += 100
    load()
  }
  p.get('.pageBack').onclick = () => {
    start = Math.max(0, start - 100)
    load()
  }
  p.submit(async () => {
    const result = await call('saveNotes', { query: query.value })
    if (!result) return false
    notify('已导出 ' + result.count + ' 条书摘')
  })
  await load()
}
