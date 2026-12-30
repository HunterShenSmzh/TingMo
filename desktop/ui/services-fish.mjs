import { readRecording } from './services-reference.mjs'

const cap = 32 * 1024 * 1024

export function validateReferences(files) {
  if (
    !files.length ||
    files.length > 20 ||
    files.some((f) => !/\.(wav|mp3)$/i.test(f.name) || !f.size) ||
    files.reduce((n, f) => n + f.size, 0) > cap
  )
    throw new Error('请选择 1 到 20 段 WAV 或 MP3 录音，合计最多 32 MB。')
}

export { referenceWave } from './services-reference.mjs'

export function fishStudio({
  mode,
  dialog,
  ask,
  call,
  credentials,
  addVoice,
  yuan,
  refresh,
  available,
  budget,
  initialClip,
  rates,
}) {
  const clone = mode === 'clone'
  const { el, q, status, perform } = dialog(
    clone ? 'Fish Audio · 克隆音色' : 'Fish Audio · 设计音色',
  )
  const submission = crypto.randomUUID()
  const field = (name) => q('[name=' + name + ']')
  let design,
    clips = [],
    choice = 0,
    sent = false
  el.classList.add('service-fish')
  q('section').innerHTML = [
    '<small class="fish-budget"></small>',
    '<label>私有音色名称<input name="title" maxlength="80" placeholder="例如 暮色旁白"></label>',
    clone
      ? [
          '<small>请选择有权使用的同一人清晰独白。WAV 或 MP3，每段最多 30 秒，最多 20 段，合计最多 32 MB。</small>',
          '<input type="file" accept=".wav,.mp3" multiple hidden><button class="fish-pick">选择本机录音</button>',
          '<small>在本机转为单声道 WAV 供试听和上传，不会携带文件名与标签。移除仅取消选择。关闭后清空本次样音。</small>',
        ].join('')
      : [
          '<label>声音描述<textarea name="brief" rows="3" maxlength="2000">温暖沉静的成年旁白，普通话自然清晰，有轻微气声，句尾舒展。</textarea></label>',
          '<label>试听文本<textarea name="sample" rows="2" maxlength="150">雨停了，窗外的灯一盏接一盏亮了起来。</textarea></label>',
          '<small>将描述和试听文本发送到 Fish 生成最多两段样音。每次生成单独计费，本机回放免费。关闭后候选会清空。</small>',
          '<div class="service-pair"><label>生成费用（元／次）<input name="price" type="number" min="0" max="1000000" step="any" placeholder="按账号价格折算"></label><button class="fish-generate">生成候选音色</button></div>',
        ].join(''),
    '<div class="fish-clips"></div>',
    '<div class="fish-save" hidden>',
    clone
      ? '<label class="service-clear"><input type="checkbox" name="rights">我已获授权将这些录音上传至 Fish 并克隆该声音</label>'
      : '',
    '<label>保存私有音色费用（元／次）<input name="amount" type="number" min="0" max="1000000" step="any" placeholder="按账号价格折算"></label>',
    '<small>Fish 将接收名称和' +
      (clone ? '所选录音，自动转写并克隆声音' : '所选样音') +
      '，在当前账号保存私有音色，可能占用名额。</small></div>',
    '<small>各项费用按服务商报价折算成人民币，计入今日限额。免费填 0，将不计入限额。实际以服务商账单为准。</small>',
  ].join('')
  q('footer').innerHTML =
    '<button class="fish-back">返回设置</button><button class="service-primary" hidden></button>'
  const submit = q('.service-primary')
  if (!clone && Number.isFinite(rates?.designPrice)) field('price').value = rates.designPrice
  if (Number.isFinite(rates?.registerPrice)) field('amount').value = rates.registerPrice
  function showBudget() {
    q('.fish-budget').textContent = available
      ? budget()
      : '尚未配置 Fish 密钥。' +
        (clone ? '可在本机选择和试听录音。' : '') +
        '请返回设置填写密钥或关联密钥文件。'
  }
  showBudget()
  if (!available) {
    if (!clone) q('.fish-generate').disabled = true
    submit.disabled = true
  }
  q('.fish-back').onclick = () => el.close()
  // Do not let a pending creation be dismissed and submitted again.
  el.addEventListener('cancel', (e) => {
    if (el.hasAttribute('aria-busy')) e.preventDefault()
  })
  q('header button').onclick = () => {
    if (!el.hasAttribute('aria-busy')) el.close()
  }

  function amount(name) {
    const input = field(name)
    if (!input.checkValidity() || !Number.isFinite(input.valueAsNumber))
      throw new Error('请填写本次费用，免费填 0。')
    return input.valueAsNumber
  }
  function stop() {
    for (const player of el.querySelectorAll('audio')) player.pause()
  }
  function release() {
    stop()
    for (const player of el.querySelectorAll('audio')) URL.revokeObjectURL(player.src)
    q('.fish-clips').replaceChildren()
  }
  function discard() {
    if (design) call('fishDiscard', { design }).catch(() => {})
    design = undefined
  }
  function draw() {
    release()
    submit.hidden = q('.fish-save').hidden = !clips.length
    submit.textContent = clone ? '上传并克隆私有音色' : '保存所选私有音色'
    if (clone) {
      q('.fish-pick').textContent = clips.length ? '重新选择录音' : '选择本机录音'
      field('rights').checked = false
    }
    for (const [index, bytes] of clips.entries()) {
      const row = document.createElement('div')
      const label = document.createElement('label')
      const name = clone ? '录音 ' + (index + 1) : '候选 ' + (index ? 'B' : 'A')
      const player = document.createElement('audio')
      player.controls = true
      player.preload = 'metadata'
      player.src = URL.createObjectURL(new Blob([bytes], { type: 'audio/wav' }))
      player.setAttribute('aria-label', '本机试听' + name)
      const radio = document.createElement('input')
      if (!clone) {
        radio.type = 'radio'
        radio.name = 'candidate'
        radio.checked = choice === index
        radio.onchange = () => {
          choice = index
        }
        label.append(radio)
      }
      label.append(name)
      row.append(label, player)
      player.onplay = () => {
        for (const p of el.querySelectorAll('audio')) if (p !== player) p.pause()
        if (!clone && !sent) {
          choice = index
          radio.checked = true
        }
      }
      if (clone) {
        const remove = document.createElement('button')
        remove.textContent = '移除'
        remove.onclick = () => {
          clips.splice(index, 1)
          draw()
          status('')
        }
        row.append(remove)
      }
      q('.fish-clips').append(row)
    }
  }

  async function invoke(op, params) {
    try {
      return await call(op, { ...credentials(), ...params })
    } finally {
      await refresh().catch(() => {})
      showBudget()
    }
  }
  if (clone) {
    const file = q('input[type=file]')
    q('.fish-pick').onclick = () => file.click()
    file.onchange = perform(async () => {
      const files = Array.from(file.files)
      file.value = ''
      if (!files.length) return
      stop()
      validateReferences(files)
      const decoder = new OfflineAudioContext(1, 1, 24000)
      const selected = []
      for (const f of files) {
        status('正在本机检查录音 ' + (selected.length + 1) + ' / ' + files.length + '…')
        selected.push(await readRecording(f, decoder))
      }
      clips = selected
      draw()
      status('已在本机准备 ' + clips.length + ' 段录音，尚未上传。')
    })
  } else {
    q('.fish-generate').onclick = perform(async () => {
      const brief = field('brief').value.trim().replace(/\r?\n/g, ' ')
      const sample = field('sample').value.trim().replace(/\r?\n/g, ' ')
      if (!brief || !sample) throw new Error('请填写描述和试听文本。')
      const price = amount('price')
      stop()
      if (
        !(await ask(
          '向 Fish 发送描述和试听文本？',
          '本次生成预估 ' +
            yuan(price) +
            '，实际以账单为准。' +
            (clips.length ? '新样音将替换当前候选。' : ''),
          '生成候选',
        ))
      )
        return
      status('正在生成候选音色…')
      const result = await invoke('fishDesign', { brief, sample, amount: price, confirmed: true })
      design = result.ticket
      clips = result.clips
      choice = 0
      draw()
      q('.fish-generate').textContent = '重新生成候选'
      q('.fish-clips').scrollIntoView({ block: 'nearest' })
      status('本机试听会选中对应样音，尚未保存到 Fish。')
    })
  }

  submit.onclick = perform(async () => {
    stop()
    let result
    if (sent) {
      status('正在核对私有音色…')
      result = await invoke('fishCheck', { submission })
    } else {
      const title = field('title').value.trim()
      if (!title) throw new Error('请先填写音色名称。')
      if (clone && !field('rights').checked) throw new Error('请先确认已获授权。')
      const price = amount('amount')
      const subject = clone
        ? clips.length + ' 段录音供转写和克隆'
        : '候选 ' + (choice ? 'B' : 'A') + ' 的样音'
      if (
        !(await ask(
          '在 Fish 创建私有音色？',
          '将向 Fish 发送音色名称和' +
            subject +
            '。占用账号名额，预估 ' +
            yuan(price) +
            '。关闭设置不会删除已创建的音色。',
          '确认上传并保存',
        ))
      )
        return
      status('正在保存私有音色，请勿重复提交…')
      result = await invoke('fishCreate', {
        submission,
        mode,
        title,
        amount: price,
        confirmed: true,
        ...(clone ? { authorized: true, clips } : { design, choice }),
      })
      sent = true
    }
    if (result.ready) {
      await addVoice(result.id)
      el.close()
    } else {
      submit.textContent = '核对已提交的音色'
      for (const node of el.querySelectorAll('section input,section textarea,section button'))
        node.disabled = true
      status(
        result.failed
          ? 'Fish 未能创建音色，请核对权限、余额、音色名额与录音。再次提交前请先检查「我的音色」。'
          : result.uncertain
            ? '提交结果待确认，请先核对，避免重复创建。'
            : '已提交，等待 Fish 准备音色。可稍后在「我的音色」查询。',
        !!(result.uncertain || result.failed),
      )
    }
  })
  el.addEventListener(
    'close',
    () => {
      discard()
      release()
      clips = []
    },
    { once: true },
  )
  if (clone && initialClip) {
    clips = [initialClip]
    draw()
    status('已载入独立制样候选，尚未上传。请试听并确认使用授权。')
  }
  el.showModal()
}
