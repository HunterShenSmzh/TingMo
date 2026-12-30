import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { mkdtemp, readdir, readFile, writeFile, unlink, rmdir } from 'node:fs/promises'
import { createAgreement } from '../shell/export-agreement.cjs'
import { createExporter } from '../shell/exporter.cjs'
import { mixOptions, mixWave, prepareMix } from '../shell/export-mix.cjs'
import { encodeMp3 } from '../shell/recording-codec.cjs'
import { encodeWave } from '../ui/pcm.mjs'

test('consent is local to a profile, explicit and independent of the agreement reader', async (t) => {
  const profile = await mkdtemp(join(tmpdir(), 'tingmo-agreement-'))
  t.after(async () => {
    await unlink(join(profile, 'agreement-1.0'))
    await rmdir(profile)
  })
  const agreement = createAgreement(profile)
  assert.match(await agreement({ action: 'text' }), /听墨用户协议 1\.0[\s\S]+纯人声同样适用/)
  await assert.rejects(agreement({ action: 'invalid' }), /未知用户协议/)
  assert.equal((await agreement()).accepted, false)
  assert.deepEqual(await readdir(profile), [])
  assert.equal((await agreement({ action: 'accept' })).accepted, true)
  assert.equal((await createAgreement(profile)()).accepted, true)
  assert.equal((await agreement({ action: 'accept' })).accepted, true)
  assert.deepEqual(await readdir(profile), ['agreement-1.0'])
})

const assets = [
  { id: 'pulse', kind: 'shots' },
  { id: 'sceneA', kind: 'beds' },
  { id: 'themeA', kind: 'music' },
]
const revision = 1
const settings = Object.freeze({
  scene: 'sceneA',
  score: '',
  effects: false,
  effectsVolume: 0.5,
  sceneVolume: 0.25,
  scoreVolume: 0.1,
  pureVoice: true,
})
const state = () => ({ assets, revision, settings })
const select = (...layers) => ({ revision, layers })
const check = () => {}

test('mix is opt-in and only accepts installed, audible layers from this revision', async () => {
  assert.deepEqual(mixOptions(state()), {
    mix: { revision, gains: { effects: 0.5, scene: 0.25, score: 0.1 } },
  })
  assert.deepEqual(mixOptions({ assets: [{ id: 'a', kind: 'stings' }] }).mix.gains, {
    effects: 0.5,
  })
  assert.equal(
    await prepareMix(
      null,
      24000,
      () => assert.fail(),
      () => assert.fail(),
    ),
    null,
  )
  for (const bad of [
    true,
    [],
    { layers: ['effects'] },
    select('file'),
    select('__proto__'),
    select('toString'),
    select(),
    { revision: 2, layers: ['score'] },
  ])
    await assert.rejects(prepareMix(bad, 24000, state, check), /音效资源/)
  await assert.rejects(
    prepareMix(
      select('effects'),
      24000,
      () => ({ ...state(), settings: { effectsVolume: 0 } }),
      check,
    ),
    /静音/,
  )
  await assert.rejects(
    prepareMix(select('scene'), 24000, () => ({ ...state(), settings: { scene: 'pulse' } }), check),
    /固定音轨/,
  )
})

test('mix uses the actual cue clock and preserves fixed choices regardless of live mute', async () => {
  let actual
  const mix = await prepareMix(
    { ...select('scene', 'score'), file: '/invalid', scoreVolume: 1 },
    44100,
    state,
    (...args) => {
      actual = args
      return []
    },
  )
  const rows = [
    { cue: { role: '旁白', text: '一' }, start: 0, end: 4410 },
    { cue: { role: '小树', text: '二' }, start: 6615, end: 15435 },
  ]
  await mix.render(7, 3, rows, { size: 44 + 44100 * 2 }, check)
  assert.deepEqual(actual, [
    7,
    3,
    [
      { ...rows[0].cue, durationMs: 100, pauseMs: 50 },
      { ...rows[1].cue, durationMs: 200, pauseMs: 650 },
    ],
    { ...settings, pureVoice: false, score: 'auto' },
  ])
  assert.equal(mix.used, false)
  const wrong = await prepareMix(select('effects'), 24000, state, () => [
    { id: 'themeA', kind: 'music', file: 'wrong', gain: 0.25 },
  ])
  await assert.rejects(wrong.render(1, 1, rows, { size: 44 + 48000 }, check), /音效资源/)
  let current = revision
  const stale = await prepareMix(
    select('scene'),
    24000,
    () => ({ ...state(), revision: current }),
    () => {
      current++
      return []
    },
  )
  await assert.rejects(stale.render(1, 1, rows, { size: 44 + 48000 }, check), /音效资源/)
})

