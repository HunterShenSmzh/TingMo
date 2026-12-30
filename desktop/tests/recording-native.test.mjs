import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtemp, rmdir, unlink } from 'node:fs/promises'
import { join } from 'node:path'
import { setTimeout as wait } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import { serviceFixture } from './services-fixture.mjs'
import { fishSilent, serviceText } from '../ui/services-prosody.mjs'
import { estimateRoutes } from '../ui/services-routes.mjs'
import { silentClip, exportGap } from '../ui/audio-level.mjs'
import { gapDelay } from '../ui/player-timeline.mjs'
import { Recordings, waveInfo } from '../shell/recordings.cjs'
import { pcm16, speechRequest } from '../shell/services-audio.cjs'
import { matchTakes } from '../shell/recording-route.cjs'
import {
  encodeMp3,
  decodeMp3,
  encodedFrames,
  packServiceMp3,
  validateStoredMp3,
} from '../shell/recording-codec.cjs'

const fish = {
  url: 'https://api.fish.audio/v1/tts',
  auth: 'Bearer',
  protocol: 'fish',
  model: 's3-pro',
  voices: ['a'.repeat(32)],
  price: 1,
}
const moss = {
  url: 'https://api.moss.cn/v1/audio/speech',
  auth: 'Bearer',
  protocol: 'moss',
  model: 'moss-tts-2.0-pro-preview',
  voices: ['mock'],
  streaming: false,
  price: 1,
}

const tagged = (frames) =>
  Buffer.concat([
    Buffer.from([73, 68, 51, 4, 0, 0, 0, 0, 0, 7]),
    Buffer.from('private'),
    frames,
    Buffer.from('TAGsecret'),
    Buffer.alloc(119),
  ])
const frame = Buffer.alloc(288)
frame.set([0xff, 0xf3, 0xa4, 0xc0])
const sample = Buffer.concat([frame, frame, frame])

// Binary contract with AndroidMp3.kt. The count refers to MPEG samples on
// the input clock before decoding, not the 24 kHz desktop playback buffer.
function mobileTagged(audio, samples) {
  const header = Buffer.alloc(42)
  header.write('ID3')
  header[3] = 3
  header[9] = 32
  header.write('TXXX', 10)
  header.writeUInt32BE(22, 14)
  header.write('\0TingMoMobile\0' + String(samples).padStart(8, '0'), 20)
  return Buffer.concat([header, audio])
}

test('迁入的单句 MP3 按原始时钟检查，截断、残留标签或错报长度均在解码前被拒绝', async () => {
  const packed = mobileTagged(sample, 1728)
  const info = validateStoredMp3(packed)
  assert.equal(info.mobile, true)
  assert.equal(info.rate, 24000)
  assert.equal(info.samples, 1728)
  assert.deepEqual(encodedFrames(packed).audio, sample)
  for (const broken of [
    mobileTagged(sample, 1729),
    mobileTagged(tagged(sample), 1728),
    packed.subarray(0, -1),
    packed.subarray(0, -288),
    Buffer.concat([packed, frame]),
  ])
    await assert.rejects(decodeMp3(broken), /MP3/)
})

test(
  '真实 FFmpeg 回听迁入的不同采样率，独立于本机压缩格式的编解码延迟',
  { skip: process.env.TINGMO_TEST_FFMPEG !== '1' },
  async () => {
    for (const rate of [16000, 24000, 44100, 48000]) {
      const data = Buffer.alloc(rate)
      for (let i = 0; i < data.length / 2; i++)
        data.writeInt16LE(Math.round(500 * Math.sin(i * 0.21)), i * 2)
      const old = await encodeMp3(pcm16(data, rate))
      const { audio, decoded } = encodedFrames(old)
      const mobile = mobileTagged(audio, decoded)
      const result = waveInfo(await decodeMp3(mobile))
      assert.equal(result.sampleRate, 24000)
      assert(Math.abs(result.frames - (decoded * 24000) / rate) <= 1)
      assert.deepEqual(waveInfo(await decodeMp3(old)), { sampleRate: rate, frames: rate / 2 })
    }
  },
)

