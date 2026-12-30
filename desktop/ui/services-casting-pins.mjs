import { panel } from './dialog.mjs'
import { voiceLabel } from './voice-labels.mjs'

const online = '在线 · '
const equal = (a, b) => JSON.stringify(a) === JSON.stringify(b)

async function audition({ actor, target, voice, draft }) {
  const p = panel(
    '核对样音 · ' + actor.role,
    [
      '<p class="muted"></p><audio controls></audio><p class="words"></p>',
      '<label>我有权将此声音用于本书及所选服务<input required type="checkbox" name="authorized"></label>',
    ].join(''),
    '绑定到本书角色',
  )
  const audio = p.get('audio')
  const url = URL.createObjectURL(new Blob([draft.bytes], { type: 'audio/wav' }))
  p.get('.muted').textContent =
    target.label +
    ' · ' +
    target.model +
    ' · ' +
    voiceLabel(voice) +
    '。样音将加密保存在本机，合成时与朗读稿一起发送至 ' +
    target.host +
    '。' +
    (target.plain ? '该接口使用明文 HTTP。' : '') +
    '取消后丢弃候选，已发生的费用不会退回。'
  p.get('.words').textContent = draft.text
  audio.src = url
  return new Promise((resolve) => {
    let approved = false
    p.submit(({ authorized }) => {
      approved = !!authorized
      return approved
    })
    p.el.addEventListener(
      'close',
      () => {
        audio.pause()
        URL.revokeObjectURL(url)
        resolve(approved)
      },
      { once: true },
    )
  })
}

function choose({ target, actor, reader, known, check, language }, tools) {
  if (reader.voice) return reader.voice
  const used = new Set(known.filter((a) => (a.profileId || '') === target.id).map((a) => a.voice))
  const available = target.voices.filter((v) => !used.has(v))
  if (reader.primary) {
    const free = available.find((v) => !target.references.includes(v) && v !== target.narratorVoice)
    return check.spare || free
  }
  if (target.protocol === 'moss') {
    const allowed = new Set(available)
    const candidates = check.public.filter((v) => allowed.has(online + v.id))
    if (!candidates.length) return
    return online + tools.assignPublic([actor], candidates)[0].id
  }
  if (
    actor.role === '旁白' &&
    target.narratorVoice &&
    target.references.includes(target.narratorVoice)
  )
    return target.narratorVoice
  const eligible = available.filter(
    (v) =>
      v !== target.narratorVoice && (!target.requiresReference || target.references.includes(v)),
  )
  if (actor.role === '旁白') return eligible[0]
  if (
    (target.protocol === 'mimo' && target.model === 'mimo-v2.5-tts') ||
    (target.protocol === 'hub' && ['qwen3_tts_customvoice', 'supertonic'].includes(target.model))
  ) {
    const id = tools.choosePreset(
      actor,
      language,
      eligible.map((v) => v.slice(online.length)),
      target.protocol === 'mimo',
      target.voices[0]?.slice(online.length),
    )
    return id ? online + id : null
  }
  if (target.protocol === 'fish' && !target.requiresReference)
    return eligible.find((v) => v.toLowerCase() !== target.voices[0]?.toLowerCase())
  return eligible[0]
}

async function directoryVoice(
  deps,
  { known, actor, reader, target, state, stopped, ensureMissing },
) {
  const { role, aliases, gender, age, style, manner } = actor
  if (
    !(await deps.ask(
      '为「' + role + '」查询 Hub 目录？',
      '将读取 ' +
        target.host +
        ' 的音色目录。仅在本机匹配人物资料，核对后保存。' +
        (target.plain ? '使用明文 HTTP。' : ''),
      '查询并匹配',
    )) ||
    stopped()
  )
    return null
  ensureMissing()
  const base = { reader, revision: state.revision, confirmed: true }
  const plan = await deps.call('hubMatchPlan', {
    ...base,
    used: known
      .filter((a) => a.voice?.startsWith(online))
      .map((a) => ({ voice: a.voice, profileId: a.profileId || '' })),
    people: [{ role, aliases, gender, age, style, manner }],
  })
  if (
    stopped() ||
    !(await deps.hubReview({ host: target.host, rows: [{ ...plan.rows[0], role }] })) ||
    stopped()
  )
    return null
  ensureMissing()
  const next = await deps.call('hubMatchApply', { ...base, ticket: plan.ticket })
  return { voice: online + plan.rows[0].voice, revision: next.revision }
}

