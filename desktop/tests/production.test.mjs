import assert from 'node:assert/strict'
import test from 'node:test'
import { chapterRanges } from '../ui/casting.mjs'

test('selected chapter ranges merge overlaps without expanding long books', () => {
  assert.deepEqual(chapterRanges('4，1-2、3，4，8至10000', 10000), [
    [1, 4],
    [8, 10000],
  ])
  assert.deepEqual(chapterRanges(' ', 12), [])
  for (const input of ['1,', '2-1', '0', '-1', '1...2', '1，99', '章节'])
    assert.throws(() => chapterRanges(input, 12))
})

// Exercise the queue with explicit IPC barriers. Window layout and controls are covered separately.
const ui = new Map()
function element(id) {
  if (!ui.has(id))
    ui.set(id, {
      classList: { toggle() {} },
      append() {},
      addEventListener() {},
      querySelector: element,
      querySelectorAll: () => [],
      showModal() {
        this.open = true
      },
      close() {
        this.open = false
      },
    })
  return ui.get(id)
}
globalThis.document = { querySelector: element, createElement: element }
let bridge
globalThis.window = { tingmo: { call: (...args) => bridge(...args) } }
const { production } = await import('../ui/production.mjs')

function start(prefs, options = {}) {
  const { restoredTasks, run = true, ...settings } = options
  const jobs = production({
    prefs,
    book: () => null,
    voices: () => ['本机'],
    notify() {},
    guard: (fn) => fn,
    ask: async () => true,
    getSpeech: (line, source) => ({ voice: source.directVoice, text: line.speech || line.text }),
    updated() {},
    flush: async () => true,
    savePrefs: async () => {},
    ...settings,
  })
  jobs.restore(restoredTasks)
  element('.queueIndicator').onclick()
  const task = run ? element('.queueToggle').onclick() : undefined
  return { jobs, task }
}
const saved = () => ({
  production: {
    book: 4,
    title: '目送',
    first: 1,
    last: 2,
    chapter: 1,
    skipped: [1],
    directVoice: '本机',
  },
})
const chapter = () => ({
  book: { id: 4 },
  chapter: 2,
  cues: [
    { id: 1, role: '旁白', text: '山色变深。', speech: '修改后的旁白。' },
    { id: 2, role: '白鹭', text: '我回来了。' },
  ],
})

function boundedScope({ text = false, cancel = false, changed = false, reference = false } = {}) {
  const prefs = {
    production: {
      book: 4,
      title: '测试书',
      first: 1,
      last: 3,
      chapter: 1,
      skipped: [2],
      limit: 0.5,
      batchApproval: true,
      scriptOnly: text,
      auto: text,
      reviewed: !text,
    },
  }
  const calls = [],
    approvals = []
  const state = {
    revision: 1,
    limit: 2,
    usage: { spend: 0 },
    chat: { url: 'https://text.invalid/chat' },
  }
  const services = {
    refresh: async () => state,
    estimate: (lines) => ({
      revision: state.revision,
      limit: state.limit,
      used: 0,
      host: 'voice.invalid',
      hosts: ['voice.invalid'],
      referenceHosts: reference && calls.length ? ['voice.invalid'] : [],
      routes: [{ id: 'route', host: 'voice.invalid', model: 'demo' }],
      characters: lines.length * 6,
      cost: lines.length * 0.1,
    }),
  }
  bridge = async (method, p) => {
    if (method === 'open') {
      assert.notEqual(p.chapter, 2)
      return {
        book: { id: 4 },
        chapter: p.chapter,
        cues: [{ id: 1, text: '山色渐深。', role: '旁白', speech: '' }],
      }
    }
    if (method === 'services' && text) {
      if (p.op === 'state') return state
      if (p.op === 'plan') return { sizes: [1], cost: 0.1 }
      if (p.op === 'analyze') {
        calls.push('analyze')
        return [{ id: 1, role: '小兰' }]
      }
    }
    if (method === 'updateCues') return { cues: p.cues }
    if (method === 'speakCue') {
      calls.push(p.chapter)
      if (changed) state.revision++
      return { current: 'v' + p.chapter }
    }
    throw Error('unexpected dispatch ' + method)
  }
  const ask = async (title, details) => {
    approvals.push([title, details])
    return !cancel
  }
  const { task } = start(prefs, {
    services,
    ask,
    getSpeech: (line) => ({
      voice: '在线 · 测试',
      text: line.text,
      serviceRevision: state.revision,
    }),
  })
  return { calls, approvals, prefs, task }
}
test('one confirmed bounded run calls only the two selected chapters, and never asks for each chapter again', async () => {
  for (const text of [false, true]) {
    const run = boundedScope({ text })
    await run.task
    assert.deepEqual(run.calls, text ? ['analyze', 'analyze'] : [1, 3])
    assert.equal(run.approvals.length, 1)
    assert.match(run.approvals[0][1], text ? /text\.invalid/ : /voice\.invalid/)
    assert.match(run.approvals[0][1], /1、3/)
    assert.equal(run.prefs.production, undefined)
  }
})
test('cancel sends nothing, changed configuration or an unapproved sample stops the remaining requests', async () => {
  for (const reason of ['cancel', 'changed', 'reference']) {
    const run = boundedScope({ [reason]: true })
    await run.task
    assert.deepEqual(run.calls, reason === 'cancel' ? [] : [1])
    assert.equal(run.approvals.length, 1)
    assert.equal(run.prefs.production.book, 4)
    assert.doesNotMatch(JSON.stringify(run.prefs.production), /\.invalid|voiceHosts/)
  }
})

