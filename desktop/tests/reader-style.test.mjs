import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdir, mkdtemp, writeFile, readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'
import {
  activeProfile,
  appearanceMode,
  sharedAppearance,
  applyStyle,
  defaultProfile,
  checkProfile,
  encodeThemes,
  decodeThemes,
  mergeThemes,
} from '../ui/reader-theme.mjs'
import { progressLabels, pageCSS } from '../ui/reader-layout.mjs'
import { createReaderFiles } from '../shell/reader-files.cjs'
import {
  adjacentVolumes,
  readingIndex,
  progressPoint,
  progressOffset,
  summary,
} from '../ui/reader-navigation.mjs'

test('跨卷只选最近的可见分卷，反向跳过隐藏卷和其他系列', () => {
  const book = { id: 2, volume: 5, series: '海岸' }
  const all = [
    book,
    { id: 1, volume: 1, series: '海岸' },
    { id: 3, volume: 4, series: '海岸', hidden: true },
    { id: 4, volume: 9, series: '海岸' },
    { id: 5, volume: 6, series: '海岸' },
    { id: 6, volume: 4, series: '山川' },
  ]
  assert.deepEqual(adjacentVolumes(book, all), { '-1': all[1], 1: all[4] })
  assert.deepEqual(adjacentVolumes({ ...book, series: '' }, all), {})
})
test('全书百分比按字数映射，跳到开头、末尾和代理对边界', () => {
  const index = readingIndex(
    [8, 8, 8, 8].map((chars, i) => ({ number: i + 1, chars })),
    4,
  )
  assert.deepEqual(index.target(100), { chapter: 4, point: 8 })
  assert.deepEqual(index.target(0), { chapter: 1, point: 0 })
  assert.deepEqual(index.target(37.5), { chapter: 2, point: 4 })
  assert.equal(progressOffset('🌊海岸', progressPoint('🌊海岸', 1)), 0)
  assert.equal(progressOffset('🌊海岸', 1), 2)
  const grouped = summary([
    { number: 1, extraReason: '扉页' },
    { number: 2 },
    { number: 3, extraReason: '扉页' },
  ])
  assert.equal(grouped.get('扉页').length, 2)
})

