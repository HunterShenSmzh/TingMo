import assert from 'node:assert/strict'
import test from 'node:test'
import { nextJobs, processJobs } from '../ui/production-groups.mjs'
import { runGroup, trimBoundary } from '../shell/recording-group.cjs'
import { waveInfo } from '../shell/recordings.cjs'
import { encodeWave } from '../ui/pcm.mjs'

function fixture() {
  const cues = Array.from({ length: 9 }, (_, i) => ({
    id: i + 1,
    role: '旁白',
    mood: '自然',
    text: '天亮',
    start: i * 2,
    end: i * 2 + 2,
    pause: 0.3,
    speech: '',
  }))
  const make = (cue) => ({
    cue,
    policy: { merge: true, protocol: 'moss', concurrency: 2 },
    speech: {
      book: 5,
      cueId: cue.id,
      text: cue.text,
      role: cue.role,
      pauseMs: cue.pause * 1000,
      voice: '在线 · 样本',
    },
  })
  return { cues, make }
}
test('group planner respects paragraph gaps, route, timing edits, consent, and concurrency boundaries', () => {
  const { cues, make } = fixture()
  const { jobs, next } = nextJobs(cues, 0, make)
  assert.equal(next, 6)
  assert.deepEqual(
    jobs.map((group) => group.length),
    [3, 3],
  )
  assert.equal(jobs[0][0].continuous, true)
  cues[1].start++
  cues[2].pause = 0.8
  assert.equal(nextJobs(cues, 0, make).jobs[0][0].continuous, false)
  assert.deepEqual(
    nextJobs(cues, 0, make).jobs.map((g) => g.length),
    [2, 1],
  )
  cues[1].current = 'active'
  assert.equal(nextJobs(cues, 0, make).next, 1)
  cues[1].current = null
  cues[1].role = '船夫'
  assert.equal(nextJobs(cues, 0, make).jobs[0].length, 1)
  cues[1].role = '旁白'
  cues[1].text = '风'.repeat(158)
  assert.equal(nextJobs(cues, 0, make).jobs[0].length, 1)
})
test('parallel requests drain their successful sibling before reporting failure', async () => {
  const done = []
  await assert.rejects(
    processJobs([1, 2], async (i) => {
      if (i === 1) throw Error('已暂停')
      await new Promise((resolve) => setTimeout(resolve, 8))
      done.push(i)
    }),
    /暂停/,
  )
  assert.deepEqual(done, [2])
})
const wave = Buffer.from(
  encodeWave({
    sampleRate: 24000,
    channels: [Float32Array.from({ length: 24000 }, (_, i) => (i >= 2400 && i < 21600 ? 0.5 : 0))],
  }),
)
test('boundary trimming preserves outer silence and the full speech interval', () => {
  assert.deepEqual(waveInfo(trimBoundary(wave, true, false)), { sampleRate: 24000, frames: 21960 })
  assert.deepEqual(waveInfo(trimBoundary(wave, false, false)), { sampleRate: 24000, frames: 19920 })
  assert.equal(waveInfo(wave).frames, 24000)
})
test('a grouped render holds all cue locks and links every take in a single transaction', async () => {
  const { cues, make } = fixture()
  const items = cues
    .slice(0, 2)
    .map((c) => ({ id: c.id, speech: make(c).speech, expectedScript: c }))
  const params = { book: 5, chapter: 1, items, mp3: true }
  let submits = 0,
    writes = 0,
    commits = 0
  const rec = {
    jobs: new Map(),
    request: async (method, p) => {
      if (method === 'recording') return { current: null, script: cues[p.id - 1] }
      assert.equal(method, 'setRecordingGroup')
      assert.equal(p.items.length, 2)
      assert.equal(p.items[0].durationMs, 915)
      assert.equal(writes, 2)
      commits++
      return { items: p.items.map((v) => ({ current: v.version })) }
    },
    compress: async () => {
      throw Error('编码失败')
    },
    store: async () => String(++writes),
    narrator: {
      renderGroup: async () => {
        assert.equal(rec.jobs.size, 2)
        submits++
        return { waves: [wave, wave] }
      },
    },
  }
  const pending = runGroup(rec, params)
  assert.equal(await runGroup(rec, params), null)
  assert.equal((await pending).items[0].fallback, true)
  assert.deepEqual([submits, writes, commits, rec.jobs.size], [1, 2, 1, 0])
  rec.narrator.renderGroup = async () => {
    submits++
    throw Error('超时')
  }
  await assert.rejects(runGroup(rec, params), /超时/)
  assert.deepEqual([submits, writes, commits, rec.jobs.size], [2, 2, 1, 0])
  rec.narrator.renderGroup = async () => null
  assert.equal(await runGroup(rec, params), null)
})