// On Windows an unlinked recording can remain open briefly after readback.
async function dropEmpty(dir) {
  for (let i = 0; ; i++) {
    try {
      await rmdir(dir)
      return
    } catch (e) {
      if (i >= 5 || !['ENOTEMPTY', 'EBUSY'].includes(e.code)) throw e
      await wait(50 * (i + 1))
    }
  }
}

async function fixture(t, config, reply) {
  const { api, requests } = await serviceFixture(t, reply)
  const state = await api.call({
    op: 'save',
    kind: 'speech',
    config,
    revision: 0,
    key: 'offline-fixture',
  })
  const root = await mkdtemp(
    join(fileURLToPath(new URL('../build/', import.meta.url)), 'tingmo-native-'),
  )
  const files = new Set(),
    cues = new Map(),
    routes = new Map()
  const db = async (op, p) => {
    const current = cues.get(p.id) ?? { current: null, previous: null }
    if (op === 'recording') return current
    assert.equal(op, 'setRecording')
    assert.equal(p.expected, current.current)
    if (!p.restore) routes.set(p.version, p.editAudio ? current.route : p.route)
    const result = { current: p.version, previous: current.current, route: routes.get(p.version) }
    cues.set(p.id, result)
    return result
  }
  const records = new Recordings(root, db, api)
  const persist = records.persist.bind(records)
  records.persist = async (bytes, format) => {
    const version = await persist(bytes, format)
    files.add(records.file(version, format))
    return version
  }
  t.after(async () => {
    for (const file of files) await unlink(file)
    if (files.size) await dropEmpty(records.directory)
    await dropEmpty(root)
  })
  const cue = (text, id = 1, patch = {}) => ({
    book: 7,
    chapter: 1,
    id,
    speech: {
      book: 7,
      chapter: 1,
      cueId: id,
      role: '旁白',
      voice: state.routes[0].voices[0],
      text,
      routeScope: state.routes[0].scope,
      serviceRevision: state.revision,
      ...patch,
    },
  })
  const usage = async () => (await api.call({ op: 'usage', book: 7 })).totals
  return { api, requests, records, state, cue, usage, reopen: () => new Recordings(root, db, api) }
}

test('Fish 保留纯标点与表情为 80 ms 静音，假名、增补汉字、数字仍是正文', async (t) => {
  const { api, requests, records, state, cue, usage } = await fixture(
    t,
    { ...fish, merge: true },
    () => assert.fail('不应联网'),
  )
  for (const text of ['あ', 'ア', '々', '𠀀', 'Ａ', '５', '١'])
    assert.equal(fishSilent(text), false)
  const quiet = ['……', '！？', '「」', '。、', '😀', '—', 'Ⅼ']
  let shared
  for (const [i, text] of quiet.entries()) {
    const line = cue(text, i + 1, { mood: '低语', pauseMs: 800 })
    assert.equal(fishSilent(text), true)
    assert.equal(serviceText('fish', line.speech).silent, true)
    const quote = estimateRoutes(state, [line.speech])
    assert.equal(quote.characters, 0)
    assert.equal(quote.cost, 0)
    assert.deepEqual(quote.hosts, [])
    const result = await records.run({ ...line, mp3: true }, 'play')
    assert.equal(result.durationMs, 80)
    assert.equal(silentClip(result.current), true)
    shared ??= result.current
    assert.equal(result.current, shared)
    assert.equal(
      result.bytes.subarray(44).some((v) => v !== 0),
      false,
    )
    assert.equal((await records.stored(result.current)).format, 'wav')
  }
  const prefiltered = await records.run(
    cue('', 12, { voice: '', fishSilent: true, silent: true }),
    'play',
  )
  assert.equal(prefiltered.current, shared)
  const old = await records.run(cue('', 13, { voice: '', silent: true }), 'play')
  assert.equal(old.durationMs, 150)
  assert.equal(silentClip(old.current), true)
  const group = [cue('完整句', 1).speech, cue('……', 2).speech].map((line) => ({
    ...line,
    batchId: 'g',
    pauseMs: 300,
  }))
  assert.equal(await api.renderGroup(group), null)
  assert.equal(requests.length, 0)
  assert.equal((await usage()).calls, 0)
  const a = { pause: 0.3, text: '短句。' },
    b = { current: shared, pause: 0.3 }
  for (const mode of ['script', 'natural', 'raw']) {
    assert.equal(exportGap(a, b, 0, 0, mode), 0)
    assert.equal(exportGap(b, a, 0, 0, mode), 0)
    assert.equal(gapDelay(a, b, { gapMode: mode, gapMs: 325 }, 0, 0, 0), 0)
  }
})

