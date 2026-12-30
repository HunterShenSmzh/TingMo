'use strict'

const { execFile } = require('node:child_process')
const { randomUUID } = require('node:crypto')
const { lstat, readFile, rename, writeFile } = require('node:fs/promises')
const { join, extname, basename } = require('node:path')
const { extensions } = require('./imports.cjs')
const { runChapters } = require('./sources-progress.cjs')

const limit = 1024 * 1024
const check = (condition, message) => {
  if (!condition) throw new Error(message)
}
const validIndex = (index, list) => Number.isInteger(index) && index >= 0 && index < list.length
const describe = ({ fields, origin, disabled }) => ({
  origin,
  name: fields.name,
  paged: fields.search.includes('{{page}}'),
  ...(disabled ? { disabled: true } : {}),
})
const rulesFile = { filters: [{ name: '书源规则', extensions: ['json'] }] }
const editions = extensions.filter((ext) => ext !== 'zip')
const encodings = ['自动', 'UTF-8', 'GB18030', 'UTF-16LE', 'UTF-16BE', 'GBK', 'Big5', 'Shift_JIS']
function bookNumber(id) {
  check(Number.isSafeInteger(id) && id > 0, '请重新选择书籍。')
  return id
}

async function readRules(path) {
  const info = await lstat(path)
  check(info.isFile() && info.size <= limit, '请选择 1 MiB 以内的 UTF-8 JSON 规则文件。')
  return new TextDecoder('utf-8', { fatal: true }).decode(await readFile(path))
}

function heading(chapter, index) {
  const cleaned = chapter.title.replace(/[\r\n\t]/g, ' ').trim()
  const title = cleaned.slice(0, 50).replace(/[\uD800-\uDBFF]$/, '')
  return /^第\s*[零〇一二三四五六七八九十百千万两\d０-９]+\s*[章节回]/u.test(title)
    ? title
    : '第' + (index + 1) + '章 ' + title
}

