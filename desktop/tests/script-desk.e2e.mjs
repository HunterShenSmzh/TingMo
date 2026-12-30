import assert from 'node:assert/strict'
export async function verifyScriptDesk(_app, page) {
  const call = (method, params = {}) =>
    page.evaluate(([m, p]) => window.tingmo.call(m, p), [method, params])
  const click = (selector) => page.locator(selector).click()
  const wait = (selector) => page.waitForSelector(selector, { state: 'visible' })
  const close = (selector) => page.waitForSelector(selector, { state: 'detached' })
  await click('[data-screen=shelf]')
  await wait('[data-page=shelf][data-busy=false]')
  await click('.moreImport')
  await page.fill('[name=title]', '归船校样')
  await page.fill('[name=text]', '第一章 归来\n归帆迎着风。\n第二章 日升\n渡口听见一声汽笛。')
  await page.uncheck('.tmPanel [name=direct]')
  await click('.tmPanel .submit')
  await wait('[data-page=read][data-busy=false]')
  await click('.nextChapter')
  await page.waitForFunction(() =>
    document.querySelector('.chapterhead h2').textContent.includes('日升'),
  )
  await click('[data-screen=studio]')
  await wait('[data-page=studio][data-busy=false]')
  const entry = (await call('library')).books.find((b) => b.title === '归船校样')
  const inspect = () => call('open', { book: entry.id, chapter: 2, mode: 'peek', compact: true })
  await click('.cast')
  await click('.createActor')
  const actor = page.locator('.tmPanel:has(.actorBook)')
  await actor.locator('[name=role]').fill('摆渡人')
  await actor.locator('[name=aliases]').fill('老叶、叶伯')
  await actor.locator('[name=manner]').fill('说话简短')
  await actor.locator('.submit').click()
  await close('.actorBook')
  await click('.lexicon summary')
  await page.fill('[name=dictionary]', '渡口=渡头')
  await click('.tmPanel .submit')
  await close('.tmPanel')
  const actors = await call('workState', { name: 'casting' })
  assert.ok(actors.profiles.some((a) => a.book === entry.id && a.aliases.includes('老叶')))
  await click('.scriptDesk')
  await page.fill('.proofQuery', '汽笛')
  await wait('.proofLine:has-text("汽笛")')
  await click('.proofLine:has-text("汽笛")')
  const draft = page.locator('.tmPanel:has(.proofSource)')
  await draft.locator('[name=role]').fill('老叶')
  assert.match(await draft.locator('.proofRender').textContent(), /渡头/)
  await draft.locator('[name=speech]').fill('汽笛响了。')
  await draft.locator('.cueDirection summary').click()
  await draft.locator('[name=lineLanguage]').selectOption('Chinese')
  await draft.locator('[name=lineRate]').selectOption('95')
  await draft.locator('.directText').evaluate((el) => el.setSelectionRange(0, 2))
  await draft.locator('.directPinyin').fill('qi4 di2')
  await draft.locator('.directWord').click()
  await draft.locator('.directGap').click()
  await draft.locator('[name=checked]').check()
  const available = (await call('voices')).length > 0
  if (available) await draft.locator('[name=retake]').check()
  await draft.locator('.submit').click()
  await close('.proofSource')
  const after = (await inspect()).cues[0]
  assert.equal(after.role, '老叶')
  assert.equal(after.speech, '汽笛响了。')
  assert.equal(after.delivery.lineRate, 95)
  assert.deepEqual(after.delivery.readings, [{ word: '汽笛', pinyin: 'qi4 di2' }])
  assert.deepEqual(after.delivery.pauses, [{ offset: 2, ms: 300 }])
  assert.equal(after.checked, true)
  if (available) {
    assert.ok(after.current)
    assert.equal(after.route.direct, false)
    await click('.proofLine')
    await draft.locator('[name=speech]').fill('又一声汽笛。')
    await draft.locator('[name=retake]').check()
    await draft.locator('.submit').click()
    await close('.proofSource')
    assert.equal((await inspect()).cues[0].previous, after.current)
    await click('.proofLine')
    await click('.playPrev')
    await wait('.tmPanel audio')
    await click('.swapPrev')
    await click('.confirm .agree')
    await close('.proofSource')
    assert.equal((await inspect()).cues[0].speech, '汽笛响了。')
    assert.deepEqual((await inspect()).cues[0].delivery, after.delivery)
    await click('.proofLine')
    await draft.locator('[name=speech]').fill('汽笛远了。')
    await draft.locator('.submit').click()
    await close('.proofSource')
    const changed = (await inspect()).cues[0]
    assert.equal(changed.pendingVersion, after.current)
    assert.equal(changed.current, null)
    assert.equal(changed.delivery.pauses, undefined)
  }
  await click('.proofing header .dismiss')
  await close('.tmPanel')
  if (available) {
    const before = (await inspect()).cues[0]
    assert.ok(before.route?.input)
    await page.selectOption('.voice', before.route.voice)
    await page.waitForFunction(
      async (id) =>
        (await window.tingmo.call('workState', { name: 'casting' })).bindings.some(
          (b) => b.book === id && b.voice,
        ),
      entry.id,
    )
    await click('.retakeMany')
    await wait('.takeUpdated')
    await page.fill('.takeChapter', '1')
    assert.equal(await page.locator('.takeRows article').count(), 0)
    await page.fill('.takeChapter', '2')
    await click('.takeChanged')
    assert.equal(await page.locator('.takeRows input:checked').count(), 1)
    await click('.retakePanel .submit')
    await click('.tmPanel:has(.takeQuote) .cancelPanel')
    await close('.takeQuote')
    assert.equal((await inspect()).cues[0].pendingVersion, before.pendingVersion)
    await click('.retakePanel .submit')
    await click('.tmPanel:has(.takeQuote) .submit')
    await wait('.takeRows article:not(.takeUpdated)')
    const saved = (await inspect()).cues[0]
    assert.equal(saved.previous, before.pendingVersion)
    assert.ok(saved.current)
    assert.notEqual(saved.route.input, before.route.input)
    await click('.retakePanel header .dismiss')
    await close('.retakePanel')
    console.log('PASS filtered retakes, cancellation, changed input and retained previous version')
  }
  await click('.rate')
  await click('.openContinuity')
  await page.check('.tmPanel [name=enabled]')
  await page.fill('.tmPanel [name=limit]', '1')
  await click('.tmPanel .submit')
  await click('.confirm .agree')
  await close('.tmPanel')
  const access = await call('workState', { name: 'continuous' })
  assert.ok(access.entries.some((e) => e.enabled && e.book === entry.id && e.limit === 1))
  const first = { book: entry.id, chapter: 1 }
  const readDraft = async () =>
    (await call('open', { ...first, mode: 'peek', compact: true })).cues[0]
  const original = await readDraft()
  const words = 'The sail returns.'
  await call('updateCues', {
    ...first,
    cues: [
      {
        id: original.id,
        expectedDraft: original,
        speech: words,
        delivery: {
          language: 'English',
          translation: { target: 'English', words, sourceLanguage: 'Chinese', use: 'auto' },
        },
      },
    ],
  })
  await click('.scriptDesk')
  await click('.proofLine:has-text("The sail returns.")')
  assert.match(await draft.locator('.draftLabel').textContent(), /旧译稿未核验/)
  await draft.locator('.savedTranslation summary').click()
  assert.equal(await draft.locator('.savedTranslation p').textContent(), words)
  await draft.locator('[name=speech]').fill('My own wording.')
  await draft.locator('.submit').click()
  await close('.proofSource')
  assert.equal((await readDraft()).delivery.translation.use, 'manual')
  await click('.proofLine:has-text("My own wording.")')
  await draft.locator('.draftSource').click()
  assert.equal(await draft.locator('[name=lineLanguage]').inputValue(), 'Chinese')
  assert.equal(await draft.locator('[name=speech]').inputValue(), '')
  await draft.locator('.draftAuto').click()
  assert.equal(await draft.locator('[name=speech]').inputValue(), words)
  await draft.locator('.submit').click()
  await close('.proofSource')
  const adopted = await readDraft()
  assert.equal(adopted.speech, words)
  assert.equal(adopted.delivery.translation.use, 'auto')
  assert.equal(adopted.text, original.text)
  await click('.proofing header .dismiss')
  await close('.tmPanel')
  console.log(
    'PASS retained draft, manual speech, switching back to original text and adopting draft again',
  )
  console.log(
    'PASS role aliases, live pronunciation, cross-chapter proofreading, draft retake, previous take and book consent',
  )
}
