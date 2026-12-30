import { icon } from './art.mjs'
import { openVault } from './vault.mjs'
import { confirmAudio } from './agreement.mjs'

export function backupPanel({ guard, notify, flush, applySettings, refreshServices }) {
  const start = window.tingmo.packaged
    ? '.\\TingMo.exe ("--data-dir=" + (Read-Host \'粘贴新书库路径\'))'
    : ".\\start-desktop.ps1 -DataDir (Read-Host '粘贴新书库路径')"

  const root = document.querySelector('.backup-panel')
  const el = (selector) => root.querySelector(selector)
  root.innerHTML = `
    <h3>${icon('shelf')}备份与迁移</h3>
    <p>备份未加密，请妥善保管整个文件夹。密钥、服务授权、书源规则、任务和诊断日志不参与备份。</p>
    <details class="backupGuide"><summary>书源与追更</summary><p>可保留公开目录和章节链接，换机后请另行导入对应站点的规则。</p></details>
    <label>备份范围<select class="backupScope">
      <option value="all">书库及本地设置</option>
      <option value="library">仅书库</option>
      <option value="settings">仅本地设置</option>
    </select></label>
    <div class="backupBooks">
      <p>保留原文、封面、读听进度、台本、音效编排、角色档案、音色绑定、词典和净化规则。音效包需在新设备上单独安装。</p>
      <label>当前录音和上一版<input type="checkbox" class="backupAudio" checked /></label>
      <label>读听时长与历史费用<input type="checkbox" class="backupStats" checked /></label>
    </div>
    <div class="backupSettings">
      <p>保留本机显示、排版、收听偏好和阅读主题。</p>
      <p class="backupNoBooks" hidden>仅设置备份恢复到新目录时会建立空书库。要保留当前书架，请选「导入偏好到当前桌面」。</p>
      <label>当前自选字体<input type="checkbox" class="backupFont" checked /></label>
      <label>当前纸张背景<input type="checkbox" class="backupPaper" checked /></label>
      <label>私有音色别名和隐藏标记<input type="checkbox" class="backupLabels" checked /></label>
    </div>
    <div class="backupActions backupTargets">
      <div><button class="makeBackup" type="button">创建备份</button><small>保存到所选位置</small></div>
      <div><button class="restoreBackup" type="button">恢复到新目录</button><small>保留当前书库</small></div>
      <div><button class="applyBackup" type="button">导入偏好到当前桌面</button><small>更新当前设置</small></div>
    </div>
    <section class="androidImport">
      <h4>从 Android 迁入</h4>
      <p>选择手机端导出的 ZIP，在新目录中恢复书库。跳过密钥、任务和服务授权。</p>
      <details class="backupGuide"><summary>可以迁入哪些内容</summary><p>保留原文、读听位置、书签、角色、词典和可匹配的台本与译稿。手机备份未包含上一版录音和收听历史。仅备份设置时，请勾选下方迁入偏好，在新目录创建空书库。建议关闭手机密钥备份。</p></details>
      <label>同时迁入手机录音<input type="checkbox" class="androidAudio" checked /></label>
      <p class="androidCodec">可迁入 WAV、手机压缩录音和服务返回的单句 MP3。播放或编辑 MP3 需要本机 FFmpeg。</p>
      <label>迁入读听时长与历史费用<input type="checkbox" class="androidStats" checked /></label>
      <label>迁入排版、字体、纸张、播放偏好和音色别名<input type="checkbox" class="androidSettings" checked /></label>
      <label>提取未启用的服务草稿<input type="checkbox" class="androidServices" /></label>
      <p>默认跳过服务条目。勾选后，迁移组件会在本机读取服务条目，仅保留协议、内置模型、制作参数和部分费率。密钥、网址、模板和授权均不迁入。可在新书库的「模型与服务」中逐项重新配置。</p>
      <div class="backupActions"><button class="restoreAndroid" type="button">选择手机备份 ZIP</button></div>
    </section>
    <section class="androidImport">
      <h4>服务配置换机</h4>
      <p>手填密钥可单独加密保存。关联文件不会导出，请在新设备重新关联。普通备份始终排除凭据。</p>
      <div class="backupActions"><button class="vaultExport" type="button">导出加密配置</button><button class="vaultImport" type="button">导入加密配置</button></div>
    </section>
    <p class="backupStatus" role="status">恢复与迁移都写入独立新目录，当前书库保持不变。</p>
    <div class="backupResult" hidden>
      <input type="text" class="backupPath" readonly aria-label="保存目录"/>
      <div class="backupActions"><button type="button" class="openRecovered" hidden>打开恢复的书库</button><button type="button" class="revealBackup" hidden>打开文件夹</button></div>
      <div class="recoverHelp" hidden>
        <p>新书库在独立窗口打开，当前书库保持不变。</p>
        <details><summary>下次从命令行打开</summary><p>复制上面的目录，在${window.tingmo.packaged ? '听墨解压目录' : '项目根目录'}的 PowerShell 中运行以下命令并按提示粘贴。</p>
        <input type="text" class="backupLaunch" readonly aria-label="启动恢复书库的命令"/></details>
      </div>
    </div>`
  el('.backupLaunch').value = start
  let mp3Available
  const codec = el('.androidCodec')
  const checkCodec = async () => {
    codec.hidden = !el('.androidAudio').checked
    if (codec.hidden) return
    try {
      mp3Available = (await window.tingmo.call('exportFormats', {})).mp3
      codec.textContent = mp3Available
        ? '已检测到 FFmpeg。可迁入 WAV、手机压缩录音和服务返回的单句 MP3，保留原有音质。'
        : '未检测到 FFmpeg。仍可迁入 MP3，安装 FFmpeg 并重启桌面版后才能播放或编辑。WAV 不受影响。'
    } catch {
      mp3Available = undefined
    }
  }
  el('.androidAudio').onchange = checkCodec
  void checkCodec()
  for (const field of root.querySelectorAll('[readonly]')) field.onclick = () => field.select()
  const status = el('.backupStatus')
  const actions = root.querySelectorAll('button, input[type=checkbox],select')
  const scope = el('.backupScope')
  scope.onchange = () => {
    el('.backupBooks').hidden = scope.value === 'settings'
    el('.backupSettings').hidden = scope.value === 'library'
    el('.backupNoBooks').hidden = scope.value !== 'settings'
  }
  async function run(restore, android = false, settingsOnly = false) {
    if (
      !restore &&
      scope.value !== 'settings' &&
      el('.backupAudio').checked &&
      !(await confirmAudio('备份'))
    )
      return
    if (!(await flush())) return
    el('.backupResult').hidden = true
    status.textContent = settingsOnly
      ? '正在校验偏好与阅读资源…'
      : android
        ? '正在校验手机备份并迁入新目录，大型书库可能需要几分钟…'
        : restore
          ? '正在恢复到新目录…'
          : '正在创建备份…'
    for (const item of actions) item.disabled = true
    try {
      const result = restore
        ? await window.tingmo.call(
            'restoreBackup',
            android
              ? {
                  android: true,
                  audio: el('.androidAudio').checked,
                  mobileSettings: el('.androidSettings').checked,
                  mobileServices: el('.androidServices').checked,
                  mobileStats: el('.androidStats').checked,
                }
              : { settingsOnly },
          )
        : await window.tingmo.call('backup', {
            scope: scope.value,
            audio: el('.backupAudio').checked,
            stats: el('.backupStats').checked,
            font: el('.backupFont').checked,
            paper: el('.backupPaper').checked,
            labels: el('.backupLabels').checked,
          })
      if (!result) {
        status.textContent = '已取消，当前书库保持不变。'
        return
      }
      if (settingsOnly) {
        await applySettings(result.settings)
        status.textContent =
          '已应用本地偏好，新增 ' +
          result.themes +
          ' 套主题，载入 ' +
          result.assets +
          ' 个阅读资源。书库、统计与服务设置已保留。'
        notify('本地偏好已导入')
        return
      }
      const done = android ? '已迁入新目录' : restore ? '已恢复到新目录' : '已创建备份'
      const sounds = result.audio ? result.recordings + ' 个录音文件' : '不含录音'
      const size = (result.bytes / (1024 * 1024)).toFixed(2)
      status.textContent = [
        done,
        result.scope !== 'settings' && result.books + ' 本书',
        result.scope !== 'settings' && sounds,
        result.settings && '本地设置',
        result.stats && '使用统计',
        size + ' MiB',
      ]
        .filter(Boolean)
        .join(' · ')
      if (android) {
        status.textContent += ' · 台本 ' + result.scripts + ' 句 · 图片 ' + result.images + ' 张。'
        if (result.undatedBooks)
          status.textContent +=
            '其中 ' + result.undatedBooks + ' 本书的早期阅读时长无日期，仅计入累计，不重复计算。'
        if (result.translations)
          status.textContent += '保留 ' + result.translations + ' 句待核对译稿。'
        if (result.scenes) status.textContent += '保留 ' + result.scenes + ' 条章节前情。'
        if (result.readerAssets)
          status.textContent += '迁入 ' + result.readerAssets + ' 项阅读资源。'
        if (result.skippedReaderAssets)
          status.textContent += '跳过 ' + result.skippedReaderAssets + ' 项无法使用的字体或纸张。'
        if (result.profiles || result.bindings)
          status.textContent +=
            '迁入 ' +
            result.profiles +
            ' 份角色档案、' +
            result.bindings +
            ' 条音色绑定。在线音色需重新配置对应服务。'
        if (result.labels) status.textContent += '保留 ' + result.labels + ' 项音色别名或隐藏标记。'
        if (result.serviceDrafts != null)
          status.textContent += result.serviceDrafts
            ? '保留 ' +
              result.serviceDrafts +
              ' 项未启用的服务草稿，请在新库的「模型与服务」中补全。'
            : '未找到可迁入的服务草稿。'
        if (result.skippedProfiles || result.skippedRules)
          status.textContent += '部分档案或净化规则超出范围，已跳过。'
        if (result.unmatched)
          status.textContent += '有 ' + result.unmatched + ' 句未能对齐原文，已保留原文。'
        if (result.skippedImages)
          status.textContent += '跳过 ' + result.skippedImages + ' 张不支持的图片。'
        if (result.skippedAudio)
          status.textContent += '跳过 ' + result.skippedAudio + ' 个未匹配或不支持的录音。'
        if (result.mp3) {
          status.textContent +=
            '迁入 ' + result.mp3 + ' 个 MP3，其中 ' + (result.nativeMp3 || 0) + ' 个为原生单句。'
          if (!mp3Available) status.textContent += '播放或编辑 MP3 请先安装 FFmpeg 并重启桌面版。'
        }
      }
      el('.backupResult').hidden = false
      el('.backupPath').value = result.path
      el('.recoverHelp').hidden = !restore
      const open = el('.openRecovered'),
        show = el('.revealBackup')
      show.hidden = !result.outputToken
      open.hidden = show.hidden || !restore
      for (const [button, action] of [
        [open, 'launch'],
        [show, 'show'],
      ])
        button.onclick = guard(async () => {
          button.disabled = true
          try {
            await window.tingmo.call('outputAction', { action, outputToken: result.outputToken })
            if (action === 'launch') notify('正在独立窗口打开恢复的书库')
          } finally {
            button.disabled = false
          }
        })
      notify(done)
    } catch (error) {
      status.textContent = error.message
      notify(restore ? '恢复未完成，请检查备份文件。' : '备份未完成，请查看设置。')
    } finally {
      for (const item of actions) item.disabled = false
    }
  }
  el('.vaultExport').onclick = guard(() => openVault(false, notify, refreshServices))
  el('.vaultImport').onclick = guard(() => openVault(true, notify, refreshServices))
  el('.makeBackup').onclick = guard(() => run(false))
  el('.restoreBackup').onclick = guard(() => run(true))
  el('.restoreAndroid').onclick = guard(() => run(true, true))
  el('.applyBackup').onclick = guard(() => run(true, false, true))
}