test('script-only queue applies role proposals to selected chapters without calling speech', async () => {
  const prefs = {
    production: {
      book: 4,
      first: 1,
      last: 9,
      chapter: 1,
      ranges: [
        [1, 1],
        [7, 7],
        [9, 9],
      ],
      scriptOnly: true,
    },
  }
  const applied = [],
    calls = []
  bridge = async (method, p) => {
    calls.push(method)
    if (method === 'open')
      return {
        book: { id: 4 },
        chapter: p.chapter,
        cues: [{ id: 1, role: '对白', text: '“你好。”' }],
      }
    if (method === 'services' && p.op === 'state')
      return { revision: 1, chat: { url: 'https://example.invalid' } }
    if (method === 'services' && p.op === 'plan') return { cost: 0, sizes: [1] }
    if (method === 'services' && p.op === 'analyze') return [{ id: 1, role: '阿言' }]
    if (method === 'updateCues') {
      applied.push(p.chapter)
      return { cues: p.cues }
    }
    throw Error('unexpected dispatch')
  }
  await start(prefs).task
  assert.deepEqual(applied, [1, 7, 9])
  assert.equal(calls.includes('speakCue'), false)
  assert.equal(prefs.production, undefined)
})

test('shutdown waits for an in-flight recording, saves progress and resumes only missing cues', async () => {
  const prefs = saved(),
    ready = Promise.withResolvers(),
    result = Promise.withResolvers()
  const data = chapter(),
    emitted = []
  bridge = async (method, p) => {
    assert.equal(p.chapter, 2)
    if (method === 'open') return structuredClone(data)
    assert.equal(method, 'speakCue')
    emitted.push(p.speech.text)
    if (p.id === 1) {
      ready.resolve()
      await result.promise
    }
    data.cues[p.id - 1].current = 'recorded'
    return { current: 'recorded', durationMs: 500 }
  }
  const { jobs, task } = start(prefs)
  await Promise.race([ready.promise, task.then(() => assert.fail('expected an active recording'))])
  let done = false
  const closing = jobs.settle().then(() => {
    done = true
  })
  await new Promise((resolve) => setImmediate(resolve))
  assert.equal(done, false)
  result.resolve()
  await closing
  assert.deepEqual(emitted, ['山色变深。'])
  assert.equal(prefs.production.chapter, 2)
  assert.equal(data.cues[0].speech, '修改后的旁白。')
  await start(prefs).task
  assert.deepEqual(emitted, ['山色变深。', '我回来了。'])
  assert.equal(prefs.production, undefined)
})