// Only a saved rule and indices from the last successful search/catalog may reach
// the network helper. A URL preview is inert text and cannot authorize another request.
class SourceBrowser {
  constructor({ directory, dialog, window, request }) {
    this.file = join(directory, 'sources.json')
    this.dialog = dialog
    this.window = window
    this.request = request
    this.generation = 0
  }
  close() {
    this.generation++
    const child = this.child
    this.child = null
    if (child && child.exitCode === null && child.signalCode === null) child.kill()
    this.draft = this.search = this.book = this.edition = null
  }
  run(params, commit) {
    const input = JSON.stringify(params)
    check(Buffer.byteLength(input) <= 16 * limit, '目录过大，请改用更精简的书源。')
    const { java, library } = require('./runtime.cjs')
    const args = [
      '-Dfile.encoding=UTF-8',
      '-XX:ActiveProcessorCount=2',
      '-Xmx384m',
      '-cp',
      library,
      'cn.tingmo.desktop.SourceBridge',
    ]
    if (commit) return runChapters(this, java, args, input, commit)
    return new Promise((resolve, reject) => {
      const child = execFile(
        java,
        args,
        { windowsHide: true, timeout: 150000, maxBuffer: 16 * limit, encoding: 'utf8' },
        (error, stdout) => {
          if (this.child !== child) return reject(new Error('已停止读取。'))
          this.child = null
          if (error)
            return reject(
              new Error(
                error.killed
                  ? '书源读取超时，请缩小范围。'
                  : '书源组件启动或读取失败，请检查桌面运行库。',
              ),
            )
          try {
            const result = JSON.parse(stdout)
            if (result.error) reject(new Error(result.error))
            else resolve(result.result)
          } catch {
            reject(new Error('书源组件返回了无法识别的数据。'))
          }
        },
      )
      this.child = child
      child.stdin.on('error', () => {})
      child.stdin.end(input, 'utf8')
    })
  }
  async load() {
    if (this.rules) return
    let raw
    try {
      raw = await readRules(this.file)
    } catch (error) {
      if (error.code !== 'ENOENT') throw error
      this.rules = []
      return
    }
    let stored
    try {
      stored = JSON.parse(raw.replace(/^\uFEFF/, '').trim())
    } catch {
      throw Error('本地书源配置已损坏，请检查 sources.json。')
    }
    let paused = []
    if (stored?.version === 1 && Array.isArray(stored.sources)) {
      check(Array.isArray(stored.paused), '本地书源状态已损坏。')
      paused = stored.paused
      stored = stored.sources
      raw = JSON.stringify(stored)
    }
    if (Array.isArray(stored) && !stored.length) {
      this.rules = []
      return
    }
    const parsed = await this.run({ action: 'parse', raw })
    check(!parsed.errors.length, '本地书源配置已损坏，请检查 sources.json。')
    this.rules = parsed.rules.map((r) => (paused.includes(r.origin) ? { ...r, disabled: true } : r))
  }
  async persist(rules) {
    const sources = rules.map((r) => r.fields)
    const paused = rules.filter((r) => r.disabled).map((r) => r.origin)
    const text = JSON.stringify(paused.length ? { version: 1, sources, paused } : sources)
    check(
      rules.length <= 100 && Buffer.byteLength(text) <= limit,
      '最多保存 100 条书源，合计不超过 1 MiB。',
    )
    const tmp = this.file + '.' + randomUUID() + '.tmp'
    await writeFile(tmp, text, { flag: 'wx', mode: 0o600, flush: true })
    await rename(tmp, this.file)
    this.rules = rules
    this.draft = this.search = this.book = null
    return { rules: rules.map(describe) }
  }
  site(origin) {
    const item = this.rules.find((r) => r.origin === origin)
    check(item, '缺少原站规则，请先重新导入。')
    return item
  }
  async address(p) {
    let fields, url
    switch (p.kind) {
      case 'site':
      case 'search':
        fields = this.site(p.origin).fields
        if (p.kind === 'search') {
          check(
            typeof p.query === 'string' && p.query.length <= 100 && Number.isInteger(p.page),
            '请输入搜索词。',
          )
          url = (await this.run({ action: 'address', rule: fields, query: p.query, page: p.page }))
            .url
        } else url = fields.base
        break
      case 'hit':
        check(
          this.search?.id === p.id && this.search && validIndex(p.index, this.search.hits),
          '请重新搜索。',
        )
        fields = this.search.rule
        url = this.search.hits[p.index].url
        break
      case 'book':
      case 'chapter':
        check(this.book && this.book.id === p.id, '请重新选择目录。')
        fields = this.book.rule
        if (p.kind === 'chapter') {
          check(validIndex(p.index, this.book.chapters), '请选择章节。')
          url = this.book.chapters[p.index].url
        } else url = this.book.url
        break
      default:
        throw Error('请选择有效的站点、书籍或章节。')
    }
    const target = new URL(url, fields.base)
    check(
      target.protocol === 'https:' &&
        target.origin === new URL(fields.base).origin &&
        !target.username &&
        !target.password,
      '请核对站点地址。',
    )
    return { url: target.href }
  }
  async inspect(p) {
    const book = bookNumber(p.book)
    const encoding = p.encoding ?? '自动'
    check(encodings.includes(encoding), '不支持的文件编码。')
    const generation = this.generation
    this.edition = null
    const chosen = await this.dialog.showOpenDialog(this.window(), {
      title: '选择要比较的本地版本',
      filters: [{ name: '本地书籍', extensions: editions }],
      properties: ['openFile'],
    })
    if (chosen.canceled || !chosen.filePaths?.length || generation !== this.generation) return null
    const path = chosen.filePaths[0]
    check(editions.includes(extname(path).slice(1).toLowerCase()), '请选择单本书籍文件。')
    const info = await lstat(path)
    check(
      info.isFile() && info.size > 0 && info.size <= 64 * limit,
      '请选择 64 MiB 以内的本地书籍。',
    )
    const { revision, ...preview } = await this.request('sourceUpdate', {
      action: 'inspect',
      path,
      book,
      encoding,
    })
    if (this.generation !== generation) return null
    const token = randomUUID()
    this.edition = { token, revision, path, encoding, book }
    return { ...preview, token, name: basename(path) }
  }
  async catalog(rule, hit, track, known) {
    this.book = null
    const generation = this.generation
    const {
      title,
      author,
      intro,
      chapters,
      url = hit.url,
    } = await this.run({ action: 'details', rule, hit })
    const id = randomUUID()
    const host = new URL(rule.base).hostname
    const stored =
      known ?? (track ? await this.request('sourceUpdate', { action: 'lookup', host, url }) : {})
    check(generation === this.generation, '已停止读取。')
    check(!known || known.url === url, '详情地址与已保存的书源不符。')
    const done = new Set(stored.links || [])
    const saved = []
    for (const [index, entry] of chapters.entries()) if (done.has(entry.url)) saved.push(index)
    const unique = new Set(chapters.map((entry) => entry.url))
    const matched = [...done].filter((url) => unique.has(url))
    const shuffled = saved.some((index, i) => chapters[index].url !== matched[i])
    const conflict =
      stored.book &&
      (stored.title !== title || (stored.author && author && stored.author !== author))
        ? '源站书名或作者已更改，可核对后单独另存。'
        : done.size && !saved.length
          ? '所有章节地址均已更换，可核对后单独另存。'
          : unique.size !== chapters.length
            ? '目录含重复章节地址，请核对书源规则。'
            : shuffled && matched.length !== done.size
              ? '原有目录顺序和部分章节地址均已变化，无法安全重排。可另存所选章节。'
              : ''
    const reorders = !!(shuffled && !conflict)
    this.book = {
      rule,
      id,
      title,
      author,
      intro,
      chapters,
      url,
      host,
      track,
      conflict,
      reorders,
      saved: new Set(saved),
      book: stored.book,
    }
    return {
      id,
      title,
      author,
      intro,
      chapters: chapters.map((c) => c.title),
      ...(reorders ? { reorders } : {}),
      ...(conflict ? { conflict } : {}),
      ...(track
        ? { saved, book: stored.book, host, removed: Math.max(0, done.size - saved.length) }
        : {}),
    }
  }
  async saveNetwork(current, selected, bodies) {
    const { chapters } = current
    const result = await this.request('sourceUpdate', {
      action: 'network',
      host: current.host,
      url: current.url,
      title: current.title,
      author: current.author,
      ...(current.intro ? { intro: current.intro } : {}),
      ...(current.reorders ? { allowReorder: true } : {}),
      book: current.book,
      order: chapters.map((c) => c.url),
      entries: selected.map((index, i) => ({
        index,
        title: chapters[index].title,
        body: bodies[i],
      })),
    })
    current.book = result.id
    current.reorders = false
    for (const i of selected) current.saved.add(i)
    return result
  }
  async subscribe(current, selected) {
    const saved = []
    this.progress = { id: current.id, completed: 0, total: selected.length }
    try {
      const params = {
        action: 'content',
        incremental: true,
        rule: current.rule,
        chapters: current.chapters,
        selected,
      }
      await this.run(params, async (index, body) => {
        check(this.book === current && selected[saved.length] === index, '目录已变化，请重新选择。')
        await this.saveNetwork(current, [index], [body])
        saved.push(index)
        this.progress.completed = saved.length
      })
      check(saved.length === selected.length, '正文不完整，请重试。')
    } catch (error) {
      if (!saved.length) throw error
      if (saved.length < selected.length)
        return { id: current.book, changed: true, partial: true, error: error.message, saved }
    } finally {
      this.progress = null
    }
    return { id: current.book, changed: true, saved }
  }
  async call(p) {
    if (p.action === 'progress') return this.progress?.id === p.id ? this.progress : null
    if (p.action === 'stop') {
      if (!this.child) return { stopped: false }
      const child = this.child
      this.child = null
      if (child.exitCode === null && child.signalCode === null) child.kill()
      return { stopped: true }
    }
    if (p.action === 'cancel') {
      this.close()
      return null
    }
    check(!this.busy, '请等待上次操作完成。')
    this.busy = true
    try {
      if (p.action === 'inspectEdition') return await this.inspect(p)
      if (p.action === 'saveEdition') {
        const edition = this.edition
        check(
          edition && p.token === edition.token && p.book === edition.book,
          '本次比较已过期，请重新选择文件。',
        )
        check(['merge', 'copy'].includes(p.mode), '请选择合并或另存。')
        this.edition = null
        const { book, path, revision, encoding } = edition
        return await this.request('sourceUpdate', {
          action: p.mode,
          book,
          path,
          revision,
          encoding,
        })
      }
      if (p.action === 'subscriptions')
        return await this.request('sourceUpdate', { action: 'subscriptions' })
      await this.load()
      switch (p.action) {
        case 'list':
          return { rules: this.rules.map(describe) }
        case 'address':
          return await this.address(p)
        case 'fields':
          return { fields: { ...this.site(p.origin).fields } }
        case 'edit': {
          const raw = JSON.stringify(p.fields)
          check(
            raw && Buffer.byteLength(raw) <= limit && !Array.isArray(p.fields),
            '请检查书源字段。',
          )
          const parsed = await this.run({ action: 'parse', raw })
          check(
            !parsed.errors.length && parsed.rules.length === 1,
            parsed.errors[0] || '请检查书源字段。',
          )
          const rule = parsed.rules[0]
          if (p.origin) {
            const existing = this.site(p.origin)
            check(rule.origin === existing.origin, '修改域名请新建书源。已保存的书籍仍关联原站点。')
            return await this.persist(
              this.rules.map((item) => (item === existing ? { ...item, ...rule } : item)),
            )
          }
          check(
            !this.rules.some((item) => item.origin === rule.origin),
            '此站点已有规则，请选择编辑。',
          )
          return await this.persist([...this.rules, rule])
        }
        case 'enable': {
          const target = this.site(p.origin)
          check(typeof p.enabled === 'boolean', '请选择启用状态。')
          return await this.persist(
            this.rules.map((item) => (item === target ? { ...item, disabled: !p.enabled } : item)),
          )
        }
        case 'forget': {
          const target = this.site(p.origin)
          check(p.confirm === true, '请确认移除书源。')
          return await this.persist(this.rules.filter((item) => item !== target))
        }
        case 'parse': {
          let raw = p.raw
          if (p.file === true) {
            const pick = await this.dialog.showOpenDialog(this.window(), {
              filters: [{ name: 'JSON 书源规则', extensions: ['json', 'txt'] }],
              properties: ['openFile'],
            })
            if (pick.canceled || !pick.filePaths.length) return null
            raw = await readRules(pick.filePaths[0])
          }
          check(
            typeof raw === 'string' && Buffer.byteLength(raw) <= limit,
            '书源 JSON 不能超过 1 MiB。',
          )
          this.draft = null
          const parsed = await this.run({ action: 'parse', raw })
          this.draft = parsed.rules
          return { rules: this.draft.map(describe), errors: parsed.errors }
        }
        case 'store': {
          check(this.draft?.length, '请先检查书源规则。')
          const merged = [
            ...new Map([...this.rules, ...this.draft].map((item) => [item.origin, item])).values(),
          ]
          const paused = new Set(this.rules.filter((r) => r.disabled).map((r) => r.origin))
          return await this.persist(
            merged.map((r) => (paused.has(r.origin) ? { ...r, disabled: true } : r)),
          )
        }
        case 'export': {
          check(this.rules.length, '还没有本地书源。')
          const chosen = await this.dialog.showSaveDialog(this.window(), {
            ...rulesFile,
            defaultPath: '听墨书源.json',
          })
          if (chosen.canceled || !chosen.filePath) return null
          check(/\.json$/i.test(chosen.filePath), '请保存为 JSON 文件。')
          await writeFile(chosen.filePath, JSON.stringify(this.rules.map((r) => r.fields)), {
            flag: 'wx',
            mode: 0o600,
          })
          return { count: this.rules.length }
        }
        case 'search': {
          const item = this.site(p.origin)
          check(!item.disabled, '请先启用该站点。')
          const rule = item.fields
          check(
            rule &&
              typeof p.query === 'string' &&
              p.query.trim().length > 0 &&
              p.query.length <= 100 &&
              Number.isInteger(p.page) &&
              p.page >= 1 &&
              p.page <= 1000,
            '请选择书源并输入有效关键词。',
          )
          this.search = this.book = null
          const { hits } = await this.run({ action: 'search', rule, query: p.query, page: p.page })
          const id = randomUUID()
          this.search = { rule, hits, id }
          return { id, hits: hits.map(({ title, author }) => ({ title, author })) }
        }
        case 'details': {
          check(
            this.search && this.search.id === p.id && validIndex(p.index, this.search.hits),
            '请重新选择搜索结果。',
          )
          return await this.catalog(this.search.rule, this.search.hits[p.index], p.track === true)
        }
        case 'refresh': {
          const stored = await this.request('sourceUpdate', {
            action: 'origin',
            book: bookNumber(p.book),
          })
          const item = this.site(stored.host)
          check(!item.disabled, '请先启用原站书源。')
          const rule = item.fields
          const { url, title, author } = stored
          const target = new URL(url)
          check(
            target.origin === new URL(rule.base).origin &&
              target.protocol === 'https:' &&
              !target.username &&
              !target.password,
            '书源地址与站点不符。',
          )
          return await this.catalog(rule, { url, title, author }, true, stored)
        }
        case 'preview':
        case 'subscribe':
        case 'save': {
          check(this.book && this.book.id === p.id, '目录已变化，请重新选择。')
          const { rule, chapters, title } = this.book
          const requested = p.action === 'preview' ? [p.index] : p.selected
          const reordering = p.action === 'subscribe' && this.book.reorders
          if (reordering) check(p.allowReorder === true, '请先确认采用源站的新章节顺序。')
          check(
            Array.isArray(requested) &&
              (requested.length > 0 || reordering) &&
              requested.length <= 100 &&
              requested.every((i) => validIndex(i, chapters)),
            '每次请选择 1 至 100 章。',
          )
          const current = this.book
          const selected = [...new Set(requested)]
            .sort((a, b) => a - b)
            .filter((i) => p.action !== 'subscribe' || !current.saved.has(i))
          if (p.action === 'subscribe') {
            check(current.track, '请重新加载目录。')
            check(!current.conflict, current.conflict)
            if (reordering && !selected.length) return await this.saveNetwork(current, [], [])
            if (!selected.length) return { id: current.book, changed: false }
            if (p.incremental === true) return await this.subscribe(current, selected)
          }
          const { bodies } = await this.run({ action: 'content', rule, chapters, selected })
          check(
            this.book === current && bodies.length === selected.length,
            '目录已变化或正文不完整。',
          )
          if (p.action === 'preview') return { body: bodies[0] }
          if (p.action === 'subscribe') {
            return await this.saveNetwork(current, selected, bodies)
          }
          const text = selected
            .map((index, i) => heading(chapters[index], index) + '\n' + bodies[i])
            .join('\n\n')
          check(text.length <= 2_000_000, '所选正文超过 200 万字符，请分批导入。')
          return await this.request('importText', { title, text })
        }
        default:
          throw new Error('不支持的书源操作。')
      }
    } finally {
      this.busy = false
    }
  }
}
module.exports = { SourceBrowser }
