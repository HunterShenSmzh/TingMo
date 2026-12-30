import { test } from 'node:test'
import assert from 'node:assert/strict'
import { serviceText } from '../ui/services-prosody.mjs'
import { estimateRoutes } from '../ui/services-routes.mjs'
import { speechRequest, pcm16, decodeReply } from '../shell/services-audio.cjs'
import { mp3Frames } from '../shell/services-mp3.cjs'
import { withPauses } from '../shell/services-pauses.cjs'
import { waveInfo } from '../shell/recordings.cjs'
import { serviceFixture } from './services-fixture.mjs'

const line = {
  voice: '在线 · 示例',
  text: '“重庆”下雨了。',
  readings: [
    { word: '重', pinyin: 'zhong4' },
    { word: '重庆', pinyin: 'chong2 qing4' },
  ],
  pauses: [{ offset: 4, ms: 600 }],
  pauseMs: 400,
  mood: '低语',
  language: 'Chinese',
}
test('MOSS and Fish convert authored pronunciation, tone and pauses before cost estimation', () => {
  for (const [protocol, expected] of [
    ['moss', 'chong2 qing4 [pause 0.6s]下雨了。'],
    [
      'fish',
      '[whispering]<|phoneme_start|>chong2<|phoneme_end|><|phoneme_start|>qing4<|phoneme_end|>[long-break]下雨了。[break]',
    ],
  ]) {
    const p = { protocol, voices: ['示例'], price: 1 }
    const req = speechRequest(p, line)
    assert.equal(req.body.input ?? req.body.text, expected)
    const estimate = estimateRoutes({ routes: [{ ...p, id: '', voices: [line.voice] }] }, [line])
    assert.equal(estimate.cost, req.units / 10000)
    assert.equal(req.units, protocol === 'fish' ? Buffer.byteLength(expected) : expected.length)
  }
  assert.equal(
    serviceText('fish', { ...line, language: 'English' }).text,
    '[whispering]重庆[long-break]下雨了。[break]',
  )
  assert.equal(
    serviceText('fish', { text: '[break]<note>你好[pause 8.8s]' }).text,
    '［break］＜note＞你好',
  )
  assert.equal(serviceText('moss', { text: 'A [pause 7.2s] B' }).text, 'A B')
  assert.equal(
    serviceText('fish', { text: '绿', readings: [{ word: '绿', pinyin: 'lü' }] }).text,
    '<|phoneme_start|>lv5<|phoneme_end|>',
  )
  assert.throws(() => serviceText('hub', { ...line, pauses: [{ offset: 1, ms: 99999 }] }), /停顿/)
})

test('Hub locates the nearest quiet interval, preserves every original sample, and leaves sentence gaps to the timeline', async (t) => {
  const raw = Buffer.alloc(48000)
  for (let i = 0; i < 24000; i++)
    raw.writeInt16LE(i >= 7200 && i < 9600 ? 0 : 1000 + (i % 80), 2 * i)
  const wav = pcm16(raw, 24000)
  const expected = Buffer.concat([raw.subarray(0, 16800), Buffer.alloc(9600), raw.subarray(16800)])
  assert.ok(
    withPauses(wav, 4, [[2, 200]])
      .subarray(44)
      .equals(expected),
  )
  assert.throws(() => withPauses(pcm16(Buffer.alloc(960), 24000), 4, [[2, 200]]), /过短/)
  const model = 'breeze-tts'
  const job = { id: 'job1', modelId: model, instanceId: 'engine1', status: 'DONE' }
  const { api, requests } = await serviceFixture(t, ({ path }) => {
    if (path === '/api/instances')
      return Response.json([{ id: 'engine1', modelId: model, status: 'READY' }])
    if (path === '/api/tasks' || path === '/api/tasks/job1') return Response.json(job)
    return new Response(wav)
  })
  const { revision } = await api.call({
    op: 'save',
    kind: 'speech',
    revision: 0,
    config: {
      protocol: 'hub',
      url: 'http://127.0.0.1:8500',
      auth: 'Bearer',
      model,
      price: 0,
      voices: ['示例'],
    },
  })
  const audio = await api.render({
    ...line,
    serviceRevision: revision,
    text: '“重庆”早安',
    pauses: [
      { offset: 4, ms: 200 },
      { offset: 4, ms: 200 },
    ],
  })
  assert.ok(audio.subarray(44).equals(expected))
  assert.equal(requests[1].body.request.text, '重庆早安')
  assert.ok(requests[1].body.request.options.instruction.includes('chong2 qing4'))
  assert.equal(waveInfo(audio).frames, 28800)
})

test('MP3 adapters validate complete frames, strip metadata and accept only bounded decoder output', async () => {
  const frame = Buffer.alloc(417)
  frame.set([255, 251, 144, 192])
  const tagged = Buffer.concat([
    Buffer.from([73, 68, 51, 4, 0, 0, 0, 0, 0, 5]),
    Buffer.from('label'),
    frame,
    frame,
    frame,
    Buffer.from('TAG'),
    Buffer.alloc(125),
  ])
  const clean = Buffer.concat([frame, frame, frame])
  const decoded = async (audio, limit) => {
    assert.ok(audio.equals(clean))
    assert.ok(limit > 1000 && limit < 8000)
    return Buffer.alloc(1000)
  }
  const json = Buffer.from(
    JSON.stringify({ data: [{ audio: 'data:audio/mpeg;base64,' + tagged.toString('base64') }] }),
  )
  for (const [profile, bytes] of [
    [{ protocol: 'custom', response: 'data.0.audio' }, json],
    [{ protocol: 'openai' }, tagged],
  ]) {
    const wav = await decodeReply({ ...profile, format: 'mp3' }, { bytes }, null, decoded)
    assert.deepEqual(waveInfo(wav), { sampleRate: 24000, frames: 500 })
  }
  for (const bad of [
    Buffer.from('#EXTM3U\nplaylist'),
    tagged.subarray(0, 400),
    clean.subarray(0, -1),
    Buffer.concat([frame, Buffer.alloc(417), frame]),
  ])
    assert.throws(() => mp3Frames(bad), /MP3/)
  await assert.rejects(
    decodeReply({ protocol: 'custom', format: 'mp3' }, { bytes: clean }, null, async () =>
      Buffer.alloc(8000),
    ),
    /MP3/,
  )
})
