import { test } from 'node:test'
import assert from 'node:assert/strict'
import { localPlan, rotateTakes, soundTimeline } from '../ui/sound-plan.mjs'

const assets = [
  ...['rain', 'window_rain', 'sea', 'night', 'forest', 'wind'].map((id) => ({
    id,
    kind: 'beds',
    pack: 'ambience',
  })),
  ...['calm', 'tender', 'tense', 'bg_chase'].map((id) => ({ id, kind: 'music' })),
  { id: 'md_knock', kind: 'shots', tags: ['敲门', '敲了敲门'], family: '木门', seconds: 0.4 },
  { id: 'md_second', kind: 'shots', tags: [], family: '木门', seconds: 0.6 },
  { id: 'md_ring', kind: 'shots', tags: ['敲门环'] },
  { id: 'em_start', kind: 'stings', tags: ['镜中竟没有'] },
  { id: 'nt_market', kind: 'beds', pack: 'effects', tags: ['军队入城'] },
  { id: 'env_hearth', kind: 'beds', pack: 'ambience', tags: ['壁炉里的火苗'] },
]
const lines = (...texts) => texts.map((text) => ({ text, role: '旁白', durationMs: 2000 }))
const configured = { scene: 'auto', score: 'auto', effects: true }
const plan = (cues) => localPlan(cues, assets)
const event = (line, id, values = {}) => ({
  line,
  id,
  kind: assets.find((a) => a.id === id)?.kind,
  depth: 1,
  fraction: 0,
  offset: 0,
  span: 0,
  ...values,
})
const ids = (rows) => rows.map((e) => [e.line, e.id])

test('narration changes environments, respects intervening dialogue and can stop an automatic bed', () => {
  const cues = lines(
    '深夜下起了雨。',
    '“我听见了海浪。”',
    '雨停了。',
    '她走进小屋。',
    '雨声越来越大。',
    '两人冲进了雨幕。',
    '雨终于停了。',
  )
  cues[2].role = '阿诚'
  assert.deepEqual(ids(plan(cues)), [
    [1, 'rain'],
    [4, 'window_rain'],
    [6, 'rain'],
    [7, ''],
  ])
  const changes = soundTimeline(cues, assets, plan(cues), { scene: 'auto' })
  assert.deepEqual(
    changes.map((e) => [e.atMs, e.endMs]),
    [
      [0, 6000],
      [6000, 10000],
      [10000, 12000],
    ],
  )
  assert.deepEqual(
    ids(
      plan(
        lines(
          '虫鸣阵阵。',
          '虫鸣渐渐消失。',
          '他们来到海边。',
          '第二天。',
          '他们走进森林。',
          '狂风呼啸。',
        ),
      ),
    ),
    [
      [1, 'night'],
      [2, ''],
      [3, 'sea'],
      [4, ''],
      [5, 'forest'],
      [6, 'wind'],
    ],
  )
})

test('local effects ignore hypothetical, quoted, negated or planned events and choose a specific trigger', () => {
  const cues = lines(
    '他没有敲门。',
    '如果下起了雨怎么办？',
    '她想起了那年的海浪。',
    '「林中鸟鸣。」',
    '不要敲门。',
    '他打算敲门。',
    '别敲门。',
    '他回忆起敲门声。',
    '他敲门环。',
    '识别成功后他敲了敲门。',
    '“敲门”之后，他敲门了。',
    '镜中竟没有他。',
    '如果镜中竟没有他。',
  )
  const rows = plan(cues)
  assert.deepEqual(ids(rows), [
    [9, 'md_ring'],
    [10, 'md_knock'],
    [11, 'md_second'],
    [12, 'em_start'],
  ])
  assert.equal(rows[2].fraction, cues[10].text.lastIndexOf('敲门') / cues[10].text.length)
  assert.deepEqual(ids(plan(lines('军队入城。', '脚步声渐远。', '壁炉里的火苗。'))), [
    [1, 'nt_market'],
    [2, ''],
    [3, 'env_hearth'],
  ])
})

test('scene and score hints override independently and remembered variants rotate deterministically', () => {
  const cues = lines(
    '海浪拍打着船舷。',
    '海浪拍打着船舷，气氛骤然紧张。',
    '他敲门。',
    '他一路狂奔。',
  )
  cues[0].hints = { scene: 'rain', score: 'tender' }
  cues[1].hints = { keepScene: true }
  cues[2].hints = { scene: 'none', score: 'none' }
  const memory = { scene: 'sea', score: 'tense', recent: ['md_knock'] }
  const rows = localPlan(cues, assets, memory)
  assert.deepEqual(ids(rows), [
    [1, 'rain'],
    [1, 'tender'],
    [2, 'tense'],
    [3, ''],
    [3, ''],
    [3, 'md_second'],
    [4, 'bg_chase'],
  ])
  assert.deepEqual(rows, localPlan(cues, assets, memory))
  const takes = [event(1, 'md_knock'), event(2, 'md_knock', { manual: true }), event(3, 'md_knock')]
  assert.deepEqual(ids(rotateTakes(takes, assets)), [
    [1, 'md_knock'],
    [2, 'md_knock'],
    [3, 'md_second'],
  ])
  assert.deepEqual(
    ids(rotateTakes(takes, assets, { lastTakes: { 木门: 'md_second' }, recent: ['md_knock'] })),
    [
      [1, 'md_knock'],
      [2, 'md_knock'],
      [3, 'md_second'],
    ],
  )
  assert.deepEqual(ids(localPlan(lines('他打开信封。'), assets, memory)), [
    [1, 'sea'],
    [1, 'tense'],
  ])
})

