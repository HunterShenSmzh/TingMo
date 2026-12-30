import { panel, textButton } from './dialog.mjs'
import { textEncodings } from './library-encodings.mjs'
import { clearArt } from './visuals.mjs'

export function editionOptions(parent, book, { canUpdateBook, refresh, notify, prefs }) {
  const network = book.format.startsWith('书源 · ')
  const controls = document.createElement('div')
  controls.className = 'editionActions'
  const fields = () => JSON.stringify([...new FormData(parent.get('form'))])
  const before = fields()
  function clean() {
    if (before === fields()) return true
    parent.error('资料尚未保存，请先保存本次修改。')
    return false
  }
  if (network) {
    const follow = textButton('检查源站更新', () => {
      if (!clean()) return
      parent.close()
      document
        .querySelector('.openSources')
        .dispatchEvent(new CustomEvent('check-subscription', { detail: book.id }))
    })
    controls.append(follow)
  }
  const compare = textButton(network ? '比较本地版本' : '更换原文件或补充章节', () => {
    if (clean()) openEdition(parent, book, { canUpdateBook, refresh, notify, prefs })
  })
  compare.className = 'compareEdition'
  controls.append(compare)
  parent.get('.panelBody').append(controls)
}

function openEdition(parent, book, { canUpdateBook, refresh, notify, prefs }) {
  const call = (action, params) =>
    window.tingmo.call('sources', { action, book: book.id, ...params })
  const p = panel(
    '比较本地版本',
    '<p class="muted editionBook"></p><p class="muted">选择同一本书的最新文件进行比较。原文件只读，旧版正文需要逐章匹配才能合并。压缩包请先取出单本书籍。</p>' +
      '<label>TXT 编码<select class="editionEncoding"></select></label>' +
      '<button type="button" class="chooseEdition">选择文件并比较</button>' +
      '<p class="editionStatus" role="status"></p>' +
      '<div class="editionPreview" hidden><strong></strong><p class="muted"></p><ol></ol>' +
      '<p class="editionWarning"></p><label class="editionCopy">另存为独立书籍<input type="checkbox" name="copy"></label></div>',
    '合并到原书',
  )
  p.el.classList.add('editionDialog')
  const q = p.get
  const status = q('.editionStatus'),
    copy = q('[name=copy]'),
    encoding = q('.editionEncoding')
  let plan
  q('.editionBook').textContent = '书架 · 《' + book.title + '》'
  for (const value of textEncodings) encoding.add(new Option(value, value))
  encoding.value = prefs.encoding || '自动'
  function reset() {
    plan = null
    p.error('')
    status.textContent = ''
    q('.editionPreview').hidden = true
    q('.submit').disabled = true
  }
  reset()
  encoding.onchange = reset
  copy.onchange = () => {
    q('.submit').textContent = copy.checked
      ? plan.equivalent
        ? '定位已有版本'
        : '另存到书架'
      : '合并到原书'
  }
  q('.chooseEdition').onclick = async () => {
    reset()
    p.busy(true)
    status.textContent = '正在比较原文和目录…'
    try {
      plan = await call('inspectEdition', { encoding: encoding.value })
      if (!plan || !p.el.open) {
        reset()
        return
      }
      status.textContent = plan.name + ' · ' + plan.format
      q('.editionPreview').hidden = false
      q('.editionPreview strong').textContent = '新文件 · 《' + plan.title + '》'
      q('.editionPreview .muted').textContent =
        '书架 ' +
        plan.before +
        ' 章 → 新文件 ' +
        plan.after +
        ' 章' +
        (plan.reason
          ? ''
          : ' · 新增 ' + (plan.after - plan.before) + ' 章 · 更新 ' + plan.retitled + ' 个标题')
      q('.editionPreview ol').replaceChildren(
        ...plan.preview.map((text) => {
          const line = document.createElement('li')
          line.textContent = text
          return line
        }),
      )
      q('.editionPreview ol').hidden = !plan.preview.length
      q('.editionWarning').textContent =
        plan.reason ||
        (plan.displaced
          ? '旧章节顺序已变化。已逐章核对正文，合并后将采用新文件的顺序。'
          : plan.reorders
            ? '插入新章节后，旧章节序号会随目录调整。'
            : '') + '合并保留书名和资料、读听进度、书摘、台本、标错、插图和录音。'
      q('.editionWarning').classList.toggle('conflict', Boolean(plan.reason))
      copy.checked = Boolean(plan.reason)
      q('.editionCopy').hidden = Boolean(plan.reason) || Boolean(plan.equivalent)
      copy.onchange()
      q('.submit').disabled = false
    } catch (error) {
      reset()
      p.error(error.message || '无法读取新版本。')
    } finally {
      p.busy(false)
    }
  }
  p.el.addEventListener('close', () => call('cancel').catch(() => {}))
  p.submit(async () => {
    if (!plan) return false
    const separate = copy.checked || Boolean(plan.reason)
    if (
      !separate &&
      canUpdateBook &&
      !(await canUpdateBook(book.id, { reorders: plan.reorders }))
    ) {
      p.error('请先停止播放并保存编辑。调整章节序号前还需处理本书待办和播放队列。')
      return false
    }
    status.textContent = separate ? '正在另存…' : '正在核对版本并合并章节…'
    try {
      const result = await call('saveEdition', {
        token: plan.token,
        mode: separate ? 'copy' : 'merge',
      })
      if (result.changed) clearArt({ id: result.id })
      await refresh(result.id)
      parent.close()
      notify(
        !result.changed
          ? '已定位同一版本'
          : separate
            ? '已另存，原书保持不变'
            : '已合并 · 新增 ' + result.added + ' 章',
      )
    } catch (error) {
      reset()
      throw error
    }
  })
}
