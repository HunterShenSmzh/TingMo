'use strict'

const { createHash } = require('node:crypto')

// These pins, including the pre-license v2 and original unindexed archives,
// are shared with the mobile 1.7.0 SoundPacks, SoundCatalog and *Library files.
const pins = {
  bundles: [
    '0cd228a57541a36278fc2bf5bf7cf7d6b64c61851bc91582adf1740a47f2ba33',
    '28a2a5352bfc39b5b84ec4bb9ee0ca0457f56fe7b7ebd9e5d4360d2e76682eb4',
    '3c21baa74a662d832fd986e123fffddbb2118293f24173437d54ecbd137590d5',
  ],
  ambience: [
    '9c18990d0fc4f71e53b8832956aa4f7bc0c7b2bce559be3a06fd759a8b928a4f',
    '4d094b8d2df6b82b6e5f64161ff6f30d9db712b13c92ac16dc56230c8b849d5d',
  ],
  music: [
    '9b620b892c707b15feb9426b303b4610ebed510d2fc61897264e21b2b80aa7a0',
    '65864df410b170e9ef697963c566a9a56fe1b759ab21db5b289180e6191e0a74',
    '6131babe8143afb25d8f0f3ddd08bdd48d04fa71bb957b3860edc62558bc933f',
  ],
  effects: [
    '03623fab681c496390ff60a769af602eeaba54f73a2a8220cf9298dbc45f706e',
    '340c44bf2fcde2375e8b5fd1c205a374da65d4c6854985dbea75f63dca4fac7e',
    'b35fbf83b913fcfac58c22b93c8937fd23d275f19b91e4904318d13ef47f3927',
    '5a0399c196ecb1d4d19cef06818d53776aa9990d67a1bd5ae81b14784cc48a40',
    '18c67b9e9863c52165af2027d63a5a17155c78149b84822ff91bfa801ce75391',
    '6ee54a640fcd9a52bfe42d768edd75d993918854d52f6b48baec397101133c3b',
  ],
  original: {
    calm: '70379be6bbe6c6982d5d70fb4f1dfcca3d8b007504b7688e9cdefb5a11f38cd6',
    forest: 'ab602f20f30c182b0ec964660aaa80b1f8e35284b19938ba4cf3169851b9dbe8',
    night: 'd96c3a62de432b213e0adcaa74a17791976b1ae7767ae3bd9b2c49f40ff394b6',
    rain: '91ed49d982affe84d2fd6dd57e8320796ce365e72e584bca997ef49c43fa1604',
    sea: '207ac1e74db3bb1c34d42cf7297ff9d96e7de328c5fa64aaf186b242375b2a91',
    tender: '4e02b0162936a0b19ef564d611d1639616fc87d40476f2310ff1dba5931d2666',
    tense: '609d2110d60f24ac4c1910dc59d05ffd2efdd26b327cab893c929908e7a1e802',
    wind: 'ba257becff1e62f037a1c30683a5fc99272bb0dad534471c7a5b4e1ac2a0ae4f',
    window_rain: '2eec1ec5bb8160dc56a3824bd8d3a57ba11f016cde6da7f8e5df076a7fdd89f0',
  },
}
const packs = [
  { id: 'ambience', name: '环境音', version: 3, limit: 16 * 1024 ** 2 },
  { id: 'music', name: '背景音乐', version: 5, limit: 224 * 1024 ** 2 },
  { id: 'effects', name: '场景与动作', version: 6, limit: 256 * 1024 ** 2 },
]
const scenes = {
  rain: ['雨夜', '雨夜', '大雨', '雨幕', '细雨'],
  window_rain: ['雨打窗', '窗外雨声', '雨打窗', '雨落屋檐'],
  sea: ['海浪', '海浪', '拍岸', '潮水'],
  wind: ['风声', '风声', '狂风', '风吹过'],
  forest: ['林间', '林间', '树林', '森林'],
  night: ['夜虫', '夜虫', '虫鸣', '虫声'],
  env_thunder: ['远雷', '远处雷声隆隆', '远雷滚滚', '天边隐隐传来雷声'],
  env_falls: ['飞瀑', '瀑布轰鸣', '瀑布飞流直下', '瀑布的轰鸣声'],
  env_frogs: ['池塘蛙声', '蛙声一片', '蛙鸣阵阵', '蛙声此起彼伏'],
  env_leaves: ['树叶沙沙', '树叶沙沙作响', '树叶沙沙地响', '风吹树叶沙沙响'],
  env_hearth: ['壁炉炉火', '壁炉里噼啪作响', '壁炉里的火苗', '壁炉里燃着火'],
  env_clock: ['摆钟滴答', '摆钟滴答作响', '摆钟的滴答声', '摆钟滴答滴答'],
  env_rail: ['绿皮火车', '火车哐当哐当', '火车咣当咣当', '火车有节奏地摇晃'],
  env_fountain: ['喷泉水声', '喷泉哗哗作响', '喷泉的水声', '喷泉哗啦啦'],
}
const scores = {
  calm: ['静谧', '宁静、休憩', '25'],
  tense: ['悬念', '疑惑、危机', '25'],
  tender: ['温情', '重逢、和解', '25'],
}
const effectId = /^(?:wx|md|sf|nt|dx|sx|rx|ax|mx|nx|ux|lx|bd|em|fy|wd|q[cfbwhgvt])_[a-z0-9_]{1,48}$/
const sha256 = (data) => createHash('sha256').update(data).digest('hex')
function check(ok) {
  if (!ok) throw Error('资源包校验失败。')
}

