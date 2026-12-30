import { panel, textButton } from './dialog.mjs'
import { voiceLabel, voiceSelect } from './voice-labels.mjs'
import {
  activeActor,
  changeBinding,
  readerBinding,
  saveActorVoice,
  setReader,
} from './actor-voices.mjs'
import { readerDialog, checkReaderNow, readerMenu } from './services-casting-reader.mjs'

const normalize = (name) => name.trim().normalize('NFKC').toLocaleLowerCase()
const scopeOf = (book) => (book.series ? { series: book.series } : { book: book.id })
const same = (entry, book) => (book.series ? entry.series === book.series : entry.book === book.id)
const labelFor = (rule) => rule.from + '=' + rule.to
const fields = [
  'identity',
  'relation',
  'manner',
  'aliases',
  'gender',
  'age',
  'style',
  'priority',
  'brief',
]
const voiceFields = (value) =>
  value?.voice ? { voice: value.voice, profileId: value.profileId || '' } : {}
const defaults = () => ({
  version: 1,
  bindings: [],
  lexicon: {},
  profiles: [],
  seriesRules: [],
  global: [],
})

export function parseRules(raw) {
  const seen = new Set()
  const rules = raw
    .split('\n')
    .filter((s) => s.trim())
    .map((row) => {
      const [from, to, ...rest] = row.split('=').map((s) => s.trim())
      if (!from || !to || rest.length || from.length > 120 || to.length > 120)
        throw Error('请按「原词=读音」填写，每项最多 120 字。')
      if (seen.has(from)) throw Error('同一层词典中原词不能重复，请核对「' + from + '」。')
      seen.add(from)
      return { from, to }
    })
  if (rules.length > 200) throw Error('每层词典最多 200 条。')
  return rules
}

export function dictionary(state, book, globalOnly = false) {
  const byWord = new Map()
  const series = book.series && state.seriesRules.find((e) => e.series === book.series)
  for (const group of globalOnly
    ? [state.global]
    : [state.lexicon[book.id], series?.rules, state.global])
    for (const row of group || []) if (!byWord.has(row.from)) byWord.set(row.from, row)
  return [...byWord.values()].sort((a, b) => b.from.length - a.from.length)
}

export function findProfile(profiles, book, role) {
  const needle = normalize(role)
  const group = visibleProfiles(profiles, book)
  const exact = group.find((p) => normalize(p.role) === needle)
  if (exact) return exact
  const choices = group.filter((p) => p.aliases?.some((alias) => normalize(alias) === needle))
  return choices.length === 1 ? choices[0] : undefined
}

const indefinite = new Set([
  '他',
  '她',
  '它',
  '他们',
  '她们',
  '你',
  '你们',
  '我们',
  '某人',
  '不明',
  '未知',
  '未知人物',
  '未知角色',
  '未知说话人',
  '不详',
  'null',
  'unknown',
])
function temporaryRole(data, raw) {
  const source = [data.book.id, data.chapter, raw].join('/')
  let tag = 2166136261
  for (let i = 0; i < source.length; i++) tag = Math.imul(tag ^ source.charCodeAt(i), 16777619)
  const label = /^[\p{L}\p{N}· ]{1,16}$/u.test(raw) ? raw : '待确认'
  return '未具名·' + label + '·' + (tag >>> 0).toString(16).padStart(8, '0')
}

export function aliasConflicts(profiles, book) {
  const owners = new Map()
  for (const profile of visibleProfiles(profiles, book)) {
    if (profile.role === '旁白') continue
    for (const alias of [profile.role, ...(profile.aliases || [])]) {
      const key = normalize(alias)
      if (!key) continue
      if (!owners.has(key)) owners.set(key, { name: alias, roles: new Set() })
      owners.get(key).roles.add(profile.role)
    }
  }
  return [...owners.values()].filter((row) => row.roles.size > 1)
}

