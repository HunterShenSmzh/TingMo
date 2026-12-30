import { panel } from './dialog.mjs'
import { voiceLabel, voiceSelect } from './voice-labels.mjs'
import { sourcesFor } from './services-samples.mjs'

const none = '@none'
const unavailable = '@unavailable'
const native = '@native'
const label = (r) => [r.label, r.model, r.host].join(' · ')
const pick = (r, voice) => ({ profileId: r.id, routeScope: r.scope, ...(voice ? { voice } : {}) })

function fillVoice(el, list, current, automatic = false) {
  const rows = list.map((voice) => ({ label: voiceLabel(voice), value: voice, voice }))
  if (automatic) rows.unshift({ label: '制作时匹配，先由我核对', value: '', voice: '' })
  voiceSelect(el, rows, current && list.includes(current) ? current : rows[0]?.value || '', true)
}

export function readerMenu(select, reader, target, current = reader.voice) {
  const choices = target?.scope === reader.routeScope ? target.voices : []
  const options = [
    { voice: '', value: '', label: choices.length ? '独立模型 · 自动选声' : '独立模型不可用' },
    ...choices.map((voice) => ({ voice, value: voice, label: voiceLabel(voice) })),
  ]
  voiceSelect(select, options, choices.includes(current) ? current : '', true)
  select.disabled = !choices.length
  return () => ({
    voice: select.value,
    profileId: reader.profileId,
    routeScope: reader.routeScope,
    readerExpected: reader,
    locked: true,
  })
}

// A manual check may run before a recast, when no cue is missing.
// Keep book text out of the check and let the service reserve its daily budget.
export async function checkReaderNow({ data, role, services, actors, resolve, bind, stopped }) {
  const actor = resolve(data.book, role)
  if (!actor.readerPending) throw new Error(actor.readerIssue || '请重新核对角色朗读模型。')
  const same = data.cues.filter((c) => resolve(data.book, c.role).readerRole === actor.readerRole)
  const cues = (same.length ? same : [{}]).map((c) => ({
    role,
    text: '核对声音',
    language: c.delivery?.language || c.language,
  }))
  return services.matchVoices({
    data: { book: data.book, chapter: data.chapter, cues },
    actors: await actors(data.book),
    resolve,
    bind,
    stopped,
    task: { batchId: crypto.randomUUID(), cast: 'local' },
    checkpoint: async () => {},
    reserve: async (cost, auth) => {
      if (!auth?.confirmed || !Number.isFinite(cost) || cost < 0 || (!auth.host && !auth.local))
        throw new Error('请确认制样来源和费用。')
      const state = await services.refresh()
      if (auth.revision !== state.revision) throw new Error('服务设置已更改，请重新核对。')
      if (state.limit > 0 && state.usage.spend + cost > state.limit + 0.0000001)
        throw new Error('本次制样将超出今日限额。')
    },
  })
}

// Create the ordinary saved profile only after an explicit confirmation.
// All profile IDs and scopes come from the main process. The renderer never
// receives a credential, or calculates the scope of a copied account.
export async function archiveReader({ services, call, ask, state, choice, name }) {
  const request = (op, params = {}, revision = state.revision) =>
    call('services', { ...params, op, revision })
  const original = state.routes.find((r) => r.id === '' && r.scope === choice.routeScope)
  if (choice.profileId !== '' || !original) throw Error('请重新选择当前朗读服务。')
  if (!name?.trim() || name.trim().length > 40) throw Error('请填写 1 到 40 字的常用配置名称。')
  name = name.trim()
  const { reader } = await request('sampleReaderCheck', { reader: choice })
  if (
    !(await ask(
      '将当前服务另存为「' + name + '」？',
      original.model +
        ' · ' +
        original.host +
        '。将把当前配置、已绑定样音以及加密凭据或密钥文件关联保留在本机。关闭角色独立朗读后，仍可在常用配置中管理这份副本。不会发送请求。',
      '另存并使用',
    ))
  )
    return null
  const next = await request('profileSave', { name, kind: 'speech', confirmed: true })
  const profile = next.profiles.find((item) => item.kind === 'speech' && item.name === name)
  const fresh = await services.refresh()
  const target = fresh.routes.find(
    (r) =>
      r.id === profile?.id &&
      r.protocol === original.protocol &&
      r.model === original.model &&
      r.host === original.host,
  )
  if (!target || fresh.revision !== next.revision)
    throw Error('已另存常用配置，但服务已改变。请重新打开并选择已保存的配置。')
  const updated = { ...reader, ...pick(target) }
  for (const name of ['primary', 'fallback']) {
    const source = reader[name]
    if (!source) continue
    if (source.profileId === '') updated[name] = pick(target, source.voice)
    else if (source.profileId.startsWith('fish-public:') && source.profileId.endsWith(':')) {
      const extra = await request('sampleReaderCheck', { list: true }, fresh.revision)
      const candidate = extra.public.find((r) => r.id === source.profileId + target.id)
      if (!candidate) throw Error('请在已保存的配置中重新选择制样来源。')
      updated[name] = pick(candidate, source.voice)
    }
  }
  return (await request('sampleReaderCheck', { reader: updated }, fresh.revision)).reader
}