test('malformed chapter keeps only failed work and resumes without repeating successful chapters', async () => {
  const prefs = {
    production: { book: 4, first: 1, last: 3, chapter: 1, scriptOnly: true, auto: true, limit: 1 },
  }
  const applied = []
  let broken = true
  bridge = async (method, p) => {
    if (method === 'open')
      return {
        book: { id: 4 },
        chapter: p.chapter,
        cues: [{ id: 1, role: '对白', text: '“你好' + p.chapter + '。”' }],
      }
    if (method === 'services') {
      if (p.op === 'state') return { revision: 1, chat: { url: 'https://example.invalid' } }
      if (p.op === 'plan') return { cost: 0.1, sizes: [1] }
      if (p.op === 'analyze') {
        if (broken && p.cues[0].text.includes('2')) throw Error('语言模型未返回有效 JSON')
        return [{ id: 1, role: '白鹭' }]
      }
    }
    if (method === 'updateCues') {
      applied.push(p.chapter)
      return { cues: p.cues }
    }
    throw Error('unexpected call')
  }
  await start(prefs).task
  assert.deepEqual(applied, [1, 3])
  assert.deepEqual(prefs.production.ranges, [[2, 2]])
  assert.equal(prefs.production.spent, 300000)
  broken = false
  await start(prefs).task
  assert.deepEqual(applied, [1, 3, 2])
  assert.equal(prefs.production, undefined)
})
test('stopping while the online quote loads prevents both confirmation and dispatch', async () => {
  const ready = Promise.withResolvers(),
    result = Promise.withResolvers(),
    prefs = saved()
  prefs.production.directVoice = '在线 · 云'
  const calls = []
  bridge = async (method) => {
    calls.push(method)
    return { ...chapter(), cues: [{ id: 1, text: '山色变深。' }] }
  }
  const { jobs, task } = start(prefs, {
    voices: () => ['在线 · 云'],
    ask: () => {
      calls.push('ask')
      return true
    },
    services: {
      estimate: () => ({ revision: 1, host: 'example.invalid', characters: 5, cost: 0 }),
      refresh: () => {
        ready.resolve()
        return result.promise
      },
    },
  })
  await Promise.race([ready.promise, task.then(() => assert.fail('expected quote'))])
  const closing = jobs.settle()
  result.resolve()
  await closing
  assert.deepEqual(calls, [])
  assert.equal(prefs.production.chapter, 2)
})