test('安卓同版主题 JSON 完整字段、UTF-8 BOM 和浅深模式往返无损', () => {
  const sample = defaultProfile(2)
  const dark = defaultProfile(6)
  Object.assign(dark.display, {
    letter: -5,
    font: 4,
    marginbottom: 64,
    linebottom: true,
    top2: 7,
    turn: 4,
    size: 44,
    line: 32,
  })
  const text = encodeThemes([sample, dark])
  assert.equal(JSON.parse(text).format, 'tingmo-reader/1')
  assert.deepEqual(decodeThemes('\ufeff' + text), [sample, dark])
  assert.ok(pageCSS(dark, 400).includes('color-scheme:dark'))
  assert.match(pageCSS(dark, 400), /TingMoLocal/)
})
test('拒绝未知字段、URL、非法颜色、额外资源、超限、同名和非法排版值', () => {
  const theme = defaultProfile()
  for (const invalid of [
    { ...theme, url: 'https://example.invalid' },
    { ...theme, paper: 'url(foo)' },
    { ...theme, paper: theme.ink },
    { ...theme, name: '../路径' },
    { ...theme, display: { ...theme.display, size: 45 } },
    { ...theme, display: { ...theme.display, showtop: 1 } },
    { ...theme, display: { ...theme.display, custom: '<style>' } },
  ])
    assert.throws(() => checkProfile(invalid))
  assert.throws(() => encodeThemes([theme, theme]), /重复/)
  assert.throws(() => decodeThemes('字'.repeat(70000)), /192/)
  assert.throws(() => decodeThemes('{"format":"tingmo-reader/1","themes":[],"urls":[]}'))
  assert.throws(() => encodeThemes(Array(41).fill(theme)), /40/)
})
test('合并主题避免覆盖同名配置并跳过完全一致的副本', () => {
  const first = defaultProfile()
  const second = { ...defaultProfile(2), name: first.name }
  const merged = mergeThemes([first], [second])
  assert.equal(merged[1].name, first.name + ' (2)')
  assert.deepEqual(mergeThemes(merged, [first]), merged)
})
test('分日夜排版独立，切回自动模式选正确纸张且快捷字号可覆盖', () => {
  const day = defaultProfile(3),
    night = defaultProfile(6)
  day.display.size = 17
  night.display.size = 28
  const prefs = applyStyle({}, day, {
    day: 3,
    night: 6,
    shared: false,
    mode: 'auto',
    speaker: 'roles',
    slots: { 6: night },
  })
  assert.equal(activeProfile(prefs, false).display.size, 17)
  assert.equal(activeProfile(prefs, true).display.size, 28)
  assert.equal(activeProfile({ ...prefs, size: 33 }, true).display.size, 33)
  assert.equal(activeProfile({ ...prefs, readerMode: 'day' }, true).paper, day.paper)
  assert.equal(activeProfile({ ...prefs, paper: 'night' }, false).paper, '#172338')
})
test('共享昼夜选择保留两套自定义纸张及旧版用户阅读模式，切到跟随系统后使用实际亮暗', () => {
  const day = defaultProfile(2),
    night = defaultProfile(5)
  day.paper = '#E2F4FF'
  night.ink = '#DEFFEE'
  const prefs = applyStyle({}, day, {
    day: 2,
    night: 5,
    mode: 'day',
    shared: false,
    speaker: 'roles',
    slots: { 5: night },
  })
  assert.equal(prefs.theme, 'light')
  assert.equal(appearanceMode(prefs), 'day')
  assert.equal(appearanceMode({ ...prefs, readerMode: 'night' }), 'night')
  Object.assign(prefs, sharedAppearance('night'))
  assert.equal(prefs.theme, 'dark')
  assert.equal(activeProfile(prefs, true).ink, night.ink)
  Object.assign(prefs, sharedAppearance('auto'))
  assert.equal(prefs.theme, 'system')
  assert.equal(activeProfile(prefs, false).paper, day.paper)
  assert.equal(activeProfile(prefs, true).ink, night.ink)
})
test('进度按章节与原文长度计算，不计入标签或视觉间距', () => {
  const section = {
    book: { title: '天光' },
    chapter: 2,
    chapters: [{ title: '初见' }, { title: '潮起' }],
    body: '🌊灯塔',
  }
  const index = readingIndex(
    [
      { number: 1, chars: 7 },
      { number: 2, chars: 3 },
    ],
    2,
  )
  assert.deepEqual(progressLabels(section, 2, '3 / 8', '09:12', '78%', index), [
    '',
    '天光',
    '潮起',
    '09:12',
    '78%',
    '3 / 8',
    '80.0%',
    '3 字',
  ])
})
test('主题文件仅通过显式选择读写，拒绝覆盖、非字体与资源目录穿越', async () => {
  const base = fileURLToPath(new URL('../build/ui-test/', import.meta.url))
  await mkdir(base, { recursive: true })
  const directory = await mkdtemp(join(base, 'themes-'))
  let path = join(directory, 'themes.json')
  const dialog = {
    showOpenDialog: async () => ({ filePaths: path ? [path] : [], canceled: !path }),
    showSaveDialog: async () => ({ filePath: path, canceled: !path }),
  }
  const call = createReaderFiles({
    directory,
    window: () => null,
    dialog,
    request: async (method) => {
      assert.equal(method, 'prepareImage')
      return { image: '/9j/AA==' }
    },
  })
  const themes = [defaultProfile()]
  await call({ action: 'saveThemes', themes })
  assert.deepEqual(await call({ action: 'readThemes' }), themes)
  await assert.rejects(call({ action: 'saveThemes', themes }), /已存在/)
  assert.deepEqual(decodeThemes(await readFile(path, 'utf8')), themes)
  await assert.rejects(call({ action: 'load', id: '../themes', kind: 'paper' }), /无效/)
  path = join(directory, 'font.ttf')
  await writeFile(path, 'not a font', { flag: 'wx' })
  await assert.rejects(call({ action: 'choose', kind: 'font' }), /字体/)
  path = join(directory, 'paper.jpg')
  await writeFile(path, 'mock input', { flag: 'wx' })
  const paper = await call({ action: 'choose', kind: 'paper' })
  assert.equal(paper.id.length, 64)
  assert.deepEqual(await call({ action: 'load', kind: 'paper', id: paper.id }), paper)
  path = null
  assert.equal(await call({ action: 'readThemes' }), null)
})