// Work only from the existing cast and the model's returned speaker names. Never synthesize or
// silently reuse a particular candidate's voice when two actors own the same alias.
export function reconcileActors(state, data, edits) {
  const group = visibleProfiles(state.profiles, data.book)
  const names = new Map(group.map((p) => [normalize(p.role), p]))
  const aliases = new Map()
  for (const p of group)
    for (const alias of p.aliases || []) {
      const key = normalize(alias)
      if (!aliases.has(key)) aliases.set(key, new Set())
      aliases.get(key).add(p.role)
    }
  const added = []
  const proposed = new Map()
  const cues = edits.map(({ actor, ...edit }) => {
    if (typeof edit.role !== 'string') return edit
    const raw = edit.role.trim()
    if (['旁白', '对白'].includes(raw)) return edit
    const requested = raw === '我' ? '第一人称说话人' : raw
    const key = normalize(requested)
    const known = names.get(key)
    if (known) return { ...edit, role: known.role }
    const candidates = aliases.get(key)
    if (candidates?.size === 1) return { ...edit, role: [...candidates][0] }
    const temporary =
      candidates?.size > 1 ||
      indefinite.has(key) ||
      requested.length > 32 ||
      /[\u0000-\u001f\u007f]/u.test(requested) ||
      !/[\p{L}\p{N}]/u.test(requested)
    const name = temporary ? temporaryRole(data, raw) : requested
    if (!names.has(normalize(name))) {
      const profile = {
        book: data.book.id,
        role: name,
        aliases: [],
        autoCreated: true,
        ...(temporary ? { temporary: true } : {}),
      }
      names.set(normalize(name), profile)
      if (!temporary && actor?.role === raw) proposed.set(profile, actor)
      added.push(profile)
    }
    return { ...edit, role: name }
  })
  // Keep model-supplied aliases out of name resolution for this batch.
  // User profiles and ambiguous names always win over inferred membership.
  for (const [profile, actor] of proposed) {
    for (const key of ['age', 'gender', 'style']) if (actor[key]) profile[key] = actor[key]
    const available = (actor.aliases || []).filter((alias) => {
      const key = normalize(alias)
      return (
        !names.has(key) &&
        !aliases.has(key) &&
        ![...proposed.values()].some(
          (a) => a !== actor && a.aliases?.some((s) => normalize(s) === key),
        )
      )
    })
    profile.aliases = [...new Map(available.map((a) => [normalize(a), a])).values()]
  }
  return { added, cues }
}
export function resolveActor(state, book, role, scope) {
  const p = activeActor(findProfile(state.profiles, book, role), scope)
  const overrides = state.bindings.filter((b) => b.book === book.id)
  const exact = overrides.find((b) => b.role === role)
  const canonical = p && overrides.find((b) => b.role === p.role)
  const local = activeActor(exact || canonical, scope)
  const pinned = exact?.reader ? exact : canonical?.reader ? canonical : null
  const identity = book.series && state.seriesKeys?.find((row) => row.series === book.series)
  const stable = identity?.stableId ?? identity?.key
  return {
    ...p,
    ...voiceFields(local?.voice ? local : p),
    brief: local?.brief || p?.brief || '',
    role: p?.role || role,
    local: !!local && (!scope || !!local.voice),
    ...(stable ? { seriesKey: stable } : {}),
    ...(pinned ? { ...readerBinding(pinned.reader, scope), readerRole: pinned.role } : {}),
  }
}

export function visibleProfiles(profiles, book) {
  const local = profiles.filter((p) => p.book === book.id)
  const names = new Set(local.map((p) => normalize(p.role)))
  return book.series
    ? [
        ...local,
        ...profiles.filter((p) => p.series === book.series && !names.has(normalize(p.role))),
      ]
    : local
}

// Reusing a series name must never reclaim pending design receipts or
// private voices that belonged to the former series.
function retireSeries(state, names) {
  if (!names.length) return
  const keys = new Map((state.seriesKeys || []).map(({ series, stableId }) => [series, stableId]))
  for (const name of names) if (name) keys.set(name, crypto.randomUUID())
  state.seriesKeys = [...keys].map(([series, stableId]) => ({ series, stableId }))
}

function checkProfiles(profiles, book) {
  const owners = new Map()
  for (const actor of profiles.filter((p) => same(p, book))) {
    if (!actor.role || actor.role.length > 64 || actor.aliases.length > 32)
      throw Error('请检查角色名或别名数量。')
    for (const name of [actor.role, ...actor.aliases]) {
      if (!name.trim() || name.length > 64) throw Error('角色名和别名最多 64 字。')
      const key = normalize(name)
      if (owners.has(key) && owners.get(key) !== actor.role)
        throw Error('「' + name + '」同时指向多个角色，请修改别名。')
      owners.set(key, actor.role)
    }
  }
}