async function fishVoice(deps, options, tools) {
  const {
    actor: person,
    reader,
    target,
    state,
    stopped,
    ensureMissing,
    known,
    data,
    task,
    reserve,
    check,
    voice,
  } = options
  const actor = {
    ...person,
    roleKey: JSON.stringify(['book', data.book.id, person.readerRole || person.role]),
  }
  const { role } = actor
  const scopes = new Set(
    state.routes.filter((r) => r.protocol === 'fish' && !r.requiresReference).map((r) => r.id),
  )
  const used = new Set(
    known
      .filter((a) => scopes.has(a.profileId || '') && a.voice?.startsWith(online))
      .map((a) => a.voice.slice(online.length).toLowerCase()),
  )
  used.add(target.voices[0].slice(online.length).toLowerCase())
  const available = voice && !used.has(voice.slice(online.length).toLowerCase())
  const wantsDesign =
    check.fish &&
    actor.rank <= check.fish.designRank &&
    !['对白', '第一人称说话人'].includes(role) &&
    !role.startsWith('未具名·')
  if (!wantsDesign && available) return { voice }
  const fields = { reader, book: data.book.id, batchId: task.batchId, revision: state.revision }
  const { session, roles, created } = await deps.call('fishActorState', {
    ...fields,
    roles: [actor.roleKey],
  })
  const params = { ...fields, session, roleKey: actor.roleKey }
  const { stage } = roles[0]
  if (stage === 'designing' || stage === 'failed')
    throw Error('此角色的 Fish 设计结果待核对，请先检查账单。')
  const designing = wantsDesign && (stage !== 'new' || created < check.fish.designLimit)
  if (!designing && available) return { voice }
  if (target.voices.length >= 150 && !target.voices.includes(online + roles[0].voice))
    throw Error('Fish 已有 150 个音色，请先整理。')
  const context = tools.voiceContext(actor, data.cues)
  let id, name
  if (designing) {
    const entry = {
      actor,
      context,
      fish: { ...roles[0], params },
      brief: actor.brief || '',
      account: target.label,
    }
    id = await tools.fishRole(
      deps,
      { ...check.fish, model: target.model },
      entry,
      (cost) => reserve(cost, { host: target.host, revision: state.revision, confirmed: true }),
      stopped,
      ensureMissing,
    )
    if (!id) return null
    if (used.has(id.toLowerCase())) throw Error('此 Fish 私有音色已有角色在使用，请手动核对。')
    name = '私有音色'
  } else {
    const results = await tools.fishSelections(
      {
        ask: deps.ask,
        call: (_, p) => {
          ensureMissing()
          return deps.call('fishActorPublic', {
            ...params,
            language: p.language,
            cursor: p.cursor,
            confirmed: true,
          })
        },
      },
      state,
      [{ actor, context }],
      used,
      stopped,
    )
    if (!results) return null
    id = results[0].id
    name = results[0].label || '公用音色'
  }
  if (
    stopped() ||
    !(await deps.ask(
      '为「' + role + '」使用 Fish 音色？',
      target.label +
        ' · ' +
        target.model +
        ' · ' +
        name +
        ' · ' +
        id +
        '。只绑定本书，朗读时再确认费用。',
      '确认绑定',
    )) ||
    stopped()
  )
    return null
  ensureMissing()
  const result = await deps.call('fishActorAdmit', { ...params, id, confirmed: true })
  return { voice: online + id, revision: result.revision }
}

async function directedVoice(
  deps,
  { actor, reader, target, known, state, stopped, ensureMissing, check },
  tools,
) {
  const used = new Set(
    known
      .filter((a) => (a.profileId || '') === target.id && a.voice?.startsWith(online))
      .map((a) => a.voice.slice(online.length)),
  )
  const direction = tools.actorDirection(target.model, actor, actor.brief, used)
  if (!direction) throw Error('没有可用的独立声线，请先核对角色声音描述。')
  const voice = online + direction
  const pin =
    check.pin && actor.rank <= 2 && target.acceptsReference && !target.references.includes(voice)
  if (
    !(await deps.ask(
      '为「' + actor.role + '」使用声音描述？',
      target.label +
        ' · ' +
        target.model +
        '。' +
        direction +
        '。合成时会把这段描述及朗读稿发送至 ' +
        target.host +
        '。' +
        (target.plain ? '使用明文 HTTP。' : '') +
        (pin ? '固定样音前将另行确认费用和权限。' : ''),
      '保存声音描述',
    )) ||
    stopped()
  )
    return null
  ensureMissing()
  const result = await deps.call('sampleReaderVoice', {
    reader,
    voice: direction,
    revision: state.revision,
    confirmed: true,
  })
  return { voice, revision: result.revision, pin }
}