function memoryVoice(rate, seconds) {
  const frames = rate * seconds
  const data = Buffer.alloc(frames * 2 + 44)
  data.fill(7, 0, 44)
  const file = {
    async read(buffer, offset, len, position) {
      return { bytesRead: data.copy(buffer, offset, position, position + Math.min(1801, len)) }
    },
    async write(buffer, offset, len, position) {
      return { bytesWritten: buffer.copy(data, position, offset, offset + Math.min(1603, len)) }
    },
  }
  const at = (ms) => data.readInt16LE(44 + Math.round((ms * rate) / 1000) * 2)
  return { file, data, frames, at }
}

test('short effects play once, adjacent manual hits replace the tail, peaks never wrap', async () => {
  const rate = 24000
  const { file, data, frames, at } = memoryVoice(rate, 2)
  data.writeInt16LE(30000, 44 + rate * 2)
  const effect = { kind: 'shots', id: 'pulse', file: 'pulse', atMs: 1000, endMs: 1700, gain: 0.5 }
  const load = (key) => new Int16Array(2400).fill(key === 'pulse' ? 12000 : -8000)
  assert.equal(
    await mixWave(
      file,
      frames,
      rate,
      [effect, { ...effect, kind: 'stings', id: 'click', file: 'click', atMs: 1050 }],
      load,
      check,
    ),
    true,
  )
  assert.equal(at(999), 0)
  assert.ok(at(1000) > 30000 && at(1000) < 32767)
  assert.equal(at(1020), 6000)
  assert.equal(at(1051), -4000)
  assert.equal(at(1151), 0)
  assert.ok(data.subarray(0, 44).every((i) => i === 7))
  const before = Buffer.from(data)
  assert.equal(await mixWave(file, frames, rate, [], load, check), false)
  assert.deepEqual(data, before)
})

test('loops run across pauses and crossfade on scene changes at the target rate', async () => {
  for (const rate of [24000, 44100, 48000]) {
    const { file, frames, at } = memoryVoice(rate, 5)
    const load = (id) => new Int16Array(1099).fill(id === 'a' ? 8000 : 4000)
    const scene = { kind: 'beds', id: 'a', file: 'a', atMs: 0, endMs: 2000, gain: 0.5 }
    await mixWave(
      file,
      frames,
      rate,
      [scene, { ...scene, file: 'b', id: 'b', atMs: 2000, endMs: 5000 }],
      load,
      check,
    )
    assert.equal(at(0), 0)
    assert.equal(at(1300), 4000)
    assert.equal(at(2000), 4000)
    assert.equal(at(2200), 3000)
    assert.equal(at(2400), 2000)
    assert.equal(at(4300), 2000)
    assert.ok(at(4999) < 30)
  }
})

test('long background loops overlap their own head and tail', async () => {
  const rate = 24000
  const { file, frames, at } = memoryVoice(rate, 8)
  const pcm = new Int16Array(rate * 4).fill(8000)
  pcm.fill(4000, 0, rate * 1.3)
  await mixWave(
    file,
    frames,
    rate,
    [{ kind: 'music', id: 'test', file: 'test', atMs: 0, endMs: 8000, gain: 0.5 }],
    () => pcm,
    check,
  )
  assert.equal(at(2600), 4000)
  assert.equal(at(3400), 3000)
  assert.equal(at(4000), 2000)
  assert.equal(at(5500), 4000)
})

const wave = (value) =>
  Buffer.from(encodeWave({ sampleRate: 24000, channels: [new Float32Array(4800).fill(value)] }))