export function setProfile(state, book, profile, volumes = [], unify = false, scope) {
  const name = normalize(profile.role)
  const others = state.profiles.filter((p) => !same(p, book) || normalize(p.role) !== name)
  const prior = state.profiles.find((p) => same(p, book) && normalize(p.role) === name)
  const actor = { ...scopeOf(book), role: profile.role, ...saveActorVoice(prior, profile, scope) }
  for (const field of fields) actor[field] = profile[field] || (field === 'aliases' ? [] : '')
  const profiles = [...others, actor]
  checkProfiles(profiles, book)
  let bindings = state.bindings
  if (unify) {
    const ids = new Set(
      volumes.filter((b) => same({ series: book.series }, b) && b.series).map((b) => b.id),
    )
    ids.add(book.id)
    bindings = bindings.flatMap((b) => {
      if (!ids.has(b.book) || findProfile(profiles, book, b.role) !== actor) return [b]
      if (b.reader) return [b]
      const saved = saveActorVoice(b, {}, scope)
      return saved.voiceRoutes?.length ? [{ book: b.book, role: b.role, ...saved }] : []
    })
  }
  return { ...state, profiles, bindings }
}

export function autoVoices(state, data, voices) {
  const local = voices.filter((v) => !v.startsWith('在线 · '))
  if (!local.length) return []
  const counts = new Map(local.map((v) => [v, 0]))
  const actors = visibleProfiles(state.profiles, data.book)
  for (const actor of [...actors, ...state.bindings.filter((b) => b.book === data.book.id)]) {
    if (counts.has(actor.voice))
      counts.set(
        actor.voice,
        counts.get(actor.voice) + (actor.priority === '主角' || actor.role === '旁白' ? 3 : 1),
      )
  }
  const added = []
  for (const cue of data.cues) {
    if (['旁白', '对白'].includes(cue.role)) continue
    const actor = resolveActor(state, data.book, cue.role)
    if (actor.voice || actor.reader || added.some((b) => b.role === actor.role)) continue
    const voice = local.reduce((best, v) => (counts.get(v) < counts.get(best) ? v : best))
    counts.set(voice, counts.get(voice) + 1)
    added.push({ book: data.book.id, role: actor.role, voice })
  }
  return added
}

