import assert from 'node:assert/strict'
import test from 'node:test'
import { SourceBrowser } from '../shell/sources.cjs'
import { readChapters } from '../shell/sources-progress.cjs'

test('章节可拆成多个数据块，只有完整一行提交后才能处理下一章', async () => {
  const seen = []
  const data = [
    '{"index":0,"body":"第',
    '一行\\n第二行"}\r\n{"index":1,"body":"后续"}\r\n{"result":{"bodies":[]}}\n',
  ]
  await readChapters(
    data,
    async (i, body) => {
      assert.equal(seen.length, i)
      await Promise.resolve()
      seen.push(body)
    },
    () => true,
  )
  assert.deepEqual(seen, ['第一行\n第二行', '后续'])
  await assert.rejects(
    readChapters(['{"index":1,"body":"截断'], assert.fail, () => true),
    /中断/,
  )
  await assert.rejects(
    readChapters(['{"index":1,"body":""}\n'], assert.fail, () => true),
    /有效正文/,
  )
  await assert.rejects(
    readChapters(['{"error":"此章缺失"}\n'], assert.fail, () => true),
    /此章缺失/,
  )
  await assert.rejects(
    readChapters(data, assert.fail, () => false),
    /停止/,
  )
})

function environment() {
  const requests = []
  const reader = new SourceBrowser({
    directory: 'build',
    request: async (method, p) => {
      assert.equal(method, 'sourceUpdate')
      assert.equal(p.action, 'network')
      assert.equal(p.entries.length, 1)
      requests.push(p)
      return { id: 8, changed: true }
    },
  })
  const chapters = [0, 1, 2].map((i) => ({
    url: 'https://books.example/read/' + i,
    title: '第' + (i + 1) + '章',
  }))
  reader.book = {
    id: 'one',
    host: 'books.example',
    url: 'https://books.example/story',
    track: true,
    chapters,
    saved: new Set(),
    title: '云海',
  }
  reader.rules = []
  const input = { action: 'subscribe', id: 'one', selected: [2, 1, 0], incremental: true }
  return { reader, requests, input }
}
test('导入第二章失败时第一章和来源已保存，原选择重试只写缺章', async () => {
  const { reader, requests, input } = environment()
  reader.run = async (params, commit) => {
    assert.deepEqual(params.selected, [0, 1, 2])
    await commit(0, '第一章正文。')
    assert.deepEqual(await reader.call({ action: 'progress', id: input.id }), {
      id: 'one',
      completed: 1,
      total: 3,
    })
    throw Error('第二章暂不可用')
  }
  const result = await reader.call(input)
  assert.equal(result.partial, true)
  assert.deepEqual(result.saved, [0])
  assert.equal(result.id, 8)
  assert.equal(requests[0].url, reader.book.url)
  assert.equal(requests[0].host, reader.book.host)
  assert.equal(requests[0].book, undefined)
  reader.run = async (params, commit) => {
    assert.deepEqual(params.selected, [1, 2])
    await commit(1, '第二章正文。')
    await commit(2, '第三章正文。')
  }
  const more = await reader.call(input)
  assert.deepEqual(more.saved, [1, 2])
  assert.equal(requests[1].book, 8)
  assert.equal(requests[2].book, 8)
  assert.deepEqual(await reader.call(input), { id: 8, changed: false })
  assert.equal(requests.length, 3)
  assert.equal(await reader.call({ action: 'progress', id: input.id }), null)
})
test('目录顺序不符或已取消时丢弃未保存的结果', async () => {
  const { reader, requests, input } = environment()
  reader.run = async (_, commit) => commit(2, '顺序不符')
  await assert.rejects(reader.call(input), /目录/)
  reader.run = async (_, commit) => {
    await reader.call({ action: 'cancel' })
    await commit(0, '取消后返回的正文')
  }
  await assert.rejects(reader.call(input), /目录/)
  assert.equal(requests.length, 0)
})
