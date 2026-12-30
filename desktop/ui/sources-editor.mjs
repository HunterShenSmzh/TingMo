import { panel, textButton } from './dialog.mjs'

// Field names and limits mirror the platform-independent Android SourceRule validator.
// The JVM remains authoritative for URLs, selector grammar, encodings and duplicates.
const groups = [
  [
    '站点',
    [
      ['name', '名称', true, 80],
      ['base', 'HTTPS 地址', true, 3072],
      ['search', '搜索路径', true, 1024, '保留 {{key}}，分页可加 {{page}}'],
    ],
  ],
  [
    '搜索结果',
    [
      ['items', '结果项', true],
      ['title', '书名', false, 220, '默认取结果项文字'],
      ['link', '详情链接', false, 220, '默认取当前项或首个链接'],
      ['author', '作者'],
    ],
  ],
  [
    '书籍详情',
    [
      ['bookTitle', '书名'],
      ['bookAuthor', '作者'],
      ['intro', '简介'],
      ['toc', '目录链接', false, 220, '同页时留空'],
    ],
  ],
  [
    '章节目录',
    [
      ['chapters', '章节项', true],
      ['chapterTitle', '章名'],
      ['chapterLink', '章节链接'],
      ['nextToc', '目录下一页'],
    ],
  ],
  [
    '正文',
    [
      ['body', '正文区域', true],
      ['remove', '排除元素'],
      ['nextBody', '本章下一页'],
    ],
  ],
]
const examples = {
  items: '.book',
  title: 'a',
  link: 'a',
  author: '.author',
  bookTitle: 'h1',
  intro: '.intro',
  chapters: '#list a',
  body: '#content',
}
export function editSource(existing, fields, call, done) {
  const d = panel(
    existing ? '编辑书源' : '新建书源',
    '<p class="muted">每个域名一套规则，星号为必填。只解析同站 HTTPS 静态页面。链接项读取 href，其余项读取文字。修改域名请新建书源。</p>' +
      '<button class="srcFill" type="button">用常见 CSS 选择器填充空项</button>' +
      '<div class="srcGroups"></div>' +
      '<label>网页编码<select name="encoding"><option>自动</option><option>UTF-8</option><option>GB18030</option><option>Big5</option></select></label>' +
      '<label>反转目录顺序<input name="reverse" type="checkbox"></label>',
    '校验并保存',
  )
  d.el.classList.add('sourceEditor')
  const get = (key) => d.get('[name=' + key + ']')
  for (const [name, fieldsInGroup] of groups) {
    const section = document.createElement('section')
    const headline = document.createElement('h3')
    headline.textContent = name
    section.append(headline)
    for (const [
      key,
      label,
      required = false,
      maxLength = 220,
      placeholder = 'CSS 选择器',
    ] of fieldsInGroup) {
      const row = document.createElement('label')
      const input = document.createElement('input')
      Object.assign(input, {
        name: key,
        required,
        maxLength,
        placeholder: key === 'name' ? '自定义站点名称' : key === 'base' ? 'https://' : placeholder,
        value: fields[key] || '',
        spellcheck: false,
        autocomplete: 'off',
      })
      row.append(label + (required ? ' *' : ''), input)
      section.append(row)
    }
    d.get('.srcGroups').append(section)
  }
  get('encoding').value = fields.encoding || '自动'
  get('reverse').checked = fields.reverse === 'true'
  d.get('.srcFill').onclick = () => {
    for (const [key, value] of Object.entries(examples))
      if (!get(key).value.trim()) get(key).value = value
  }
  d.submit(async (form) => {
    const next = Object.fromEntries(
      Object.entries(form)
        .map(([key, value]) => [key, value.trim()])
        .filter(([, v]) => v),
    )
    next.reverse = String(get('reverse').checked)
    const result = await call('edit', { origin: existing?.origin, fields: next })
    done(result.rules, new URL(next.base).hostname)
  })
}

export function sourceManager({ q, call, run, onChange, address, search }) {
  const list = q('.srcProfiles')
  const edit = (existing) =>
    run('正在读取规则…', async () => {
      const fields = existing ? (await call('fields', { origin: existing.origin })).fields : {}
      editSource(existing, fields, call, onChange)
    })
  q('.srcNew').onclick = () => edit()
  function forget(site) {
    const d = panel(
      '移除本机书源',
      '<p class="srcRemoveText"></p><p class="muted">已有的书籍、进度和录音会保留。重新导入此站点的规则后才能继续追更。</p>',
      '移除书源',
    )
    d.get('.srcRemoveText').textContent = '确定移除 ' + site.name + '（' + site.origin + '）吗？'
    d.submit(async () =>
      onChange((await call('forget', { origin: site.origin, confirm: true })).rules),
    )
  }
  return (rules) => {
    list.replaceChildren()
    for (const item of rules) {
      const row = document.createElement('section')
      row.dataset.site = item.origin
      const title = document.createElement('div')
      const heading = document.createElement('strong')
      heading.textContent = item.name
      const origin = document.createElement('small')
      origin.textContent = item.origin + (item.disabled ? ' · 已停用' : '')
      title.append(heading, origin)
      const buttons = document.createElement('div')
      buttons.className = 'srcTools'
      const find = textButton('搜索', () => search(item.origin))
      find.disabled = !!item.disabled
      const toggle = textButton(item.disabled ? '启用' : '停用', () =>
        run('正在更新站点…', async () => {
          const result = await call('enable', { origin: item.origin, enabled: !!item.disabled })
          onChange(result.rules, item.origin, true)
        }),
      )
      const remove = textButton('移除', () => forget(item))
      toggle.className = 'srcEnable'
      remove.className = 'srcForget'
      buttons.append(
        find,
        textButton('地址', () => address({ kind: 'site', origin: item.origin })),
        textButton('编辑', () => edit(item)),
        toggle,
        remove,
      )
      row.append(title, buttons)
      list.append(row)
    }
  }
}

function normalized(value) {
  return String(value || '')
    .normalize('NFKC')
    .toLocaleLowerCase()
    .replace(/[\s《》「」]/gu, '')
}
export function rankHits(hits, query) {
  const key = normalized(query)
  return hits
    .map((hit, index) => {
      const name = normalized(hit.title),
        author = normalized(hit.author)
      const rank = !key
        ? 4
        : name === key
          ? 0
          : author === key
            ? 1
            : name.includes(key)
              ? 2
              : author.includes(key)
                ? 3
                : 4
      return { hit, index, rank }
    })
    .sort((a, b) => a.rank - b.rank || a.index - b.index)
}
export function chapterMatches(chapters, query) {
  const key = normalized(query)
  const ids = []
  chapters.forEach((title, index) => {
    if (!key || normalized(title).includes(key) || String(index + 1) === key) ids.push(index)
  })
  return ids
}
