import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { writeFile, readFile, unlink } from 'node:fs/promises'
import { join } from 'node:path'
import { encodeWave } from '../ui/pcm.mjs'

// Called only in the workflow test's fresh library. No live service calls.
export async function verifyServicePanel(app, page, folder, fixture) {
  const modal = page.locator('.service-dialog[open]')
  const click = (selector) => modal.locator(selector).click()
  const save = async () => {
    await click('.service-primary')
    await modal.waitFor({ state: 'detached' })
  }
  const open = async (kind) => {
    await page.locator('[data-service=' + kind + ']').click()
    await modal.waitFor()
  }
  const status = () =>
    page.evaluate(async () => {
      const state = await window.tingmo.call('services', { op: 'state' })
      return {
        secure: state.secure,
        mp3Available: state.mp3Available,
        limit: state.limit,
        calls: state.usage.calls,
        hasKey: !!state.chat?.hasKey,
        linked: !!state.chat?.linked,
        disabled: !!state.chat?.disabled,
        cleanSpeech: !state.speech && !state.profiles.some((p) => p.kind === 'speech'),
        noSecret: !('secret' in (state.chat || {})) && !('path' in (state.chat || {})),
      }
    })
  let step = 'preparing the settings page'
  try {
    const before = await status()
    step = 'updating the daily budget'
    await open('budget')
    await modal.locator('input').fill('7.25')
    await save()
    assert.ok((await status()).limit === 7.25)
    await open('budget')
    await modal.locator('input').fill(String(before.limit))
    await save()

    step = 'reviewing casting policy and costs without enabling automatic design'
    await page.locator('.service-policy-open').click()
    await modal.locator('[name=mode]').selectOption('design')
    await modal.locator('[name=limit]').fill('3')
    await modal.locator('.service-meter b').waitFor()
    assert.ok((await modal.locator('.service-meter b').textContent()).includes('设计费'))
    await page.keyboard.press('Escape')
    await modal.waitFor({ state: 'detached' })

    step = 'previewing a custom template locally'
    await open('speech')
    if (before.cleanSpeech) {
      assert.equal(await modal.locator('[name=protocol]').inputValue(), 'moss')
      await modal.locator('[name=protocol]').selectOption('fish')
      await click('.service-undo')
      assert.equal(await modal.locator('[name=protocol]').inputValue(), 'moss')
      assert.equal(await modal.locator('.service-undo').isVisible(), false)
    }
    await modal.locator('[name=protocol]').selectOption('custom')
    await modal.locator('[name=timeoutSeconds]').selectOption('1800')
    await modal.locator('[name=autoCast]').check()
    assert.ok(await modal.locator('[name=describe]').isVisible())
    await modal.locator('[name=autoCast]').uncheck()
    await modal.locator('[name=metering]').selectOption('AUDIO')
    await modal.locator('[name=reserveSeconds]').fill('10')
    assert.ok((await modal.locator('.service-price').textContent()).includes('每分钟'))
    await modal.locator('[name=metering]').selectOption('CALL')
    assert.ok(await modal.locator('[name=reserveSeconds]').isDisabled())
    assert.ok((await modal.locator('.service-price').textContent()).includes('每次请求'))
    await modal.locator('[name=metering]').selectOption('TEXT')
    await modal.locator('[name=url]').evaluate((el) => {
      el.value = 'https://example.invalid/speech'
    })
    await modal.locator('[name=model]').fill('test-model')
    await click('.service-preview')
    await modal.locator('pre:visible').waitFor()
    assert.ok(
      await modal
        .locator('.service-template pre')
        .evaluate((el) => JSON.parse(el.textContent).speed === 1),
    )
    await click('.service-rich')
    await click('.service-preview')
    await modal.locator('pre:visible').waitFor()
    assert.ok(
      await modal
        .locator('.service-template pre')
        .evaluate((el) => Array.isArray(JSON.parse(el.textContent).readings)),
    )
    if (before.cleanSpeech) {
      step = 'archiving, repricing and switching a local speech profile'
      await modal.locator('[name=price]').fill('0')
      await save()
      await page.locator('.service-profiles-open').click()
      await modal.locator('[name=title]').fill('本机样例')
      const confirm = async (selector) => {
        await click(selector)
        await page.locator('.confirm .agree').click()
        await modal.locator('[role=status]:not(:empty)').waitFor()
      }
      await confirm('.profile-save')
      await modal.locator('[name=profiles] option').waitFor({ state: 'attached' })
      await modal.locator('[name=price]').fill('2')
      await click('.profile-rates')
      await confirm('.service-primary')
      await page.waitForFunction(
        async () => (await window.tingmo.call('services', { op: 'state' })).speech.price === 0,
      )
      step = 'exporting and reviewing a credential-free service draft'
      const transfer = join(folder, 'service-settings-' + randomUUID() + '.json')
      try {
        await app.evaluate(({ dialog }, file) => {
          const previous = dialog.showSaveDialog
          dialog.showSaveDialog = async () => {
            dialog.showSaveDialog = previous
            return { canceled: false, filePath: file }
          }
        }, transfer)
        await click('.profile-transfer summary')
        await click('.profile-export-saved')
        await page.locator('.confirm .agree').click()
        await modal.locator('[role=status]').filter({ hasText: '导出完成' }).waitFor()
        const doc = JSON.parse(await readFile(transfer, 'utf8'))
        assert.ok(doc.kind === 'speech' && doc.config.protocol === 'custom')
        assert.equal(doc.config.timeoutSeconds, 1800)
        assert.ok(
          ['url', 'model', 'voices', 'secret', 'prompt', 'template', 'references'].every(
            (k) => !(k in doc.config),
          ),
        )
        await app.evaluate(({ dialog }, file) => {
          const previous = dialog.showOpenDialog
          dialog.showOpenDialog = async () => {
            dialog.showOpenDialog = previous
            return { canceled: false, filePaths: [file] }
          }
        }, transfer)
        await click('.profile-import')
        await page.locator('.confirm .agree').click()
        await modal.locator('.service-transfer-note').waitFor()
        for (const name of ['url', 'model', 'template', 'credential'])
          assert.ok((await modal.locator('[name=' + name + ']').inputValue()) === '')
        assert.equal(await modal.locator('[name=price]').inputValue(), '0')
        assert.equal(await modal.locator('[name=timeoutSeconds]').inputValue(), '1800')
        await page.keyboard.press('Escape')
        await modal.waitFor({ state: 'detached' })
      } finally {
        await unlink(transfer).catch((e) => {
          if (e.code !== 'ENOENT') throw e
        })
      }
      await page.locator('.service-profiles-open').click()
      await modal.locator('[name=profiles] option').waitFor({ state: 'attached' })
      await confirm('.service-remove')
      await modal.locator('[name=profiles] option').waitFor({ state: 'detached' })
      await click('.profile-close')
      await modal.waitFor({ state: 'detached' })
      step = 'canceling a sample before any generation'
      await page.locator('.service-samples-open').click()
      await click('.sample-generate')
      await page.locator('.confirm .decline').click()
      if (before.secure) {
        step = 'reusing a local sample without generating or uploading audio'
        const samples = page.locator('.service-samples[open]')
        const shelf = page.locator('.service-shelf[open]')
        await samples.locator('.sample-shelf-open').click()
        const input = shelf.locator('[name=file]')
        await input.setInputFiles({
          name: 'local.wav',
          mimeType: 'audio/wav',
          buffer: Buffer.from(
            encodeWave({
              sampleRate: 24000,
              channels: [Float32Array.from({ length: 60000 }, (_, i) => 0.1 * Math.sin(i * 0.098))],
            }),
          ),
        })
        await shelf.locator('.shelf-add audio').waitFor()
        await shelf.locator('[name=name]').fill('虚构的本机声音')
        await shelf.locator('[name=transcript]').fill('一段模拟样句。')
        await shelf.locator('.shelf-import').click()
        await page.locator('.confirm .agree').click()
        await shelf.locator('.shelf-preview').click()
        await shelf.locator('.shelf-picker audio').waitFor()
        assert.ok((await shelf.locator('.shelf-words').textContent()).includes('模拟样句'))
        await shelf.locator('.service-primary').click()
        await samples.locator('.sample-player').waitFor()
        await samples.locator('.sample-shelf-open').click()
        await shelf.locator('.shelf-delete').click()
        await page.locator('.confirm .agree').click()
        await shelf.locator('.shelf-picker').waitFor({ state: 'hidden' })
        await shelf.locator('.shelf-cancel').click()
        await shelf.waitFor({ state: 'detached' })
      }
      await click('.sample-done')
      await modal.waitFor({ state: 'detached' })
      await open('speech')
      await click('.service-remove')
      await page.locator('.confirm .agree').click()
      await modal.waitFor({ state: 'detached' })
    } else {
      await page.keyboard.press('Escape')
      await modal.waitFor({ state: 'detached' })
    }
    step = 'inspecting local usage without contacting providers'
    await page.locator('.service-history-open').click()
    await modal.locator('.usage-days button').first().waitFor()
    assert.equal(await modal.locator('.usage-days button').count(), 7)
    await click('.service-primary')
    await modal.waitFor({ state: 'detached' })

    step = 'browsing the local Hub catalogue and verifying that no job can start offline'
    await open('speech')
    await modal.locator('[name=protocol]').selectOption('hub')
    assert.equal(await modal.locator('[name=hubModel] option').count(), 15)
    await modal.locator('[name=hubModel]').selectOption('index_tts2_5')
    await modal.locator('[name=autoCast]').check()
    await modal.locator('[name=hubDirectory]').waitFor()
    await click('.hub-parameters summary')
    assert.ok(
      (await modal.locator('.hub-parameters small').textContent()).includes('emotion_vector'),
    )
    await page.keyboard.press('Escape')
    await modal.waitFor({ state: 'detached' })
    await page.locator('.service-hub-open').click()
    await modal.locator('.service-primary:disabled').waitFor()
    assert.equal(await modal.locator('[name=tool] option').count(), 6)
    await modal.locator('.hub-groups button').filter({ hasText: '分离' }).click()
    await modal.locator('[name=source]').setInputFiles(fixture)
    await modal.locator('.hub-file audio:visible').waitFor()
    await click('.hub-file:visible button')
    await modal.locator('.hub-file audio:visible').waitFor({ state: 'hidden' })
    await modal.locator('.hub-groups button').filter({ hasText: 'Vevo' }).click()
    assert.equal(await modal.locator('[name=route] option').count(), 11)
    await modal.locator('.service-primary:disabled').waitFor()
    await page.keyboard.press('Escape')
    await modal.waitFor({ state: 'detached' })

    step = 'reviewing local MOSS registration and removing the sample'
    await open('speech')
    await modal.locator('[name=protocol]').selectOption('moss')
    await modal.locator('.service-moss-sync:visible').waitFor()
    assert.equal(await modal.locator('[name=voices]').isVisible(), false)
    assert.equal(await modal.locator('.service-catalogue').isVisible(), false)
    assert.equal(await modal.locator('.service-primary').textContent(), '保存并同步音色')
    assert.equal(await modal.locator('[name=useVoice]').isChecked(), true)
    await click('.service-primary')
    await modal.locator('[role=status]:has-text("自动同步全部音色")').waitFor()
    assert.equal(await modal.locator('[name=merge]').isChecked(), true)
    assert.equal(
      await modal.locator('[name=streaming]').inputValue(),
      before.mp3Available ? 'mp3' : 'sse',
    )
    assert.equal(await modal.locator('[name=concurrency]').inputValue(), '2')
    assert.equal(await modal.locator('[name=streaming]').isVisible(), false)
    await click('.service-advanced summary')
    assert.equal(await modal.locator('[name=timeoutSeconds]').inputValue(), '0')
    await modal.locator('[name=timeoutSeconds]').selectOption('3600')
    await modal.locator('[name=streaming]').selectOption('mp3')
    await modal.locator('[name=concurrency]').selectOption('4')
    await click('.service-moss-body summary')
    await click('.moss-default')
    await click('.moss-body-preview')
    await modal.locator('.service-moss-body pre:visible').waitFor()
    assert.ok(
      await modal
        .locator('.service-moss-body pre')
        .evaluate((el) => JSON.parse(el.textContent).response_format === 'mp3'),
    )
    await click('.service-moss-body summary')
    await click('.service-moss-open')
    const moss = page.locator('.service-moss[open]')
    await moss.locator('[data-mode=design]').click()
    await moss.locator('.moss-create:disabled').waitFor()
    await moss.locator('[data-mode=register]').click()
    await moss.locator('input[type=file]').setInputFiles(fixture)
    await moss.locator('.moss-local audio').waitFor()
    await moss.locator('.moss-remove').click()
    await moss.locator('.moss-local').waitFor({ state: 'hidden' })
    await moss.locator('.moss-back').click()
    await moss.waitFor({ state: 'detached' })
    await page.keyboard.press('Escape')
    await modal.waitFor({ state: 'detached' })

    step = 'checking local Fish voice design and reference selection'
    await open('speech')
    await modal.locator('[name=protocol]').selectOption('fish')
    assert.equal(await modal.locator('[name=autoCast]').isChecked(), true)
    await modal.locator('[name=merge]').waitFor()
    await modal.locator('[name=fishMode]').selectOption('ref')
    await modal.locator('[name=merge]').waitFor({ state: 'hidden' })
    await modal.locator('[name=fishMode]').selectOption('id')
    await modal.locator('[name=merge]').waitFor()
    await modal.locator('[name=autoCast]').check()
    await modal.locator('[name=autoDesign]').check()
    await modal.locator('.service-fish-auto').waitFor()
    await modal.locator('[name=designRank]').selectOption('2')
    await modal.locator('[name=fishDesignPrice]').fill('0.25')
    await modal.locator('[name=registerPrice]').fill('0.5')
    await modal.locator('[name=autoCast]').uncheck()
    await modal.locator('.service-fish-auto').waitFor({ state: 'hidden' })
    await click('[data-fish=design]')
    const fish = page.locator('.service-fish[open]')
    await fish.locator('.fish-generate:disabled').waitFor()
    await fish.locator('.fish-back').click()
    await fish.waitFor({ state: 'detached' })
    await click('[data-fish=clone]')
    await fish.locator('input[type=file]').setInputFiles(fixture)
    await fish.locator('.fish-clips audio').waitFor()
    await fish.locator('.fish-clips button').click()
    assert.equal(await fish.locator('audio').count(), 0)
    await fish.locator('.fish-back').click()
    await fish.waitFor({ state: 'detached' })
    await page.keyboard.press('Escape')
    await modal.waitFor({ state: 'detached' })

    if (before.secure) {
      if (before.cleanSpeech && !before.hasKey) {
        step = 'saving an isolated MiMo voice without a service request'
        await open('speech')
        await modal.locator('[name=protocol]').selectOption('mimo')
        await modal.locator('[name=price]').fill('1')
        await modal.locator('[name=credential]').fill(randomUUID())
        await save()
        step = 'sharing the voice credential with MiMo text after confirmation'
        await open('chat')
        assert.equal(await modal.locator('[name=protocol]').inputValue(), 'deepseek')
        await modal.locator('[name=protocol]').selectOption('mimo-chat')
        await modal.locator('[name=price]').fill('1')
        await modal.locator('[name=outputPrice]').fill('3')
        await click('.service-mimo-share summary')
        await modal.locator('.service-mimo-share select').selectOption('speech')
        assert.ok(await modal.locator('[name=credential]').isDisabled())
        assert.equal(await modal.locator('[name=credential]').inputValue(), '')
        await click('.service-primary')
        await page.locator('.confirm .agree').click()
        await modal.waitFor({ state: 'detached' })
        const shared = await status()
        assert.ok(shared.hasKey && !shared.linked && shared.noSecret)
        step = 'removing isolated MiMo settings'
        for (const kind of ['speech', 'chat']) {
          await open(kind)
          await click('.service-remove')
          await page.locator('.confirm .agree').click()
          await modal.waitFor({ state: 'detached' })
        }
        console.log('PASS MiMo credential sharing with no request')
      }
      step = 'linking a generated key fixture'
      const file = join(folder, 'service-' + randomUUID() + '.json')
      const skey = randomUUID()
      await writeFile(file, JSON.stringify({ skey_list: [{ name: 'DeepSeek', skey }] }), {
        flag: 'wx',
      })
      try {
        await app.evaluate(({ dialog }, file) => {
          const previous = dialog.showOpenDialog
          dialog.showOpenDialog = async () => {
            dialog.showOpenDialog = previous
            return { canceled: false, filePaths: [file] }
          }
        }, file)
        await open('chat')
        await modal.locator('[name=protocol]').selectOption('deepseek')
        await click('.service-advanced summary')
        await modal.locator('[name=timeoutSeconds]').selectOption('300')
        assert.equal(await modal.locator('[name=timePrices]').isChecked(), true)
        assert.equal(await modal.locator('[name=offPrice]').inputValue(), '1')
        assert.equal(await modal.locator('[name=offCachedPrice]').inputValue(), '0.02')
        await modal.locator('[name=timePrices]').uncheck()
        await modal.locator('[name=offPrice]').waitFor({ state: 'hidden' })
        await modal.locator('[name=price]').fill('1')
        await modal.locator('[name=outputPrice]').fill('3')
        step = 'choosing the generated key file'
        await click('.service-file button')
        await modal.locator('[name=credential]:disabled').waitFor()
        step = 'saving the linked service'
        await save()
        const linked = await status()
        assert.ok(linked.hasKey && linked.linked && linked.noSecret)
        step = 'detaching the key fixture'
        await open('chat')
        assert.equal(await modal.locator('[name=timeoutSeconds]').inputValue(), '300')
        await modal.locator('[name=clear]').check()
        await save()
        const cleared = await status()
        assert.ok(!cleared.linked && !cleared.hasKey && cleared.disabled)
        await open('chat')
        await click('.service-remove')
        await page.locator('.confirm .agree').click()
        await modal.waitFor({ state: 'detached' })
      } finally {
        await unlink(file)
      }
    }
    assert.ok((await status()).calls === before.calls)
    console.log(
      'PASS service settings, local preview and daily cap' +
        (before.secure ? ', encrypted file link and unlink' : ' (no OS key storage)'),
    )
  } catch {
    // The outer workflow captures a screenshot. Close forms before reporting
    // failure so neither credentials nor full endpoints appear in diagnostics.
    await page
      .evaluate(() => {
        for (const d of document.querySelectorAll('dialog[open]')) d.close()
      })
      .catch(() => {})
    throw new Error('Service workflow failed while ' + step)
  }
}