async function createPrivate(
  deps,
  {
    state,
    actor,
    data,
    params,
    ensureMissing,
    stopped,
    task,
    reserve,
    checkpoint,
    moss,
    log,
    check,
    target,
  },
  tools,
) {
  const context = tools.voiceContext(actor, data.cues)
  const sample = tools.sample(context)
  const price = check.designPrice
  const cost = Math.ceil(price * (Array.from(sample).length * 100)) / 1e6
  const batch = [
    {
      actor,
      context,
      brief: actor.brief || tools.actorDirection('', actor, '', new Set()),
      sample,
    },
  ]
  const accepted = await deps.review({
    batch,
    cost,
    yuan: deps.yuan,
    policy: state.voicePolicy,
    created: log.created,
    automatic: task.auto,
    account: target.label,
  })
  if (!accepted || stopped()) return null
  ensureMissing()
  const plan = await moss('mossPlan', {
    book: data.book.id,
    batchId: task.batchId,
    roleKey: params.roleKey,
    mode: 'create',
    name: actor.role.slice(0, 50),
    brief: batch[0].brief,
    sample,
    price,
  })
  try {
    if (plan.cost !== cost) throw Error('MOSS 声音设计费率已改变，请重新核对。')
    if (stopped()) return null
    await reserve(cost, { host: target.host, revision: state.revision, confirmed: true })
    if (stopped()) return null
    ensureMissing()
    const reply = await moss('mossSubmit', { planId: plan.planId, confirmed: true })
    log.created++
    await checkpoint()
    return reply.voice.id
  } finally {
    await deps.call('mossDiscard', { planId: plan.planId }).catch(() => {})
  }
}

async function register(deps, options, tools) {
  const { state, actor, params, ensureMissing, stopped, task } = options
  const { call, ask } = deps
  let matchSession
  const moss = (op, args) =>
    call(op, {
      protocol: 'moss',
      revision: state.revision,
      reader: params.reader,
      matchSession,
      ...args,
    })
  const result = await moss('mossRoles', { roles: [params.roleKey], batchId: task.batchId })
  matchSession = result.session
  const { pending, voice } = result.roles[0]
  if (pending) throw Error('该角色的注册结果待确认，请先在对应账号的 MOSS 声音工作室核对。')
  let id
  if (voice) {
    if (voice.status !== 'ACTIVE' || voice.hidden)
      throw Error('该角色的私有音色已隐藏或尚未就绪，请先核对。')
    if (
      !(await ask(
        '恢复本书角色的私有音色？',
        actor.role + ' · ' + voice.name + '。不会重复生成或注册。',
        '恢复绑定',
      ))
    )
      return null
    id = voice.id
  } else {
    const log = (task.voiceMatch ??= { created: 0 })
    log.created = Math.max(log.created || 0, result.created)
    if (log.created + (log.skipped || 0) >= (state.voicePolicy?.limit ?? 10))
      throw Error('本批已达专属音色上限，请为该角色手动指定已有音色。')
    if (stopped()) return null
    id = params.reader.nativeDesign
      ? await createPrivate(deps, { ...options, moss, log }, tools)
      : await tools.registerFromSource(deps, { ...options, moss, log })
    if (!id) return null
  }
  if (stopped()) return null
  ensureMissing()
  await moss('mossAdmit', { confirmed: true, assignments: [{ roleKey: params.roleKey, id }] })
  return online + id
}