export function castLibrary({
  call,
  prefs,
  savePrefs,
  voices,
  services,
  notify,
  guard,
  ask,
  book,
  flush,
  updated,
  applyChanges,
  onRecast,
  onRename,
}) {
  let state = defaults(),
    sequence = Promise.resolve()
  const commit = (transform) => {
    const task = sequence.then(async () => {
      const next = transform(structuredClone(state))
      if (!next) return
      await call('workState', { name: 'casting', data: next })
      state = next
    })
    sequence = task.catch(() => {})
    return task
  }
  async function reconcile(data, edits) {
    let result
    await commit((s) => {
      result = reconcileActors(s, data, edits)
      if (!result.added.length) return null
      return { ...s, profiles: [...s.profiles, ...result.added] }
    })
    return result.cues
  }
  async function load() {
    const saved = await call('workState', { name: 'casting' })
    if (saved.version != null && saved.version !== 1)
      throw Error('角色资料来自新版听墨，请升级后打开。')
    state = { ...defaults(), ...saved }
    // Earlier renames stored the original series title as “key”. Only upgrade
    // this specific metadata field. The bridge still rejects credential fields.
    if (state.seriesKeys)
      state.seriesKeys = state.seriesKeys.map(({ series, stableId, key }) => ({
        series,
        stableId: stableId ?? key,
      }))
    if (!saved.version && (prefs.bindings?.length || Object.keys(prefs.lexicon || {}).length)) {
      await commit((s) => ({ ...s, bindings: prefs.bindings || [], lexicon: prefs.lexicon || {} }))
      delete prefs.lexicon
      delete prefs.bindings
      await savePrefs()
    }
  }
  const scopeFor = services?.routeScope
  const active = (row) => activeActor(row, scopeFor)
  const resolve = (b, role) => resolveActor(state, b, role, scopeFor)
  const rules = (b, manual) => dictionary(state, b, manual)
  const bind = async (b, role, value) =>
    commit((s) => {
      const actor = resolveActor(s, b, role, scopeFor)
      changeBinding(s, b.id, actor.readerRole || role, value, scopeFor)
      return s
    })
  async function assign(data) {
    await commit((s) => {
      const visible = { ...s, bindings: s.bindings.map(active), profiles: s.profiles.map(active) }
      for (const item of autoVoices(visible, data, voices()))
        changeBinding(s, item.book, item.role, item, scopeFor)
      return s
    })
  }
  let menuSource, menu, byId
  function voiceMenu(select, value, placeholder) {
    if (value?.reader && value.readerRole)
      return readerMenu(select, value.reader, scopeFor?.route?.(value.reader.profileId))
    select.disabled = false
    // All role rows share the same options. A service change replaces the
    // source array, so old profile bindings cannot leak into the new menu.
    const source = voices()
    if (menuSource !== source) {
      menuSource = source
      menu = []
      const option = (label, voice, profileId = '') => {
        menu.push({
          label,
          value: profileId ? 'route-' + menu.length : voice,
          voice,
          profileId,
          ...(voice.startsWith('在线 · ') ? { routeScope: scopeFor?.(profileId) } : {}),
        })
      }
      for (const voice of source) option(voiceLabel(voice), voice)
      for (const route of services.routes?.() || [])
        if (route.id)
          for (const voice of route.voices)
            option(route.label + ' · ' + voiceLabel(voice).replace(/^在线 · /, ''), voice, route.id)
      byId = new Map(menu.map((r) => [r.value, r]))
    }
    const empty = { label: placeholder, value: '', voice: '', profileId: '' }
    const rows = [empty, ...menu]
    let selected =
      value?.voice &&
      menu.find((r) => r.voice === value.voice && r.profileId === (value.profileId || ''))
    let missing
    if (value?.voice && !selected) {
      missing = selected = {
        label: value.voice + '（不可用）',
        voice: value.voice,
        profileId: value.profileId || '',
        value: 'unavailable',
        ...(value.voice.startsWith('在线 · ')
          ? { routeScope: scopeFor?.(value.profileId || '') }
          : {}),
      }
      rows.push(missing)
    }
    const index = byId
    voiceSelect(select, rows, selected?.value || '', true)
    return () => {
      const choice = select.value === 'unavailable' ? missing : index.get(select.value) || empty
      const { voice, profileId, routeScope } = choice
      return { voice, profileId, ...(routeScope ? { routeScope } : {}) }
    }
  }
  async function editActor(data, name, after) {
    const b = data.book
    const volumes = b.series
      ? (await call('library')).books
          .filter((v) => v.series === b.series)
          .sort((a, c) => a.volume - c.volume)
      : [b]
    const existing = active(findProfile(state.profiles, b, name))
    const localBook = !!b.series && existing?.book === b.id
    const scope = localBook ? { id: b.id } : b
    const canonical = existing?.role || name
    const overrides = volumes
      .map((v) => active(state.bindings.find((a) => a.book === v.id && a.role === canonical)))
      .filter(Boolean)
    const first = overrides.find((a) => a.locked) || overrides[0]
    const p = panel(
      localBook ? '本卷角色档案' : b.series ? '系列角色档案' : '角色档案',
      `<p class="actorBook muted"></p>
      <label>角色名<input name="role" required maxlength="64"></label>
      <label>别名<input name="aliases" maxlength="1024" placeholder="用顿号分隔"></label>
      <label>重要程度<select name="priority"><option value="">普通</option><option>主角</option><option>配角</option><option>客串</option></select></label>
      <label>性格与身份<textarea name="identity" rows="2" maxlength="320"></textarea></label>
      <label>人物关系<textarea name="relation" rows="2" maxlength="320"></textarea></label>
      <label>语言习惯<textarea name="manner" rows="2" maxlength="320"></textarea></label>
      <label>专属音色描述<textarea name="brief" rows="3" maxlength="400"></textarea></label>
      <button type="button" class="describeActor">用语言模型拟写声音描述</button>
      <details class="actorStyle"><summary>发声特征</summary>
      <label>性别<input name="gender" maxlength="16"></label>
      <label>年龄<input name="age" maxlength="16"></label>
      <label>说话风格<input name="style" maxlength="120"></label></details>
      <label>档案音色<select class="actorVoice"></select></label>
      <label class="useShared">同时清除各卷对该角色的独立选声<input type="checkbox" name="unify"></label>
      <p class="muted actorNote"></p><div class="lineup"><button type="button" class="designVoice">用 MOSS 设计声音</button><button type="button" class="deleteActor">移除档案</button></div>`,
      '保存档案',
    )
    const input = (key) => p.get('[name=' + key + ']')
    p.get('.actorBook').textContent = b.series ? b.series + ' · ' + volumes.length + ' 卷' : b.title
    p.get('.actorNote').textContent =
      '默认在线音色按服务和模型分别保存。指定常用配置的角色继续跟随该配置，已有录音保持原样。' +
      (existing?.unverifiedVoice
        ? '请核对原音色「' + existing.unverifiedVoice + '」并重新选择。'
        : '') +
      (b.series ? '已单独选声 ' + overrides.length + ' 卷。' : '')
    input('role').value = canonical
    input('role').readOnly = !!canonical
    for (const key of fields)
      input(key).value =
        key === 'aliases' ? existing?.aliases.join('、') || '' : existing?.[key] || ''
    const select = p.get('.actorVoice')
    let chosen = voiceMenu(select, existing || first, '跟随默认音色')
    p.get('.deleteActor').hidden = !existing
    p.get('.deleteActor').onclick = guard(async () => {
      if (
        !existing ||
        !(await ask(
          '移除「' + canonical + '」的档案？',
          '清除档案、别名及共享音色。各卷独立选声与录音保留。',
          '移除',
        ))
      )
        return
      await commit((s) => ({
        ...s,
        profiles: s.profiles.filter((a) => !same(a, scope) || a.role !== canonical),
      }))
      p.close()
      after()
    })
    p.get('.useShared').firstChild.textContent = localBook
      ? '本卷同名角色跟随档案'
      : b.series
        ? '让未设置独立模型的各卷跟随此档案'
        : '本书同名角色跟随档案'
    input('unify').checked = !b.series
    p.get('.describeActor').hidden = !services.describeActor
    p.get('.describeActor').onclick = guard(async () => {
      const role = input('role').value.trim()
      if (!role) throw Error('请先填写角色名。')
      const actor = {
        ...existing,
        ...Object.fromEntries(
          fields.filter((k) => k !== 'aliases').map((k) => [k, input(k).value.trim()]),
        ),
        role,
      }
      p.busy(true)
      try {
        const result = await services.describeActor({ data, role, actor })
        if (result) input('brief').value = result
      } finally {
        p.busy(false)
      }
    })
    p.get('.designVoice').onclick = guard(() =>
      services.openMoss({
        name: input('role').value.trim(),
        brief:
          input('brief').value.trim() ||
          ['gender', 'age', 'style', 'identity', 'manner']
            .map((k) => input(k).value.trim())
            .filter(Boolean)
            .join('，'),
        examples: data.cues
          .filter((c) => c.role === name && c.text.trim())
          .slice(0, 3)
          .map((c) => c.text),
        onChoose: async (id) => {
          chosen = voiceMenu(select, { voice: '在线 · ' + id }, '跟随默认音色')
          notify('已选中音色，保存档案后生效。')
        },
      }),
    )
    p.submit(async (values) => {
      const actor = {
        ...values,
        role: values.role.trim(),
        aliases: [
          ...new Set(
            values.aliases
              .split(/[,，、；;\n]/)
              .map((a) => a.trim())
              .filter(Boolean),
          ),
        ],
        ...chosen(),
      }
      if (!canonical && findProfile(state.profiles, b, actor.role))
        throw Error('该角色已归档，请直接编辑。')
      if (
        values.unify &&
        scope.series &&
        !(await ask(
          '统一系列音色？',
          '「' +
            actor.role +
            '」及别名将跟随本系列档案，共 ' +
            volumes.length +
            ' 卷。各卷独立模型与原录音会保留。',
          '统一选声',
        ))
      )
        return false
      await commit((s) =>
        setProfile(s, scope, actor, localBook ? [] : volumes, !!values.unify, scopeFor),
      )
      after()
      notify('角色档案已保存')
    })
  }

  async function open() {
    const data = book(),
      b = data.book,
      id = b.id
    if (!(await flush())) return
    const { roles } = await call('roles', { book: id })
    if (book() !== data) return
    const p = panel(
      '角色与音色',
      `<div class="lineup"><input class="actorSearch" type="search" aria-label="查找角色或别名" placeholder="查找角色或别名"><button class="createActor" type="button">新建档案</button></div>
      <p class="muted">可为本书角色指定模型和制样来源，关闭独立模型后恢复原选声。在「更多」中查看档案、重配或改名。</p>
      <div class="castList"></div><p class="muted actorEmpty" role="status" hidden>没有匹配的角色或别名。</p>
      <button class="assign" type="button">为未绑定角色分配本机音色</button>
      <details class="lexicon"><summary>发音词典</summary><p class="muted">每行一条，写成「原词=读音」。同词优先采用本卷、系列、全局中靠前的规则。自定义朗读稿仅使用全局词典。</p>
      <label>本卷<textarea name="dictionary" rows="4" placeholder="单先生=善先生"></textarea></label>
      <label class="seriesDictionary">系列<textarea name="seriesRules" rows="4"></textarea></label>
      <label>全局<textarea name="global" rows="4"></textarea></label></details>
      <details><summary>批量修订本章</summary><label>原角色<select class="oldRole"></select></label><label>更正为<input name="role" maxlength="64" placeholder="留空不改"></label><label>一并确认本章全部台词<input name="review" type="checkbox"></label></details>`,
    )
    p.el.classList.add('actors')
    const area = (k) => p.get('[name=' + k + ']')
    const series = state.seriesRules.find((a) => a.series === b.series)
    p.get('.seriesDictionary').hidden = !b.series
    for (const [key, rules] of Object.entries({
      dictionary: state.lexicon[id],
      seriesRules: series?.rules,
      global: state.global,
    }))
      area(key).value = (rules || []).map(labelFor).join('\n')
    const list = p.get('.castList')
    const originalFields = () => [
      area('dictionary').value,
      area('seriesRules').value,
      area('global').value,
      area('role').value,
      area('review').checked,
    ]
    const initial = JSON.stringify(originalFields())
    const rows = new Map()
    let expandedRole
    const filter = () => {
      const search = normalize(p.get('.actorSearch').value)
      let found = false
      for (const [role, row] of rows) {
        const a = resolve(b, role)
        row.el.hidden = !normalize([role, a.role, ...(a.aliases || [])].join(' ')).includes(search)
        if (!row.el.hidden) found = true
      }
      p.get('.actorEmpty').hidden = found
    }
    function draw() {
      const changed = new Map(
        [...rows].filter(([, row]) => row.dirty).map(([role, row]) => [role, row.read()]),
      )
      rows.clear()
      list.replaceChildren()
      const counts = new Map(roles.map((r) => [r.role, r.count]))
      const problems = aliasConflicts(state.profiles, b)
      for (const actor of visibleProfiles(state.profiles, b))
        if (!counts.has(actor.role)) counts.set(actor.role, 0)
      for (const row of state.bindings)
        if (row.book === b.id && row.reader && !counts.has(row.role)) counts.set(row.role, 0)
      for (const [role, count] of counts) {
        const el = document.createElement('div'),
          label = document.createElement('label'),
          select = document.createElement('select')
        const override = active(state.bindings.find((a) => a.book === id && a.role === role))
        const actor = active(findProfile(state.profiles, b, role))
        const resolved = resolve(b, role)
        const reader = resolved.reader
        const model = reader && scopeFor?.route?.(reader.profileId)
        const identity = document.createElement('span')
        identity.className = 'actorIdentity'
        const roleName = document.createElement('b')
        roleName.textContent = role
        const lineCount = document.createElement('small')
        lineCount.textContent = count + ' 句'
        identity.append(roleName, lineCount)
        label.append(identity, select)
        select.setAttribute('aria-label', role + '的音色')
        let read
        if (reader) {
          const current = changed.get(role)?.voice ?? reader.voice
          read = readerMenu(select, reader, model, current)
        } else
          read = voiceMenu(
            select,
            changed.get(role) || override,
            actor?.voice ? '跟随档案 · ' + voiceLabel(actor.voice) : '跟随默认音色',
          )
        const extra = document.createElement('div')
        extra.className = 'actorActions'
        const more = textButton('更多', () => {
          if (expandedRole !== undefined && expandedRole !== role) {
            const prior = rows.get(expandedRole)
            if (prior) {
              prior.extra.hidden = true
              prior.more.setAttribute('aria-expanded', 'false')
            }
          }
          extra.hidden = !extra.hidden
          expandedRole = extra.hidden ? undefined : role
          more.setAttribute('aria-expanded', String(!extra.hidden))
        })
        more.className = 'actorMore'
        more.setAttribute('aria-label', role + '的更多操作')
        more.title = '档案、重配与改名'
        extra.hidden = expandedRole !== role
        more.setAttribute('aria-expanded', String(!extra.hidden))
        const row = { el, read, select, dirty: changed.has(role), extra, more }
        rows.set(role, row)
        select.onchange = () => {
          row.dirty = true
        }
        el.append(
          label,
          textButton(
            reader ? '独立模型' : '朗读模型',
            guard(async () => {
              if ([...rows.values()].some((r) => r.dirty))
                return p.error('请先保存当前选声，再调整独立朗读模型。')
              const targetRole = resolved.readerRole || resolved.role
              await readerDialog({
                services,
                call,
                ask,
                book: b,
                role: targetRole,
                actor: resolved,
                refreshed: () => {
                  if (book() !== data) throw Error('章节已切换，请重新打开。')
                  draw()
                  updated()
                },
                save: async (next) => {
                  if (book() !== data) throw Error('章节已切换，请重新打开。')
                  await commit((s) => {
                    setReader(s, id, targetRole, next, scopeFor, reader ?? null)
                    return s
                  })
                  draw()
                  updated()
                  notify(next ? '已保存本书角色朗读模型' : '已恢复原选声')
                },
              })
            }),
          ),
        )
        el.lastElementChild.setAttribute(
          'aria-label',
          role + '的' + el.lastElementChild.textContent,
        )
        extra.append(
          textButton(
            actor ? '档案' : '建档',
            guard(() =>
              editActor(data, role, () => {
                draw()
                updated()
              }),
            ),
          ),
        )
        if (resolved.readerPending)
          el.append(
            textButton(
              '核对声音',
              guard(async () => {
                if ([...rows.values()].some((r) => r.dirty))
                  return p.error('请先保存当前选声，再核对。')
                if (book() !== data) return p.error('章节已切换，请重新打开。')
                p.busy(true)
                try {
                  const complete = await checkReaderNow({
                    data,
                    role,
                    services,
                    actors,
                    resolve,
                    bind,
                    stopped: () => !p.el.open || book() !== data,
                  })
                  draw()
                  updated()
                  if (complete) notify('已核对本书角色音色，原录音保留')
                } finally {
                  p.busy(false)
                }
              }),
            ),
          )
        else if (onRecast && count && !resolved.readerIssue)
          extra.append(
            textButton(
              '重配',
              guard(async () => {
                if ([...rows.values()].some((r) => r.dirty))
                  return p.error('请先保存选声，再打开重配。')
                if (await onRecast(data, role)) p.close()
              }),
            ),
          )
        if (onRename && count)
          extra.append(
            textButton(
              '改名',
              guard(async () => {
                if (
                  [...rows.values()].some((r) => r.dirty) ||
                  initial !== JSON.stringify(originalFields())
                )
                  return p.error('资料尚未保存，请先保存再改名。')
                if (await onRename(data, role)) p.close()
              }),
            ),
          )
        el.append(more, extra)
        const messages = problems
          .filter((w) => w.roles.has(role) || normalize(w.name) === normalize(role))
          .map((w) => '「' + w.name + '」同时指向 ' + [...w.roles].join('、'))
        const previous = !reader && (override?.unverifiedVoice || actor?.unverifiedVoice)
        if (previous) messages.push('原音色「' + previous + '」尚未核对，请在对应服务中重新选择。')
        if (reader) {
          const info = document.createElement('small')
          info.className = 'muted'
          info.textContent =
            model?.scope === reader.routeScope
              ? model.label +
                ' · ' +
                model.model +
                (resolved.readerPending ? ' · 制作时核对' : reader.locked ? ' · 手动' : ' · 自动')
              : '原配置不可用'
          identity.append(info)
          if (!resolved.readerPending && resolved.readerIssue) messages.push(resolved.readerIssue)
        }
        if (actor?.temporary) messages.push('身份待确认，未复用其他角色的音色。')
        else if (actor?.autoCreated) messages.push('由台本补建，请核对身份和选声。')
        if (messages.length) {
          const hint = document.createElement('small')
          hint.className = 'roleProblem'
          hint.textContent = messages.join(' · ')
          el.append(hint)
        }
        list.append(el)
      }
      filter()
    }
    p.get('.createActor').onclick = guard(() =>
      editActor(data, '', () => {
        draw()
        updated()
      }),
    )
    p.get('.actorSearch').oninput = filter
    draw()
    for (const role of new Set(data.cues.map((c) => c.role)))
      p.get('.oldRole').add(new Option(role, role))
    const local = voices().filter((v) => !v.startsWith('在线 · '))
    p.get('.assign').disabled = !local.length
    p.get('.assign').onclick = () => {
      let i = 0
      for (const [role, row] of rows)
        if (!row.select.value && !resolve(b, role).voice && !resolve(b, role).reader) {
          row.select.value = local[i++ % local.length]
          row.dirty = true
        }
    }
    p.submit(async (values) => {
      if (book() !== data) throw Error('章节已切换，请重新打开。')
      const rules = parseRules(values.dictionary),
        global = parseRules(values.global),
        shared = parseRules(values.seriesRules)
      const old = p.get('.oldRole').value,
        role = values.role.trim()
      const changes = data.cues
        .filter((c) => values.review || (role && c.role === old))
        .map((c) => ({
          id: c.id,
          ...(role && c.role === old ? { role } : {}),
          ...(values.review ? { checked: true } : {}),
        }))
      if (changes.length) await applyChanges(changes, data)
      await commit((s) => {
        s.lexicon[id] = rules
        s.global = global
        if (b.series)
          s.seriesRules = [
            ...s.seriesRules.filter((a) => a.series !== b.series),
            { series: b.series, rules: shared },
          ]
        for (const [role, row] of rows)
          if (row.dirty) {
            const key = resolveActor(s, b, role, scopeFor).readerRole || role
            changeBinding(s, id, key, { ...row.read(), locked: true }, scopeFor)
          }
        return s
      })
      updated()
      notify('角色与词典已更新')
    })
  }
  const dissolve = (series) =>
    commit((s) => {
      retireSeries(s, [series])
      return {
        ...s,
        profiles: s.profiles.filter((p) => p.series !== series),
        seriesRules: s.seriesRules.filter((r) => r.series !== series),
      }
    })
  async function actors(book) {
    const ids = new Set([book.id])
    if (book.series)
      for (const volume of (await call('library')).books)
        if (volume.series === book.series) ids.add(volume.id)
    const locals = state.bindings.filter((a) => ids.has(a.book))
    return [
      ...visibleProfiles(state.profiles, book),
      ...locals,
      ...locals
        .filter((a) => a.reader?.voice)
        .map((a) => ({ ...a.reader, book: a.book, role: a.role })),
    ].map(active)
  }
  return {
    load,
    reconcile,
    resolve,
    rules,
    bind,
    assign,
    open,
    voiceMenu,
    dissolve,
    forgetBooks: (ids, series) =>
      commit((s) => {
        const keep = (item) => !ids.includes(item.book) && !series.includes(item.series)
        for (const id of ids) delete s.lexicon[id]
        s.bindings = s.bindings.filter(keep)
        s.profiles = s.profiles.filter(keep)
        s.seriesRules = s.seriesRules.filter(keep)
        retireSeries(s, series)
        return s
      }),
    actors,
    profileList: (b) => visibleProfiles(state.profiles, b).map(active),
    settle: () => sequence,
  }
}