test('Fish 引用音 MP3 的 MessagePack 不混入 PCM 采样率或本地音色标签', () => {
  const ref = { text: '参考语句。', audio: pcm16(Buffer.alloc(96000), 24000).toString('base64') }
  const profile = { ...fish, fishInline: true, voices: ['内部名称'] }
  for (const format of ['mp3', 'pcm']) {
    const req = speechRequest(
      { ...profile, format },
      { text: '春。', voice: '在线 · 内部名称' },
      ref,
    )
    assert.equal(req.headers.Accept, format === 'mp3' ? 'audio/mpeg' : 'audio/pcm')
    assert.equal(req.headers['Content-Type'], 'application/msgpack')
    assert.equal(req.body[0], format === 'mp3' ? 0x83 : 0x84)
    assert(req.body.includes(format))
    assert.equal(req.body.includes('sample_rate'), format === 'pcm')
    assert(!req.body.includes('内部名称'))
  }
})

for (const config of [fish, moss]) {
  test(config.protocol + ' 单句保留已校验原帧，剥离标签，预估和实际计量一致', async (t) => {
    const { api, requests, records, state, cue, usage } = await fixture(
      t,
      config,
      () => new Response(tagged(sample)),
    )
    let decodes = 0,
      compressions = 0
    api.mp3Decoder = async (audio) => {
      decodes++
      assert.deepEqual(audio, sample)
      return Buffer.alloc(3456)
    }
    records.compress = async () => {
      compressions++
      throw Error('不应二次转码')
    }
    const isFish = config.protocol === 'fish'
    const item = cue('重庆。', 1, {
      mood: '低语',
      readings: [{ word: '重庆', pinyin: 'chong2 qing4' }],
      pauseMs: 700,
      ...(isFish ? { renderedPauseMs: 700, streaming: true } : {}),
    })
    const quote = estimateRoutes(state, [item.speech])
    const result = await records.run({ ...item, mp3: isFish }, 'play')
    assert.equal(result.fallback, false)
    assert.equal(result.durationMs, 72)
    assert.equal(requests.length, 1)
    assert.equal(decodes, 1)
    assert.equal(compressions, 0)
    const { body, headers } = requests[0]
    if (isFish) {
      assert.equal(headers.Accept, 'audio/mpeg')
      assert.equal(body.format, 'mp3')
      assert(!('sample_rate' in body))
      assert.match(body.text, /\[whispering\].*chong2.*qing4.*\[long-break\]$/)
      assert.equal(result.route.renderedPauseMs, 700)
      const row = { pause: 0.7, route: result.route, current: result.current }
      assert.equal(gapDelay(row, {}, { gapMode: 'script', gapMs: 0 }, 0, 0, 0), 0)
      assert.equal(exportGap(row, {}, 0, 0, 'script'), 0)
      assert.equal(exportGap({ ...row, pause: 0.8 }, {}, 0, 0, 'script'), 800)
      const input = result.route.input
      assert.deepEqual(
        matchTakes([
          { input, speech: item.speech },
          { input, speech: { ...item.speech, renderedPauseMs: 800 } },
        ]),
        [true, false],
      )
    } else {
      assert.equal(body.response_format, 'mp3')
      assert.equal(body.stream, false)
      assert(!result.route.renderedPauseMs)
    }
    const cost = await usage()
    assert.equal(cost.calls, 1)
    assert.equal(cost.units, isFish ? Buffer.byteLength(body.text) : Array.from(body.input).length)
    assert.equal(cost.characters, quote.characters)
    assert.equal(cost.spend, quote.cost)
    const stored = await records.stored(result.current)
    assert.equal(stored.format, 'mp3')
    assert(!stored.bytes.includes('private') && !stored.bytes.includes('secret'))
    assert.deepEqual(validateStoredMp3(stored.bytes).audio, sample)
    assert.deepEqual(encodedFrames(stored.bytes).audio, sample)
    assert.throws(() => validateStoredMp3(stored.bytes.subarray(0, -1)), /MP3/)
    assert.throws(() => packServiceMp3(tagged(sample), 1728), /MP3/)
  })

  test(
    config.protocol + ' 未安装 FFmpeg，付费前切到原有 PCM 或 SSE，重复试听只读缓存',
    async (t) => {
      const raw = Buffer.alloc(4800)
      const { api, records, cue, requests, usage } = await fixture(t, config, () => {
        if (config === fish) return new Response(raw, { headers: { 'content-type': 'audio/pcm' } })
        return new Response(
          [
            {
              type: 'speech.created',
              sample_rate: 24000,
              bit_depth: 16,
              format: 'pcm',
              channels: 1,
            },
            { type: 'speech.audio.delta', audio: raw.toString('base64') },
            { type: 'speech.audio.done', usage: { input_characters: 3 } },
          ]
            .map((r) => 'data: ' + JSON.stringify(r) + '\n')
            .join(''),
        )
      })
      const input = cue('春风。')
      const path = process.env.PATH
      try {
        process.env.PATH = ''
        const first = await records.run(input, 'play')
        const next = await records.run(input, 'play')
        assert.deepEqual(first.bytes, next.bytes)
        assert.equal(first.durationMs, 100)
        assert.equal((await records.stored(first.current)).format, 'wav')
        assert.equal((await usage()).calls, 1)
        assert.equal(requests.length, 1)
        const { body } = requests[0]
        if (config === fish) assert.equal(body.format, 'pcm')
        else {
          assert.equal(body.stream_format, 'sse')
          assert.equal(body.response_format, 'pcm')
          assert.equal((await api.call({ op: 'state' })).speech.streaming, false)
        }
      } finally {
        if (path === undefined) delete process.env.PATH
        else process.env.PATH = path
      }
    },
  )
}

