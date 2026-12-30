import assert from 'node:assert/strict'
import test from 'node:test'
import { serviceFixture } from './services-fixture.mjs'
import { convertFish, fishRates, fishRateEditor } from '../ui/services-fish-rates.mjs'
import { estimateRoutes } from '../ui/services-routes.mjs'

const defaults = { exchange: 7.1, usd: {} }
test('Fish local rates convert per million UTF-8 bytes into per ten thousand and keep design per call', () => {
  for (const id of ['s3-pro-free', 's2.1-pro-free'])
    assert.equal(convertFish(id, defaults).price, 0)
  for (const id of ['s3-pro', 's2-pro', 's2.1-pro'])
    assert.deepEqual(convertFish(id, defaults), { price: 1.065, designPrice: 0.071 })
  assert.equal(convertFish('drama-3', defaults).price, 3.55)
  const custom = { exchange: 7.2, usd: { 's3-pro': 18, 'voice-design-1': 0.05, 'drama-3': 0 } }
  assert.deepEqual(convertFish('s3-pro', custom), { price: 1.296, designPrice: 0.36 })
  assert.equal(convertFish('drama-3', custom).price, 0)
  assert.deepEqual(fishRates({ ...custom, key: 'ignored' }), custom)
  assert.throws(() => convertFish('unknown', custom))
  for (const exchange of [0, -1, NaN, Infinity, '7', 1000001])
    assert.throws(() => fishRates({ exchange, usd: {} }))
  for (const usd of [
    [],
    null,
    { 's3-pro': NaN },
    { unexpected: 2 },
    { 's3-pro': -1 },
    { 'drama-3': 1000001 },
  ])
    assert.throws(() => fishRates({ exchange: 7, usd }))
})

test('the rate editor only replaces the requested field and restores manual prices on model switch', () => {
  const nodes = new Map()
  const field = (key) => {
    if (!nodes.has(key))
      nodes.set(key, {
        dispatchEvent: () => {},
        get valueAsNumber() {
          return parseFloat(this.value)
        },
      })
    return nodes.get(key)
  }
  const editor = fishRateEditor(field, field, () => {})
  field('price').value = '5.55'
  field('fishDesignPrice').value = '0.5'
  editor.use({ model: 'drama-3' })
  assert.equal(field('.fish-use-price').disabled, true)
  field('fishExchange').value = '7.2'
  field('fishUsd').value = '21'
  field('fishDesignUsd').value = '0.02'
  field('fishExchange').oninput()
  assert.equal(field('.fish-use-price').disabled, false)
  assert.equal(field('price').value, '5.55')
  field('.fish-use-design').onclick()
  assert.equal(field('fishDesignPrice').value, 0.144)
  assert.equal(field('price').value, '5.55')
  editor.switch('s3-pro-free')
  assert.equal(field('price').value, '0')
  editor.switch('drama-3')
  assert.equal(field('price').value, '5.55')
  field('fishUsd').value = '21'
  field('fishExchange').value = '7.2'
  field('fishDesignUsd').value = '0.02'
  field('.fish-use-price').onclick()
  assert.equal(field('price').value, 1.512)
  assert.equal(editor.quote().designPrice, 0.144)
  assert.equal(editor.fields().fishRates.usd['drama-3'], 21)
})

test('saved per-model exchange data does not override a manually confirmed price on estimate or reload', async (t) => {
  const { api, open, requests } = await serviceFixture(t, () => {
    throw Error()
  })
  const config = {
    protocol: 'fish',
    url: 'https://api.fish.audio/v1/tts',
    model: 'drama-3',
    auth: 'Bearer',
    voices: ['a'.repeat(32)],
    price: 1.2,
    fishRates: { exchange: 7.2, usd: { 's3-pro': 17, 'drama-3': 50 } },
  }
  const save = (config) =>
    api.call({ op: 'save', kind: 'speech', config, key: 'mock-only', revision: 0 })
  await assert.rejects(save({ ...config, fishRates: { exchange: 0, usd: {} } }), /汇率/)
  await assert.rejects(
    save({ ...config, fishRates: { exchange: 7, usd: { bogus: 3 } } }),
    /美元单价/,
  )
  await save(config)
  const state = await open().call({ op: 'state' })
  assert.deepEqual(state.speech.fishRates, config.fishRates)
  const estimate = estimateRoutes(state, [{ voice: state.routes[0].voices[0], text: '样句。' }])
  assert.equal(estimate.cost, 0.00108)
  assert.equal(requests.length, 0)
})