test('three independent channels, temporary pure voice and fixed tracks keep the plan intact', () => {
  const cues = lines('窗外下着雨，气氛骤然紧张。', '他松了一口气。', '他敲门。', '两人紧紧相拥。')
  const events = plan(cues)
  const original = structuredClone(events)
  assert.deepEqual(soundTimeline(cues, assets, events), [])
  assert.deepEqual(soundTimeline(cues, assets, events, { ...configured, pureVoice: true }), [])
  const fixed = soundTimeline(cues, assets, events, { scene: 'forest', score: 'bg_chase' })
  assert.deepEqual(
    fixed.map((e) => [e.id, e.atMs, e.endMs, e.gain]),
    [
      ['forest', 0, 8000, 0.14],
      ['bg_chase', 0, 8000, 0.08],
    ],
  )
  assert.deepEqual(
    soundTimeline(cues, assets, events, configured)
      .filter((e) => e.kind === 'music')
      .map((e) => [e.id, e.atMs, e.endMs]),
    [
      ['tense', 0, 2000],
      ['calm', 2000, 6000],
      ['tender', 6000, 8000],
    ],
  )
  assert.deepEqual(events, original)
  assert.equal(soundTimeline(cues, assets, [], { score: 'auto' })[0].id, 'calm')
  assert.deepEqual(soundTimeline(cues, [], events, configured), [])
  assert.deepEqual(soundTimeline(cues, assets, events, { scene: 'absent', score: 'absent' }), [])
})

test('an automatic local theme waits for the change of mood in the text', () => {
  const cues = lines('有人走进屋。', '他靠近窗边。', '气氛骤然紧张。')
  const timed = soundTimeline(cues, assets, plan(cues), { score: 'auto' })
  assert.deepEqual(
    timed.map((row) => [row.id, row.atMs]),
    [
      ['calm', 0],
      ['tense', 4000],
    ],
  )
})

test('repeating the same loop continues it, while silence and depth changes start a new layer', () => {
  const cues = lines('起', '承', '转', '合')
  const events = [
    event(1, 'rain', { span: 3500 }),
    event(2, 'rain', { span: 1500 }),
    event(3, 'rain'),
    event(4, 'rain', { depth: 2 }),
    event(1, 'calm', { id: '' }),
    event(3, 'tense'),
  ]
  const timed = soundTimeline(cues, assets, events, configured)
  assert.deepEqual(
    timed.filter((row) => row.kind === 'beds').map((row) => [row.atMs, row.endMs]),
    [
      [0, 3500],
      [4000, 6000],
      [6000, 8000],
    ],
  )
  assert.deepEqual(
    timed.filter((row) => row.kind === 'music').map((row) => [row.id, row.atMs]),
    [
      ['calm', 0],
      ['tense', 4000],
    ],
  )
})

test('retakes shift anchors, preserve pauses and clamp hits to the current cue', () => {
  const cues = lines('甲', '乙', '丙')
  cues[0].pauseMs = 320
  const events = [
    event(2, 'md_knock', { fraction: 0.5, offset: 20, depth: 3 }),
    event(3, 'md_second', { offset: -1500, manual: true }),
    event(2, 'rain', { fraction: 0.1, span: 1000, depth: 2 }),
    event(3, 'tender', { span: 10 }),
    event(7, 'tense'),
    event(1, 'md_knock', { kind: 'music' }),
  ]
  const run = () => soundTimeline(cues, assets, events, configured)
  const changed = run()
  assert.deepEqual(
    changed.map((e) => [e.id, e.atMs, e.endMs]),
    [
      ['tender', 0, 6320],
      ['rain', 2520, 3520],
      ['md_knock', 3340, 3740],
      ['md_second', 4320, 4920],
    ],
  )
  assert.equal(changed[2].gain, 0.3)
  assert.equal(changed[1].gain, 0.14 * 0.85 * 0.64)
  cues[1].durationMs = 5000
  assert.equal(run().find((e) => e.id === 'md_knock').atMs, 4840)
})

test('the 1.5 second automatic guard permits intentionally dense manual actions', () => {
  const cues = lines('几次敲门')
  const events = [
    event(1, 'md_knock'),
    event(1, 'md_second', { fraction: 0.2 }),
    event(1, 'em_start', { fraction: 0.75 }),
  ]
  assert.deepEqual(ids(soundTimeline(cues, assets, events, { effects: true })), [
    [1, 'md_knock'],
    [1, 'em_start'],
  ])
  assert.equal(
    soundTimeline(
      cues,
      assets,
      events.map((e) => ({ ...e, manual: true })),
      { effects: true },
    ).length,
    3,
  )
  assert.deepEqual(soundTimeline(cues, assets, events, { effects: true, effectsVolume: 0 }), [])
})