// Resolve only book-local readers here. The ordinary casting policy then
// sees their approved voices and can avoid assigning those to other actors.
export async function matchReaders(deps, options, tools) {
  let { state } = options
  const { data, task, actors, resolve, bind, reserve, checkpoint, stopped } = options
  const { ask, call, refresh } = deps
  const known = [...actors]
  const waiting = new Map()
  for (const cue of data.cues) {
    if (cue.current || !(cue.speech || cue.text || '').trim()) continue
    const actor = resolve(data.book, cue.role)
    if (!actor?.reader) continue
    if (actor.readerIssue && !actor.readerPending)
      throw Error(actor.role + ' · ' + actor.readerIssue)
    if (actor.readerPending) waiting.set(actor.readerRole || actor.role, actor)
    else known.push(actor)
  }
  for (const [role, person] of waiting) {
    if (stopped()) return null
    const count = data.cues.filter((c) =>
      [role, person.role, ...(person.aliases || [])].includes(c.role),
    ).length
    const actor = { ...person, rank: tools.rank(person, count) }
    const saved = structuredClone(actor.reader)
    const ensureMissing = () => {
      const current = resolve(data.book, role)
      if (!current?.readerPending || !equal(current.reader, saved))
        throw Error('「' + role + '」的朗读配置已改变，请重新核对。')
    }
    ensureMissing()
    const check = await call('sampleReaderCheck', { reader: saved, revision: state.revision })
    let reader = check.reader
    const target = state.routes.find(
      (r) => r.id === reader.profileId && r.scope === reader.routeScope,
    )
    if (!target) throw Error('请为「' + role + '」重新选择朗读模型。')
    const language =
      target.model === 'irodori_tts' ? 'Japanese' : tools.voiceContext(actor, data.cues).language
    const moss = target.protocol === 'moss' && (reader.primary || reader.nativeDesign)
    const others = known.filter((a) => a.role !== role && a.role !== actor.role)
    let voice = moss
      ? undefined
      : choose({ actor, reader, target, known: others, check, language }, tools)
    let reviewed = false
    if (!reader.primary && !reader.voice) {
      const match = check.hubDirectory
        ? directoryVoice
        : check.direction && role !== '旁白'
          ? directedVoice
          : target.protocol === 'fish' && !target.requiresReference && role !== '旁白'
            ? fishVoice
            : null
      if (match) {
        const result = await match(
          deps,
          { ...options, known: others, state, actor, voice, reader, target, check, ensureMissing },
          tools,
        )
        if (!result) return null
        voice = result.voice
        reviewed = result.revision !== undefined
        if (reviewed) {
          state = await refresh()
          if (result.revision !== state.revision) throw Error('服务配置已变化，请重新核对。')
          ensureMissing()
        }
        if (result.pin) reader = { ...reader, voice, primary: { ...reader, voice } }
      }
    }
    if (!moss && !voice)
      throw Error('「' + role + '」没有可用的独立声音，请在「角色与音色」手动选声或补充样音来源。')
    if (reader.primary || reader.nativeDesign) {
      const params = {
        reader,
        revision: state.revision,
        book: data.book.id,
        batchId: task.batchId,
        roleKey: JSON.stringify(['book', data.book.id, role]),
        targetId: target.id,
        targetVoice: voice,
        pin: true,
        narrator: role === '旁白',
        language,
        voiceGender: tools.gender(actor.gender),
        voiceAge: tools.age(actor.age),
      }
      if (reader.primary) {
        const { readerTicket } = await call('sampleReaderSlot', params)
        params.readerTicket = readerTicket
      }
      if (stopped()) return null
      if (moss) {
        voice = await register(
          deps,
          { ...options, state, actor, params, ensureMissing, check, target },
          tools,
        )
        if (!voice) return null
      } else {
        const draft = await tools.suggestForRole(deps, {
          state,
          actor,
          params,
          reserve,
          stopped,
          needsVoice: ensureMissing,
        })
        if (!draft) return null
        try {
          if (stopped()) return null
          ensureMissing()
          if (
            !(await (deps.readerReview || audition)({ actor, target, voice, draft })) ||
            stopped()
          )
            return null
          ensureMissing()
          await call('sampleAttach', { ...params, ticket: draft.ticket, confirmed: true })
        } finally {
          await call('sampleDiscard', { ticket: draft.ticket }).catch(() => {})
        }
      }
    } else if (!reviewed) {
      const item = check.public?.find((v) => online + v.id === voice)
      if (
        stopped() ||
        !(await ask(
          '为「' + role + '」绑定独立声音？',
          target.label +
            ' · ' +
            target.model +
            ' · ' +
            (item?.name || voiceLabel(voice)) +
            '。只更新本书。合成时将把朗读稿' +
            (target.references.includes(voice) ? '与样音' : '') +
            '发送至 ' +
            target.host +
            '。' +
            (target.plain ? '该接口使用明文 HTTP。' : ''),
          '确认绑定',
        ))
      )
        return null
    }
    if (stopped() && !reader.primary) return null
    const fresh = await refresh()
    if (!moss && fresh.revision !== state.revision + (reader.primary ? 1 : 0))
      throw Error('服务设置已改变，请重新核对独立朗读模型。')
    state = fresh
    const now = resolve(data.book, role)
    if (!equal(now?.reader, saved) || (!now?.readerPending && now?.voice !== voice))
      throw Error('该角色的独立朗读设置已变化，请重新核对。')
    const updated = state.routes.find((r) => r.id === target.id && r.scope === target.scope)
    if (
      !updated?.voices.includes(voice) ||
      (updated.requiresReference && !updated.references.includes(voice))
    )
      throw Error('角色音色或样音已变化，请重新核对。')
    const binding = { voice, profileId: target.id, routeScope: target.scope, readerExpected: saved }
    await bind(data.book, role, binding)
    known.push({ role, voice, profileId: target.id })
    await checkpoint()
  }
  return state
}