// Never treat a missing assignment as consent to fall back to a different
// route. New profiles are offered for review, not bound until the user saves.
export function readerChoice(routes, saved, created) {
  const previous =
    saved && routes.find((r) => r.id === saved.profileId && r.scope === saved.routeScope)
  const selected = created
    ? (routes.find((r) => r.id === created)?.id ?? unavailable)
    : (previous?.id ?? (saved ? unavailable : none))
  return { previous, selected }
}

export async function readerDialog({ services, call, ask, book, role, actor, save, refreshed }) {
  let state, routes, extra, sources, previous
  const request = (op, params = {}) => call('services', { ...params, op, revision: state.revision })
  const saved = actor.reader
  async function reload() {
    const next = await services.refresh()
    const local = await call('services', { op: 'sampleLocal', revision: next.revision }).catch(
      () => null,
    )
    const choices = await call('services', {
      op: 'sampleReaderCheck',
      revision: next.revision,
      list: true,
      ...(saved ? { previous: { profileId: saved.profileId, routeScope: saved.routeScope } } : {}),
    })
    state = next
    routes = state.routes
    extra = choices
    sources = sourcesFor([...routes, ...(state.sampleDesigns || []), ...extra.public])
    if (local) sources.push(local)
  }
  await reload()
  const p = panel(
    role + ' · 朗读模型',
    [
      '<p class="muted readerBook"></p>',
      '<label>独立朗读模型<select name="target"></select></label>',
      '<div class="lineup"><button type="button" class="readerCreate">新建常用配置</button><button type="button" class="readerRecover" hidden>切回并核对原服务</button></div>',
      '<section class="readerOptions">',
      '<label class="service-toggle"><input type="checkbox" name="archive">另存为常用配置，切换服务后继续使用</label>',
      '<label hidden>常用配置名称<input name="archiveName" maxlength="40" placeholder="例如 角色专用 · 温和女声"></label>',
      '<label>本书音色<select name="voice"></select></label>',
      '<section class="readerSources">',
      '<button type="button" class="reuseSources" hidden>使用此模型记住的制样来源</button>',
      '<label>首选制样来源<select name="primary"></select></label>',
      '<label>首选声音<select name="primaryVoice"></select></label>',
      '<label class="service-toggle"><input type="checkbox" name="discover">按语言查询就绪模型或公共音色，查询前再确认</label>',
      '<label>备用制样来源<select name="fallback"></select></label>',
      '<label>备用声音<select name="fallbackVoice"></select></label>',
      '<label>每次 MOSS 注册（元）<input type="number" name="registerPrice" min="0" max="1000000" step="any" placeholder="按实际单价填写，免费填 0"></label>',
      '</section><p class="muted readerHelp"></p></section>',
      '<p class="muted readerInactive"></p>',
    ].join(''),
    '保存本书设置',
  )
  const field = (key) => p.get('[name=' + key + ']')
  const target = field('target')
  const source = (id) => sources.find((r) => r.id === id)
  const current = () => routes.find((r) => r.id === target.value)
  p.get('.readerBook').textContent =
    '仅对《' + book.title + '》生效。保留已有录音、原选声及同系列其他卷的设置。'
  function targets(created) {
    const choice = readerChoice(routes, saved, created)
    previous = choice.previous
    target.replaceChildren(
      new Option('关闭 · 恢复原选声', none),
      ...routes.map((r) => new Option(label(r), r.id)),
    )
    if (choice.selected === unavailable || (saved && !previous)) {
      const pending = new Option('原配置不可用 · 保留设置', unavailable)
      pending.disabled = true
      target.prepend(pending)
    }
    target.value = choice.selected
    render(!created)
  }
  let restoreFrom = saved
  const prior = (name) => {
    if (current()?.id !== restoreFrom?.profileId || current()?.scope !== restoreFrom?.routeScope)
      return
    const choice = restoreFrom?.[name]
    return choice &&
      source(choice.profileId)?.scope === choice.routeScope &&
      (!choice.voice || source(choice.profileId).voices.includes(choice.voice))
      ? choice
      : undefined
  }
  function showHelp() {
    const r = current()
    if (!r) return
    const designing = field('primary').value === native
    const custom = field('primary').value !== none && !designing
    const register = r.protocol === 'moss' && custom
    const amount = field('registerPrice')
    amount.closest('label').hidden = !register
    amount.disabled = !register
    amount.required = register
    const voice = field('voice').value
    const ready = voice && r.references.includes(voice)
    const primary = source(field('primary').value)
    const lookup = field('discover')
    const automatic = primary && !field('primaryVoice').value
    lookup.closest('label').hidden =
      !automatic || (!primary.publicOnly && !state.sampleSearchRoutes?.includes(primary.id))
    if (lookup.closest('label').hidden) lookup.checked = false
    lookup.disabled = !!primary?.publicOnly
    if (primary?.publicOnly) lookup.checked = true
    const note = designing
      ? voice
        ? '已有音色优先。清空本书音色后才会设计。'
        : '核对后将按声音描述和中性样句创建 MOSS 私有音色。提交前需另行确认费用。'
      : !custom
        ? r.requiresReference
          ? '自动匹配只选已绑定的样音。没有可用声音时可在「独立制样」准备，或指定首选来源。'
          : r.protocol === 'moss'
            ? '自动匹配只使用此账号已同步的公用音色。可手动选择自己的私有音色。'
            : r.protocol === 'fish'
              ? '自动选声时可查询公用音色库。私有设计与保存分别确认。'
              : '优先匹配此配置的音色。支持声音描述的模型可按角色特征拟定新声线。'
        : ready || (voice && register)
          ? '已有声音优先。清空本书音色后，制作时才会重新核对制样。'
          : '制作时核对中性样句、服务和费用。首选不可用时，改用备用来源另行确认。' +
            (register
              ? '样音可先试听，另经授权后才上传并注册为 MOSS 私有音色。'
              : '绑定后，参考音会随朗读稿发往 ' + r.host + '。')
    p.get('.readerHelp').textContent =
      note +
      (r.plain ? '该 Hub 使用明文 HTTP。' : '') +
      '保存仅记住偏好，不发出请求，也不保存调用授权。'
  }
  function sourceVoice(name, restore) {
    const r = source(field(name).value)
    const el = field(name + 'Voice')
    el.closest('label').hidden = !r || r.publicOnly
    const options = r && !r.publicOnly ? r.voices.filter((v) => !r.references.includes(v)) : []
    fillVoice(el, options, restore ? prior(name)?.voice : null, !!r && r.protocol !== 'system')
    if (name === 'primary') field('discover').checked = !!(restore && restoreFrom?.discover)
    showHelp()
  }
  function fill(name, list, restore) {
    const el = field(name)
    el.replaceChildren(
      new Option(name === 'primary' ? '使用模型原生选声' : '无备用来源', none),
      ...(name === 'primary' && current()?.protocol === 'moss'
        ? [new Option('MOSS · 按描述设计专属声音', native)]
        : []),
      ...list.map((r) => new Option(label(r), r.id)),
    )
    const old = restore && prior(name)
    el.value = old && list.some((r) => r.id === old.profileId) ? old.profileId : none
    if (
      name === 'primary' &&
      restore &&
      restoreFrom?.nativeDesign &&
      current()?.protocol === 'moss'
    )
      el.value = native
    sourceVoice(name, restore)
  }
  let available = []
  const showArchive = () => {
    const enabled = current()?.id === ''
    const archive = field('archive')
    archive.closest('label').hidden = !enabled
    if (!enabled) archive.checked = false
    const name = field('archiveName')
    name.disabled = name.closest('label').hidden = !archive.checked
    name.required = archive.checked
  }
  function fallback(restore) {
    const id = field('primary').value
    const disabled = id === none || id === native
    field('fallback').closest('label').hidden = disabled
    fill('fallback', disabled ? [] : available.filter((r) => r.id !== id && !r.publicOnly), restore)
  }
  function render(restore) {
    const r = current()
    showArchive()
    p.get('.readerOptions').hidden = !r
    const alert = p.get('.readerInactive')
    p.get('.readerRecover').hidden = !extra.recover
    alert.textContent =
      target.value === unavailable
        ? extra.recover
          ? '原服务 ' +
            extra.recover.model +
            ' · ' +
            extra.recover.host +
            ' 已停用。可切回全局服务，或选择独立常用配置。'
          : '原配置已移除或更换。请在设置中恢复原服务和模型，或选择新的常用配置。原绑定仍保留。'
        : !routes.length
          ? '尚无可用的在线服务。点击「新建常用配置」后可直接返回此角色。'
          : !r
            ? '选择已保存的配置可单独指定模型。若要在更换默认服务后继续沿用，请选一份常用配置。'
            : ''
    if (!r) {
      field('registerPrice').disabled = true
      return
    }
    fillVoice(field('voice'), r.voices, restore && previous ? saved.voice : null, true)
    const accepts = r.requiresReference || r.acceptsReference || r.protocol === 'moss'
    p.get('.readerSources').hidden = !accepts
    available = accepts
      ? sources.filter((s) => !(r.protocol === 'moss' && s.protocol === 'moss'))
      : []
    const preferred = extra.preferred.find(
      (item) => item.profileId === r.id && item.routeScope === r.scope,
    )
    const reuse = p.get('.reuseSources')
    reuse.hidden =
      !preferred ||
      [preferred?.primary, preferred?.fallback].some(
        (item) =>
          item &&
          !available.some(
            (s) =>
              s.id === item.profileId &&
              s.scope === item.routeScope &&
              (!item.voice || s.voices.includes(item.voice)),
          ),
      )
    reuse.onclick = () => {
      if (!preferred) return
      restoreFrom = preferred
      field('registerPrice').value = preferred.registerPrice ?? ''
      fill('primary', available, true)
      fallback(true)
      showHelp()
    }
    restoreFrom = saved
    field('registerPrice').value = restore ? (saved?.registerPrice ?? '') : ''
    fill('primary', available, restore)
    fallback(restore)
    if (
      restore &&
      previous &&
      ((saved.voice && field('voice').value !== saved.voice) ||
        ['primary', 'fallback'].some((key) => saved[key] && !prior(key)))
    )
      alert.textContent = '原音色或制样来源已失效，请重新核对。'
    showHelp()
  }
  async function configure(recover = false) {
    p.busy(true)
    p.error('')
    try {
      const id = await services.openReaderProfile(
        recover
          ? {
              protocol: extra.recover.protocol,
              revision: state.revision,
              routeScope: saved.routeScope,
            }
          : null,
      )
      if (!id) return
      await reload()
      refreshed?.()
      targets(recover ? null : id)
      if (!current()) throw Error('该配置不可用。请检查模型、地址和凭据，原绑定仍保留。')
    } catch (e) {
      p.error(e.message)
    } finally {
      p.busy(false)
    }
  }
  p.get('.readerCreate').onclick = () => configure()
  p.get('.readerRecover').onclick = () => configure(true)
  target.onchange = () => render(previous && previous.id === target.value)
  field('archive').onchange = showArchive
  field('primary').onchange = () => {
    sourceVoice('primary', false)
    fallback(false)
  }
  field('fallback').onchange = () => sourceVoice('fallback', false)
  field('primaryVoice').onchange = showHelp
  field('voice').onchange = showHelp
  targets()
  p.submit(async () => {
    const r = current()
    if (target.value === none) return save(null)
    if (!r) throw Error('请切回原服务、选择新配置或明确关闭独立模型。')
    const choice = pick(r, field('voice').value)
    if (choice.voice) choice.locked = true
    for (const name of ['primary', 'fallback']) {
      const selected = source(field(name).value)
      if (selected) choice[name] = pick(selected, field(name + 'Voice').value)
    }
    if (choice.primary && r.protocol === 'moss')
      choice.registerPrice = field('registerPrice').valueAsNumber
    if (choice.primary && field('discover').checked) choice.discover = true
    if (r.protocol === 'moss' && field('primary').value === native) choice.nativeDesign = true
    const reader = field('archive').checked
      ? await archiveReader({
          services,
          call,
          ask,
          state,
          choice,
          name: field('archiveName').value,
        })
      : (await request('sampleReaderCheck', { reader: choice })).reader
    if (!reader) return false
    return save(reader)
  })
}