if (process.env.TINGMO_TEST_FFMPEG === '1') {
  test('mixed WAV, MP3, AAC, M4B and series ZIP keep narration, subtitles and originals intact', async (t) => {
    const root = await mkdtemp(join(tmpdir(), 'tingmo-mix-'))
    const bytes = await encodeMp3(wave(0.25))
    const asset = join(root, createHash('sha256').update(bytes).digest('hex') + '.mp3')
    await writeFile(asset, bytes, { flag: 'wx' })
    t.after(async () => {
      await unlink(asset)
      await rmdir(root)
    })
    const original = wave(0.1)
    const before = Buffer.from(original)
    const books = [
      { id: 7, series: '合辑', title: '甲', volume: 1 },
      { id: 8, series: '合辑', title: '乙', volume: 2 },
    ]
    const cues = [
      { id: 1, role: '旁白', text: '一', current: 'x', pause: 0.1 },
      { id: 2, role: '旁白', text: '二', current: 'y', pause: 0 },
    ]
    const request = async (method, p) => {
      if (method === 'library') return { books }
      if (method === 'readyChapters') return { chapters: [1] }
      assert.equal(method, 'open')
      assert.equal(p.readOnly, true)
      return {
        book: books.find((b) => b.id === p.book),
        chapters: [{ number: 1, title: '段落' }],
        cues,
      }
    }
    const visited = []
    let mode = 'ok'
    const exp = createExporter({
      dialog: { showOpenDialog: async () => ({ filePaths: [root] }) },
      window: () => null,
      recordings: { read: () => original, stored: () => assert.fail('no MP3 passthrough on mix') },
      request,
      soundState: state,
      soundMix: (book, chapter, lines, options) => {
        assert.equal(exp.status().phase, 'mix')
        assert.equal(chapter, 1)
        assert.equal(options.scene, '')
        assert.equal(options.effects, true)
        assert.equal(options.pureVoice, false)
        assert.deepEqual(
          lines.map((x) => [x.durationMs, x.pauseMs]),
          [
            [200, 100],
            [200, 0],
          ],
        )
        visited.push(book)
        if (mode === 'cancel') exp.cancel()
        if (mode === 'no-match') return []
        return [{ ...assets[0], file: asset, atMs: 300, endMs: 500, gain: 0.5 }]
      },
    })
    const basic = {
      book: 7,
      first: 1,
      last: 1,
      pace: 'raw',
      subtitles: true,
      mix: select('effects'),
    }
    async function run(opts) {
      const result = await exp.run({ ...basic, ...opts })
      assert.equal(result.mixed, mode === 'ok')
      const folder = join(root, result.folder)
      const names = await readdir(folder)
      try {
        const wav = names.find((n) => n.endsWith('.wav'))
        if (wav) {
          const bytes = await readFile(join(folder, wav))
          const rate = bytes.readUInt32LE(24)
          assert.equal(bytes.length, 44 + rate)
          assert.equal(bytes.readInt16LE(44), original.readInt16LE(44))
          assert.equal(bytes.readInt16LE(44 + Math.round(rate * 0.25) * 2), 0)
          const sample = bytes.readInt16LE(44 + Math.round(rate * 0.41) * 2)
          if (mode === 'ok') assert.ok(sample > 5000)
          else assert.equal(sample, original.readInt16LE(44))
          const captions = names.find((n) => n.endsWith('.srt'))
          assert.match(
            await readFile(join(folder, captions), 'utf8'),
            /00:00:00,300 --> 00:00:00,500/,
          )
        }
        if (opts.bundle) {
          assert.equal(result.written, 2)
          assert.equal(names.length, 1)
          assert.match(names[0], /\.zip$/)
          assert.deepEqual(visited.slice(-2), [7, 8])
        }
      } finally {
        for (const name of names) await unlink(join(folder, name))
        await rmdir(folder)
      }
    }
    for (const sampleRate of [24000, 44100, 48000]) await run({ sampleRate })
    for (const format of ['mp3', 'aac', 'm4b']) await run({ format })
    await run({ bundle: 'series' })
    mode = 'no-match'
    await run({})
    mode = 'cancel'
    assert.equal((await exp.run(basic)).canceled, true)
    assert.deepEqual(original, before)
    assert.deepEqual(await readFile(asset), bytes)
    mode = 'bad'
    await writeFile(asset, Buffer.alloc(500))
    await assert.rejects(exp.run(basic), /校验失败/)
    assert.equal(exp.busy, false)
    assert.equal((await readdir(root)).length, 1)
  })
}