function entry(pack, fields) {
  const [id, digest] = fields
  check(/^[0-9a-f]{64}$/.test(digest))
  const sound = {
    id,
    pack,
    kind: '',
    name: '',
    tags: [],
    seconds: 0,
    category: '',
    description: '',
    family: '',
  }
  if (pack === 'ambience') {
    check(fields.length === 2 && Object.hasOwn(scenes, id))
    const [name, ...tags] = scenes[id]
    Object.assign(sound, { kind: 'beds', name, tags, category: '环境音' })
  } else if (pack === 'music') {
    const [, , name, description, time, category = ''] = fields
    check(
      (fields.length === 5 || fields.length === 6) &&
        (Object.hasOwn(scores, id) || /^bg_[a-z0-9_]{1,48}$/.test(id)),
    )
    const seconds = Number(time)
    check(description && Number.isInteger(seconds) && seconds >= 5 && seconds <= 240)
    const tags = description.split(/[、，,]/).filter(Boolean)
    if (seconds >= 120) tags.push('长配')
    Object.assign(sound, { kind: 'music', name, description, seconds, category, tags })
  } else {
    const [, , type, name, phrases, category = '', time = '0', description = '', family = ''] =
      fields
    check(effectId.test(id) && [5, 7, 9].includes(fields.length))
    check(['shot', 'loop', 'sting'].includes(type) && (!family || type === 'shot'))
    const kind = { shot: 'shots', loop: 'beds', sting: 'stings' }[type]
    const ms = Number(time)
    check(Number.isInteger(ms) && ms >= (fields.length === 5 ? 0 : 1) && ms <= 120000)
    const tags = phrases || !family ? phrases.split('|') : []
    check(tags.every((tag) => tag.length >= 2 && tag.length <= 64))
    Object.assign(sound, { kind, name, description, seconds: ms / 1000, category, tags, family })
  }
  check(sound.name?.length && sound.name.length <= 32)
  return sound
}

function detect(first) {
  const pack = packs.find((pack) => first === pack.id + '.tsv')
  if (pack) return pack
  return packs.find(
    ({ id }) =>
      id !== 'effects' &&
      Object.keys(id === 'music' ? scores : scenes).some((key) => first === key + '.mp3'),
  )
}

// The exact signed-off table bytes travel with the desktop library. Re-pin
// them at each startup before treating any identifier as a playable asset.
function catalog(pack, table, allowed = pins) {
  const original = table === 'original'
  let digest = '',
    rows
  if (original) {
    check(pack !== 'effects')
    const legacy = pack === 'music' ? scores : scenes
    rows = Object.keys(legacy)
      .filter((id) => Object.hasOwn(allowed.original, id))
      .map((id) => [id, allowed.original[id], ...(scores[id] || [])])
  } else {
    check(typeof table === 'string' && Buffer.byteLength(table) <= 512 * 1024)
    digest = sha256(table)
    check(allowed[pack].includes(digest))
    rows = table
      .split(/\r?\n/)
      .filter(Boolean)
      .map((row) => row.split('\t'))
  }
  check(rows.length > 0 && rows.length <= { ambience: 14, music: 200, effects: 2400 }[pack])
  const assets = [],
    hashes = new Map()
  for (const fields of rows) {
    const asset = entry(pack, fields)
    check(!hashes.has(asset.id))
    assets.push(asset)
    hashes.set(asset.id, fields[1])
  }
  return { table, digest, assets, hashes }
}

function versionOf(installed, allowed = pins) {
  const { ambience, music, effects } = installed
  if (!ambience || !music || !effects || music.digest !== allowed.music[0]) return ''
  if (ambience.digest === allowed.ambience[0] && effects.digest === allowed.effects[0]) return 'v2'
  if (ambience.digest === allowed.ambience[1] && effects.digest === allowed.effects[1]) return 'v1'
  return ''
}

module.exports = { packs, pins, check, sha256, catalog, detect, versionOf }