for (const mode of [
  'transport',
  'provider',
  'refusal',
  'saved-response',
  'parallel',
  'group-fallback',
]) {
  test('online speech recovery: ' + mode, async () => {
    const prefs = {
      production: {
        book: 4,
        title: '第一卷',
        first: 1,
        last: 1,
        chapter: 1,
        directVoice: '在线 · 测试',
        limit: 1,
      },
    }
    const parallel = mode === 'parallel'
    const data = {
      book: { id: 4 },
      chapter: 1,
      cues: (parallel ? [1, 2, 3, 4] : [1, 2, 3]).map((id) => ({
        id,
        text: '句子' + id,
        role: '旁白',
      })),
    }
    const other = {
      book: 5,
      title: '第二卷',
      first: 1,
      last: 1,
      chapter: 1,
      directVoice: '在线 · 测试',
    }
    prefs.laterTasks = [other]
    const calls = [],
      reviews = []
    let persisted,
      lost = true,
      approve = true
    bridge = async (method, p) => {
      assert.equal(method, 'open')
      assert.equal(p.book, 4)
      return structuredClone(data)
    }
    window.tingmo.metered = async (method, p) => {
      if (method === 'speakGroup') {
        assert.equal(mode, 'group-fallback')
        calls.push('group')
        assert.deepEqual(
          persisted[0].pendingSpeech.at(-1).cues.map(({ id }) => id),
          p.items.map(({ id }) => id),
        )
        return { value: null, costMicros: 0 }
      }
      assert.equal(method, 'speakCue')
      assert.ok(
        persisted[0].pendingSpeech.some((row) => row.cues.some((cue) => cue.id === p.id)),
        'checkpoint before dispatch',
      )
      calls.push(p.id)
      if (p.id === 2 && lost) {
        if (mode === 'refusal') return { error: 'limit', status: 429, costMicros: 0 }
        if (mode === 'provider')
          return { error: 'timeout', outcomeUnknown: true, costMicros: 100000 }
        if (mode === 'saved-response') data.cues[1].current = 'recorded-2'
        throw Error('IPC response lost after provider accepted')
      }
      data.cues[p.id - 1].current = 'recorded-' + p.id
      return { value: { current: 'recorded-' + p.id }, costMicros: 100000 }
    }
    const options = {
      voices: () => ['在线 · 测试'],
      services: {
        refresh: async () => ({}),
        estimate: (lines) => ({
          revision: 1,
          host: 'voice.invalid',
          cost: lines.length * 0.1,
          characters: lines.length * 3,
        }),
        speechPolicy: () =>
          parallel
            ? { protocol: 'moss', concurrency: 3 }
            : mode === 'group-fallback'
              ? { merge: true }
              : {},
      },
      getSpeech: (line) => ({ voice: '在线 · 测试', text: line.text, pauseMs: 0 }),
      ask: async (title, details) => {
        reviews.push({ title, details })
        return approve
      },
      saveTasks: async (tasks) => {
        persisted = JSON.parse(JSON.stringify(tasks))
      },
    }
    try {
      await start(prefs, options).task
      const before = parallel ? [1, 2, 3] : mode === 'group-fallback' ? ['group', 1, 2] : [1, 2]
      assert.deepEqual(calls, before)
      const spend =
        parallel || mode === 'group-fallback' ? 300000 : mode === 'refusal' ? 100000 : 200000
      assert.equal(persisted[0].spent, spend)
      assert.equal(data.cues[0].current, 'recorded-1')
      assert.deepEqual(persisted[1], other)
      if (mode === 'refusal') assert.equal(persisted[0].pendingSpeech, undefined)
      else
        assert.deepEqual(
          persisted[0].pendingSpeech.map((row) => row.cues.map((cue) => cue.id)),
          [[2]],
        )
      lost = false
      const reload = start({}, { ...options, restoredTasks: persisted, run: false })
      assert.deepEqual(calls, before)
      if (mode !== 'refusal') assert.match(element('.queueStatus').textContent, /第 2 句/)
      reviews.length = 0
      approve = false
      await element('.queueToggle').onclick()
      assert.deepEqual(calls, before)
      if (['refusal', 'saved-response'].includes(mode)) {
        assert.doesNotMatch(reviews[0].details, /上次请求结果未确认/)
        assert.equal(persisted[0].pendingSpeech, undefined)
      } else {
        assert.match(reviews[0].details, /第 2 句/)
        assert.match(reviews[0].details, /voice\.invalid/)
        assert.doesNotMatch(reviews[0].details, /第 3 句|第 4 句/)
      }
      assert.equal(persisted[0].spent, spend)
      approve = true
      await element('.queueToggle').onclick()
      assert.deepEqual(
        calls,
        parallel
          ? [1, 2, 3, 2, 4]
          : mode === 'saved-response'
            ? [1, 2, 3]
            : mode === 'group-fallback'
              ? ['group', 1, 2, 'group', 2, 3]
              : [1, 2, 2, 3],
      )
      assert.equal(data.cues[0].current, 'recorded-1')
      if (parallel) assert.equal(data.cues[2].current, 'recorded-3')
      assert.deepEqual(persisted, [other])
      await reload.jobs.settle()
    } finally {
      delete window.tingmo.metered
    }
  })
}

test('pause while persisting a dispatch records neither a sent cue nor a charge', async () => {
  const checkpoint = Promise.withResolvers(),
    release = Promise.withResolvers()
  const prefs = {
    production: {
      book: 4,
      title: '测试',
      first: 1,
      last: 1,
      chapter: 1,
      directVoice: '在线 · 测试',
      limit: 1,
    },
  }
  let persisted,
    sent = 0
  bridge = async (method) => {
    assert.equal(method, 'open')
    return { book: { id: 4 }, chapter: 1, cues: [{ id: 1, text: '测试', role: '旁白' }] }
  }
  window.tingmo.metered = async () => {
    sent++
    return { costMicros: 100000, value: { current: 'new' } }
  }
  try {
    const { jobs, task } = start(prefs, {
      voices: () => ['在线 · 测试'],
      getSpeech: (cue) => ({ voice: '在线 · 测试', text: cue.text }),
      services: {
        refresh: async () => ({}),
        estimate: (lines) => ({
          revision: 1,
          host: 'voice.invalid',
          cost: lines.length * 0.1,
          characters: lines.length,
        }),
      },
      saveTasks: async (tasks) => {
        persisted = JSON.parse(JSON.stringify(tasks))
        if (persisted[0]?.pendingSpeech?.length) {
          checkpoint.resolve()
          await release.promise
        }
      },
    })
    await Promise.race([
      checkpoint.promise,
      task.then(() => assert.fail('missing dispatch checkpoint')),
    ])
    const closing = jobs.settle()
    release.resolve()
    await closing
    assert.equal(sent, 0)
    assert.equal(persisted[0].pendingSpeech, undefined)
    assert.equal(persisted[0].spent, 0)
  } finally {
    delete window.tingmo.metered
  }
})
