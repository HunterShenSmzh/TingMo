import { panel } from './dialog.mjs'
import { clearArt } from './visuals.mjs'
import { size } from './stats.mjs'

export async function removePanel(books, { canRemove, removed, reload, notify }) {
  const ids = books.map((b) => b.id)
  if (!ids.length || !(await canRemove(ids))) return
  const call = window.tingmo.call
  const p = panel(
    '移出书架',
    '<p class="removeNotice">将删除听墨书库中的副本、进度、书签、台本和录音关联。原始书籍和已导出的文件始终保留。</p>' +
      '<ul class="removeList"></ul>' +
      '<label class="audioChoice">同时清理本书音频<input type="checkbox" name="cleanAudio" checked disabled></label>' +
      '<p class="audioEstimate" role="status">正在核对全库录音…</p>' +
      '<p class="muted">含上一版和 MP3 副本。其他书共用的录音会保留。</p>',
    '继续确认',
  )
  p.el.classList.add('removeBooks')
  p.get('.submit').disabled = true
  for (const book of books) {
    const row = document.createElement('li')
    row.textContent = book.title
    p.get('.removeList').append(row)
  }
  const check = p.get('[name=cleanAudio]')
  const status = p.get('.audioEstimate')
  let review
  try {
    review = await call('removeBooks', { action: 'inspect', books: ids })
  } catch (e) {
    status.textContent = '暂时无法核对书籍，请稍后重试。'
    p.error(e.message)
    return
  }
  if (!p.el.open) return
  check.disabled = !review.audio?.files
  check.checked = !check.disabled
  p.get('.submit').disabled = false
  function update() {
    status.textContent = !review.audio
      ? '无法核对录音占用，本次将保留音频。'
      : check.checked
        ? review.audio.files + ' 个独占文件 · 预计释放 ' + size(review.audio.bytes)
        : (review.audio.files ? '保留音频文件' : '无独占录音') + ' · 预计释放 0 B'
  }
  check.onchange = update
  update()
  p.submit(async () => {
    if (!(await canRemove(ids))) return false
    const result = await call('removeBooks', {
      action: 'remove',
      books: ids,
      token: review.token,
      cleanAudio: check.checked,
    })
    if (result.cancelled) return
    p.close()
    for (const book of books) clearArt(book)
    const message =
      '已移出 ' +
      result.removed +
      ' 本书' +
      (result.released != null ? ' · 已释放 ' + size(result.released) : '') +
      (result.skipped ? ' · 已保留 ' + result.skipped + ' 个无法安全清理的文件' : '') +
      (result.cleanupFailed ? ' · 录音清理未完成，可在「统计与用量」核对' : '')
    try {
      await removed(ids)
    } catch {
      notify(message + '。工作区清理未完成，请重新启动后检查。')
      return
    } finally {
      await reload()
    }
    notify(message)
  })
}
