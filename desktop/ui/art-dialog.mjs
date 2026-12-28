import { clearArt, decodeArt, drawBackdrop, drawJacket, jacket, loadArt } from './visuals.mjs'

export function artDialog({ prefs, saved }) {
  const dialog = document.querySelector('.artDialog')
  const q = (s) => dialog.querySelector(s)
  const call = window.tingmo.call
  let book, draft, cover, banner, busy
  function render() {
    drawBackdrop(q('.artWide'), book, cover, banner)
    drawJacket(q('.artPortrait'), book, cover)
    const custom = 'cover' in draft ? !!draft.cover : book.cover
    q('.coverInfo').textContent = custom
      ? '自选封面'
      : book.original
        ? '书籍原封面'
        : '听墨原创插画'
    q('.bannerInfo').textContent = banner
      ? '优先使用独立横幅'
      : cover
        ? '根据封面自动取色'
        : '随书切换场景'
    q('[data-clear=cover]').disabled = !custom
    q('[data-clear=banner]').disabled = !banner
    q('.artSave').disabled = !Object.keys(draft).length
    q('.artNote').textContent =
      prefs.backdrop !== 'auto'
        ? '已启用固定背景。在设置中切换为「跟随书籍封面」即可显示上方背景。'
        : !book.id
          ? '保存时会把这本样书加入我的书架。'
          : '支持 12 MiB 以内的 JPG、PNG。横幅建议使用 3∶1 的横图。'
  }
  function operation(fn) {
    return async () => {
      if (busy) return
      busy = true
      dialog.setAttribute('aria-busy', 'true')
      try {
        await fn()
      } catch (e) {
        q('.artNote').textContent = e.message || '图片不可用，请换一张。'
      } finally {
        busy = false
        dialog.removeAttribute('aria-busy')
      }
    }
  }
  for (const slot of ['cover', 'banner']) {
    q('[data-choose=' + slot + ']').onclick = operation(async () => {
      const result = await call('chooseImage', { slot })
      if (!result) return
      const art = await decodeArt(result.image)
      draft[slot] = result.image
      if (slot === 'cover') cover = art
      else banner = art
      render()
    })
    q('[data-clear=' + slot + ']').onclick = operation(async () => {
      draft[slot] = null
      if (slot === 'cover') cover = await loadArt(book, 'original')
      else banner = null
      render()
    })
  }
  q('.artClose').onclick = q('.artCancel').onclick = () => {
    if (!busy) dialog.close()
  }
  dialog.oncancel = (e) => {
    if (busy) e.preventDefault()
  }
  dialog.onclose = () => {
    draft = cover = banner = book = null
  }
  q('.artSave').onclick = operation(async () => {
    const id = book.id ?? (await call('sample', { index: book.index })).id
    const updated = await call('saveImages', { book: id, ...draft })
    clearArt(updated)
    await saved(updated)
    dialog.close()
  })
  return async (target) => {
    if (dialog.open || busy) return
    book = target
    draft = {}
    q('.artBook').textContent = book.title
    ;[cover, banner] = await Promise.all([jacket(book), loadArt(book, 'banner')])
    render()
    dialog.showModal()
  }
}