test('损坏的 MP3 不会激活或自动重发，保留已有版本和计费预留', async (t) => {
  const { api, records, cue, requests, usage } = await fixture(
    t,
    fish,
    () => new Response(sample.subarray(0, -1)),
  )
  api.mp3Decoder = async () => assert.fail('不应解码截断的数据')
  const original = await records.run(cue('……'), 'play')
  await assert.rejects(records.run(cue('再见。'), 'retake'), /MP3/)
  assert.equal((await records.run(cue('再见。'), 'read')).current, original.current)
  assert.equal(requests.length, 1)
  assert.equal((await usage()).calls, 1)
})

test(
  '真实 FFmpeg 验证原生帧存储、重启读回、剪辑、回退和二次试听',
  { skip: process.env.TINGMO_TEST_FFMPEG !== '1' },
  async (t) => {
    const pcm = Buffer.alloc(48000)
    for (let i = 0; i < 24000; i++) pcm.writeInt16LE(Math.round(2000 * Math.sin(i * 0.1)), i * 2)
    const frames = encodedFrames(await encodeMp3(pcm16(pcm, 24000))).audio
    const { records, reopen, cue, requests } = await fixture(
      t,
      fish,
      () => new Response(tagged(frames)),
    )
    const input = cue('春光。', 1, { pauseMs: 600, renderedPauseMs: 600 })
    const first = await records.run({ ...input, mp3Deferred: true }, 'play')
    const stored = await records.stored(first.current)
    assert.equal(stored.format, 'mp3')
    assert.deepEqual(encodedFrames(stored.bytes).audio, frames)
    assert.deepEqual(await decodeMp3(stored.bytes), first.bytes)
    assert.equal(waveInfo(first.bytes).sampleRate, 24000)
    const edited = await records.run(
      { ...input, version: first.current, bytes: pcm16(pcm.subarray(0, 12000), 24000) },
      'apply',
    )
    assert.equal((await records.stored(edited.current)).format, 'wav')
    const restored = await reopen().run(input, 'restore')
    assert.equal(restored.current, first.current)
    assert.equal(restored.route.renderedPauseMs, 600)
    assert.deepEqual(restored.bytes, first.bytes)
    assert.deepEqual((await reopen().run(input, 'play')).bytes, first.bytes)
    assert.equal(requests.length, 1)
  },
)
