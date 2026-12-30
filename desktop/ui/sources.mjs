import { panel, textButton } from './dialog.mjs'
import { sourceManager, rankHits, chapterMatches } from './sources-editor.mjs'

export function chapterRange(raw, count) {
  const selected = new Set()
  for (const part of raw.trim().split(/[,，]/)) {
    const match = part.trim().match(/^(\d+)(?:\s*[-~至]\s*(\d+))?$/u)
    if (!match) throw new Error('请输入章节序号或范围，例如 1-10,12。')
    const first = Number(match[1]),
      last = Number(match[2] || match[1])
    if (first < 1 || last < first || last > count)
      throw new Error('请输入 1 到 ' + count + ' 之间的升序范围。')
    for (let i = first - 1; i < last; i++) {
      selected.add(i)
      if (selected.size > 100) throw new Error('一次最多保存 100 章。')
    }
  }
  return selected
}

export function missingChapters(total, saved, maximum = 100) {
  const seen = new Set(saved)
  const picked = new Set()
  for (let index = 0; index < total && picked.size < maximum; index++)
    if (!seen.has(index)) picked.add(index)
  return picked
}

export function sourcePanel({ guard, notify, open, refresh, canUpdateBook }) {
  const call = (action, params = {}) => window.tingmo.call('sources', { action, ...params })
  const trigger = document.querySelector('.openSources')
  const show = guard(async (subscription) => {
    const d = panel(
      '网络书源',
      `
      <div class="srcWork">
        <div class="srcHome">
          <p class="muted">只使用可信的公开静态书源，保存有权使用的文字。搜索词和页面请求会发送到所选站点。</p>
          <section class="srcFollows" hidden>
            <h3>本地追更书架</h3>
            <p class="muted">点击检查缺章时才会访问原站。已保存的正文和录音不会被覆盖。</p>
            <div class="srcFollowing"></div>
          </section>
          <details class="srcConfig">
            <summary>管理书源与导入导出</summary>
            <div class="srcProfiles"></div>
            <p>可粘贴或选择听墨 JSON、开源阅读的部分基础 CSS 规则。仅支持同站 HTTPS，无登录、脚本或自定义请求头。</p>
            <p class="muted">站点规则按设备保存。换机前请另行导出规则，到新设备后重新导入对应站点即可检查缺章。已下载的正文可离线阅读。</p>
            <textarea class="srcRaw" spellcheck="false" maxlength="1048576" rows="4" aria-label="书源 JSON 规则" placeholder="在这里粘贴规则对象或数组"></textarea>
            <div class="srcTools"><button type="button" class="srcNew">新建规则</button><button type="button" class="srcFile">选择 JSON</button>
              <button type="button" class="srcParse">检查粘贴内容</button>
              <button type="button" class="srcExport">导出本机规则</button>
            </div>
            <p class="srcReview"></p>
            <button type="button" class="primary srcStore" hidden>保存到本机</button>
          </details>
          <div class="srcSearch" hidden>
            <select class="srcSite" aria-label="书源站点"></select>
            <div class="srcTools"><input type="search" class="srcQuery" maxlength="100" aria-label="书源关键词" placeholder="书名或作者"/>
              <button type="button" class="srcSearchURL">预览地址</button>
              <button type="button" class="srcFind primary">搜索</button>
            </div>
            <div class="srcHits"></div>
            <div class="srcTools srcPages" hidden>
              <button type="button" class="srcPrev">上一页</button><small></small><button type="button" class="srcNext">下一页</button>
            </div>
          </div>
        </div>
        <div class="srcBook" hidden>
          <div class="srcTools"><button type="button" class="srcBack">返回结果</button><small class="srcFrom muted"></small><button type="button" class="srcBookURL">书籍地址</button></div>
          <h3></h3><p class="srcIntro muted"></p>
          <p class="srcSummary muted"></p>
          <p class="srcConflict" hidden></p>
          <div class="srcTools"><button type="button" class="srcMissing">选取缺章</button>
            <button type="button" class="srcRead" hidden>打开本地版</button></div>
          <div class="srcTools">
            <input class="srcRange" aria-label="章节序号范围" placeholder="例如 1-10,12"/>
            <button type="button" class="srcSelect">按序号选章</button>
            <button type="button" class="srcClear">清空</button>
          </div>
          <input class="srcChapterFilter" type="search" aria-label="查找章节" placeholder="输入章名或序号查找，保留已选章节" maxlength="120"/>
          <div class="srcCatalog"></div>
          <div class="srcTools srcBrowse"><button type="button" class="srcEarlier">上一组</button>
            <small></small><button type="button" class="srcLater">下一组</button></div>
          <div class="srcPreview" hidden><strong></strong><p tabindex="0"></p></div>
          <div class="srcTools srcSaveBar"><small class="muted">逐章保存到本地。停止后已导入的章节会保留，重试只补缺章。单独另存会等全部读取成功。</small>
            <button type="button" class="srcSeparate" disabled>单独另存</button>
            <button type="button" class="srcSave primary" disabled>保存所选</button></div>
        </div>
      </div>
      <div class="srcWait" role="status" hidden><span></span><button class="srcStop" type="button" hidden>停止</button></div>`,
      '',
    )
    d.el.classList.add('sourcePanel')
    const q = d.get
    let rules = [],
      search,
      book,
      first = 0,
      page = 1,
      selection = new Set(),
      saved = new Set(),
      follows = [],
      busy = false
    const site = q('.srcSite'),
      query = q('.srcQuery')
    d.el.addEventListener('close', () => call('cancel').catch(() => {}))
    q('.srcStop').onclick = guard(async () => {
      const result = await call('stop')
      if (!result.stopped) notify('当前步骤正在本地完成。')
    })
    async function run(label, task, network = false) {
      if (busy) return
      busy = true
      d.error('')
      q('.srcWork').inert = true
      q('.srcWait span').textContent = label
      q('.srcStop').hidden = !network
      q('.srcWait').hidden = false
      try {
        await task()
      } catch (error) {
        if (d.el.open) d.error(error.message)
      } finally {
        busy = false
        q('.srcWork').inert = false
        q('.srcWait').hidden = true
      }
    }
    function reset() {
      q('.srcHits').replaceChildren()
      q('.srcPages').hidden = true
      search = null
    }
    function address(params) {
      return run('正在本机核对地址…', async () => {
        const { url } = await call('address', params)
        if (!d.el.open) return
        const preview = panel(
          '地址预览',
          '<p class="muted">只显示地址，不会打开网页或发送请求。</p><textarea readonly class="srcAddress" aria-label="地址" rows="4"></textarea>',
          '完成',
        )
        preview.get('.srcAddress').value = url
        preview.get('.srcAddress').select()
        preview.submit(() => true)
      })
    }
    const manager = sourceManager({
      q,
      call,
      run,
      address,
      onChange: (list, origin, stay) => {
        clearReview()
        sites(list, origin)
        if (stay) q('.srcConfig').open = true
        notify('已更新本机书源。')
      },
      search: (origin) => {
        site.value = origin
        q('.srcConfig').open = false
        reset()
        query.focus()
      },
    })
    function sites(list, origin) {
      rules = list
      const active = rules.filter((r) => !r.disabled)
      site.replaceChildren(...active.map((r) => new Option(r.name + ' · ' + r.origin, r.origin)))
      if (active.some((r) => r.origin === origin)) site.value = origin
      q('.srcSearch').hidden = !active.length
      q('.srcExport').disabled = !rules.length
      q('.srcConfig').open = !active.length
      manager(rules)
      paintSubscriptions()
      reset()
    }
    function paintSubscriptions() {
      q('.srcFollows').hidden = !follows.length
      q('.srcFollowing').replaceChildren()
      for (const item of follows) {
        const row = document.createElement('div')
        const rule = rules.find((rule) => rule.origin === item.host)
        const available = rule && !rule.disabled
        const read = textButton(item.title, () => readLocal(item.id))
        read.className = 'srcLocalBook'
        const detail = document.createElement('small')
        detail.textContent = item.host + ' · 已存 ' + item.count + ' 章'
        read.append(detail)
        const check = textButton(available ? '检查缺章' : rule ? '前往启用' : '导入站点规则', () =>
          available ? details(null, item.id) : showMissingRule(item.host, rule),
        )
        check.className = 'srcRefresh'
        row.append(read, check)
        q('.srcFollowing').append(row)
      }
    }
    function showMissingRule(host, rule) {
      q('.srcConfig').open = true
      const target = [...q('.srcProfiles').children].find((el) => el.dataset.site === host)
      const control = target?.querySelector('.srcEnable') || q('.srcRaw')
      control.scrollIntoView({ block: 'center' })
      control.focus({ preventScroll: true })
      d.error(
        rule
          ? '请启用 ' + host + ' 后再检查缺章。'
          : '请导入 ' + host + ' 的规则。书架中的离线正文仍可阅读。',
      )
    }
    function readLocal(id) {
      return run('正在打开本地书籍…', async () => {
        await open({ id })
        d.close()
      })
    }
    function clearReview() {
      q('.srcReview').textContent = ''
      q('.srcStore').hidden = true
    }
    const parse = (file) =>
      run('正在本机检查规则…', async () => {
        clearReview()
        const result = await call('parse', file ? { file: true } : { raw: q('.srcRaw').value })
        if (!result) return
        const names = result.rules.map(
          (r) =>
            r.name +
            ' · ' +
            r.origin +
            (rules.some((s) => s.origin === r.origin) ? '（更新同站规则）' : ''),
        )
        q('.srcReview').textContent = [...names, ...result.errors].join('\n')
        q('.srcStore').hidden = !names.length
        q('.srcStore').textContent = '保存 ' + names.length + ' 条可用规则'
        q('.srcStore').onclick = () =>
          run('正在保存规则…', async () => {
            const saved = await call('store')
            sites(saved.rules, result.rules[0].origin)
            q('.srcRaw').value = ''
            clearReview()
            notify('已保存本机书源')
          })
      })
    q('.srcRaw').oninput = clearReview
    q('.srcFile').onclick = () => parse(true)
    q('.srcParse').onclick = () => parse(false)
    q('.srcExport').onclick = () =>
      run('正在导出规则…', async () => {
        const result = await call('export')
        if (result) notify('已导出 ' + result.count + ' 条书源规则')
      })
    const find = (number) =>
      run(
        '正在搜索 ' + site.value + '…',
        async () => {
          reset()
          search = await call('search', {
            origin: site.value,
            query: query.value.trim(),
            page: number,
          })
          page = number
          q('.srcConfig').open = false
          const list = q('.srcHits')
          if (!search.hits.length) list.textContent = '本页没有匹配的书籍。'
          for (const { hit: item, index: i } of rankHits(search.hits, query.value)) {
            const line = document.createElement('div')
            line.className = 'srcHit'
            const button = textButton(item.title, () => details(i))
            const author = document.createElement('small')
            author.textContent = item.author
            button.append(author)
            const inspect = textButton('地址', () =>
              address({ kind: 'hit', id: search.id, index: i }),
            )
            inspect.className = 'srcURL'
            line.append(button, inspect)
            list.append(line)
          }
          q('.srcPages').hidden = !rules.find((r) => r.origin === site.value)?.paged
          q('.srcPages small').textContent = '第 ' + page + ' 页'
          q('.srcPrev').disabled = page === 1
          q('.srcNext').disabled = !search.hits.length || page === 1000
        },
        true,
      )
    site.onchange = query.oninput = reset
    q('.srcSearchURL').onclick = () =>
      address(
        query.value.trim()
          ? {
              kind: 'search',
              origin: site.value,
              query: query.value.trim(),
              page: search ? page : 1,
            }
          : { kind: 'site', origin: site.value },
      )
    q('.srcFind').onclick = () => find(1)
    q('.srcPrev').onclick = () => find(page - 1)
    q('.srcNext').onclick = () => find(page + 1)
    query.onkeydown = (event) => {
      if (event.key === 'Enter' && !event.isComposing) {
        event.preventDefault()
        find(1)
      }
    }
    function details(index, existing) {
      return run(
        '正在读取目录…',
        async () => {
          book = existing
            ? await call('refresh', { book: existing })
            : await call('details', { id: search.id, index, track: true })
          saved = new Set(book.saved)
          q('.srcConflict').hidden = !book.conflict && !book.reorders
          q('.srcConflict').textContent =
            book.conflict ||
            (book.reorders
              ? '源站调整了旧章节顺序。已按地址核对全部已存章节。选择按源站排序将同时移动读听位置、台本、批注和录音，保留本地正文。'
              : '')
          q('.srcBookURL').onclick = () => address({ kind: 'book', id: book.id })
          q('.srcChapterFilter').value = ''
          showCount()
          q('.srcRead').onclick = () => readLocal(book.book)
          q('.srcBack').textContent = existing ? '返回追更书架' : '返回结果'
          q('.srcHome').hidden = true
          q('.srcBook').hidden = false
          q('.srcFrom').textContent = book.host
          q('.srcBook h3').textContent = book.title
          q('.srcIntro').textContent = [book.author, book.intro].filter(Boolean).join(' · ')
          q('.srcRange').value = ''
          q('.srcPreview').hidden = true
          selection.clear()
          catalog(0)
        },
        true,
      )
    }
    q('.srcBack').onclick = () => {
      q('.srcBook').hidden = true
      q('.srcHome').hidden = false
      d.error('')
    }
    const preview = (index) =>
      run(
        '正在读取正文…',
        async () => {
          const result = await call('preview', { id: book.id, index })
          q('.srcPreview strong').textContent = book.chapters[index]
          q('.srcPreview p').textContent = result.body
          q('.srcPreview').hidden = false
          q('.srcPreview p').scrollTop = 0
          q('.srcPreview').scrollIntoView({ block: 'nearest' })
        },
        true,
      )
    function update() {
      q('.srcSeparate').disabled = !selection.size
      q('.srcSave').disabled = (!selection.size && !book.reorders) || !!book.conflict
      q('.srcSave').textContent = book.reorders
        ? '按源站排序' + (selection.size ? '并补入 ' + selection.size + ' 章' : '')
        : selection.size
          ? (book.book ? '补入 ' : '追更保存 ') + selection.size + ' 章'
          : '保存所选'
    }
    function showCount() {
      const missing = book.chapters.length - saved.size
      q('.srcSummary').textContent =
        '目录 ' +
        book.chapters.length +
        ' 章 · 已存 ' +
        saved.size +
        ' 章 · 未导入 ' +
        missing +
        ' 章' +
        (book.removed ? '。另有 ' + book.removed + ' 章已不在站点目录中，本地仍保留。' : '')
      q('.srcMissing').disabled = !missing
      q('.srcMissing').textContent = missing > 100 ? '选前 100 个缺章' : '全选未导入'
      q('.srcRead').hidden = !book.book
    }
    function catalog(start) {
      first = start
      const list = q('.srcCatalog'),
        indexes = chapterMatches(book.chapters, q('.srcChapterFilter').value),
        total = indexes.length,
        end = Math.min(start + 100, total)
      list.replaceChildren()
      for (let j = start; j < end; j++) {
        const i = indexes[j]
        const line = document.createElement('div')
        const name = i + 1 + '　' + book.chapters[i]
        const checkbox = document.createElement('input')
        checkbox.type = 'checkbox'
        checkbox.checked = saved.has(i) || selection.has(i)
        checkbox.disabled = saved.has(i)
        if (checkbox.disabled) line.dataset.saved = 'true'
        checkbox.setAttribute('aria-label', '选择 ' + name)
        checkbox.onchange = () => {
          d.error('')
          if (checkbox.checked && selection.size >= 100) {
            checkbox.checked = false
            return d.error('每次最多选择 100 章。')
          }
          if (checkbox.checked) selection.add(i)
          else selection.delete(i)
          update()
        }
        const inspect = textButton('地址', () =>
          address({ kind: 'chapter', id: book.id, index: i }),
        )
        inspect.className = 'srcURL'
        line.append(
          checkbox,
          textButton(name + (saved.has(i) ? ' · 已保存' : ''), () => preview(i)),
          inspect,
        )
        list.append(line)
      }
      q('.srcBrowse small').textContent = total
        ? start + 1 + ' – ' + end + ' / ' + total + ' 章'
        : '未匹配到章节'
      q('.srcEarlier').disabled = !start
      q('.srcLater').disabled = end >= total
      list.scrollTop = 0
      update()
    }
    q('.srcChapterFilter').oninput = () => catalog(0)
    q('.srcEarlier').onclick = () => catalog(first - 100)
    q('.srcMissing').onclick = () => {
      selection = missingChapters(book.chapters.length, saved)
      q('.srcChapterFilter').value = ''
      q('.srcRange').value = ''
      d.error('')
      catalog(Math.floor((selection.values().next().value || 0) / 100) * 100)
    }
    q('.srcLater').onclick = () => catalog(first + 100)
    q('.srcClear').onclick = () => {
      q('.srcRange').value = ''
      selection.clear()
      d.error('')
      catalog(first)
    }
    q('.srcSelect').onclick = () => {
      d.error('')
      try {
        selection = new Set(
          [...chapterRange(q('.srcRange').value, book.chapters.length)].filter(
            (i) => !saved.has(i),
          ),
        )
        if (!selection.size) {
          catalog(first)
          return d.error('所选范围已全部保存在本地。')
        }
        q('.srcChapterFilter').value = ''
        catalog(Math.floor(Math.min(...selection) / 100) * 100)
      } catch (error) {
        d.error(error.message)
      }
    }
    const save = (separate) =>
      run(
        separate ? '读取所选章节，全部成功后另存…' : '正在逐章保存到本地…',
        async () => {
          if (!separate && book.book && canUpdateBook) {
            const last = book.saved.at(-1) ?? -1
            if (
              !(await canUpdateBook(book.book, {
                reorders: !!book.reorders || [...selection].some((i) => i < last),
              }))
            )
              return d.error('请先结束播放、保存编辑，并检查本书的制作或播放队列。')
          }
          let timer, result
          const progress = async () => {
            if (!d.el.open) return
            const state = await call('progress', { id: book.id }).catch(() => null)
            if (timer && state)
              q('.srcWait span').textContent =
                '已保存 ' + state.completed + ' / ' + state.total + ' 章，停止后可继续。'
          }
          try {
            if (!separate) timer = setInterval(progress, 500)
            result = await call(separate ? 'save' : 'subscribe', {
              id: book.id,
              selected: [...selection],
              incremental: !separate,
              allowReorder: !separate && !!book.reorders,
            })
          } finally {
            clearInterval(timer)
            timer = null
          }
          if (!d.el.open) return refresh(result.id)
          if (result.partial) {
            book.book = result.id
            if (book.reorders && result.saved.length) {
              book.reorders = false
              q('.srcConflict').hidden = true
            }
            for (const index of result.saved) {
              saved.add(index)
              selection.delete(index)
            }
            book.saved = [...saved].sort((a, b) => a - b)
            showCount()
            catalog(first)
            d.error(
              '已保存 ' +
                result.saved.length +
                ' 章。' +
                result.error +
                ' 剩余 ' +
                selection.size +
                ' 章仍已勾选，可重试或取消勾选后继续。',
            )
            await refresh(result.id)
            follows = (await call('subscriptions')).books
            paintSubscriptions()
            return
          }
          d.close()
          await refresh(result.id)
          if (!book.book || separate) await open({ id: result.id })
          notify(
            separate
              ? '已另存到本地书架'
              : book.reorders
                ? '已按源站排序' +
                  (selection.size ? '并补入 ' + selection.size + ' 章' : '') +
                  ' · 原有进度与录音保留'
                : book.book
                  ? '已补入 ' + selection.size + ' 章 · 原有进度与录音保留'
                  : '已保存到书架，可在网络书源中检查缺章',
          )
        },
        true,
      )
    q('.srcSave').onclick = () => save(false)
    q('.srcSeparate').onclick = () => save(true)
    await run('正在加载本机书源…', async () => {
      follows = (await call('subscriptions')).books
      sites((await call('list')).rules)
    })
    if (subscription && d.el.open) {
      const current = follows.find((b) => b.id === subscription)
      if (current && rules.some((r) => r.origin === current.host && !r.disabled))
        await details(null, subscription)
      else if (current)
        showMissingRule(
          current.host,
          rules.find((r) => r.origin === current.host),
        )
      else d.error('这本书未保留可用的追更链接，已保存的正文仍可离线阅读。')
    }
  })
  trigger.onclick = () => show()
  trigger.addEventListener('check-subscription', (event) => show(event.detail))
}
