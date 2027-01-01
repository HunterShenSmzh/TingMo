# 听墨 · TingMo

> [!WARNING]
> 本项目在开发中大量使用了 AI，后续维护也会继续大量使用 AI。**不喜勿入。**

听墨是一款轻量的 Android 阅读与听书应用，支持**全自动多角色配音**，能为旁白和每个角色选声，把整套小说变成可离线收听的有声书。你可以从当前页开始边听边配，听到下一卷，熟悉的角色依然是熟悉的声音。

**沉浸音效系统**支持自动编排全书的音效与 BGM，配套资源包提供 2,027 条音效与配乐。点击下方试听即可听到效果。

https://github.com/user-attachments/assets/27250634-8cbb-4659-9a3a-d46ccd726d37

**[下载 APK](https://github.com/HunterShenSmzh/TingMo/releases/latest)**（Android 8.0+） · [安装音效包](docs/guide.md#安装沉浸音效包) · [使用指南](docs/guide.md) · [服务配置](docs/guide.md#服务与阅读)

<p align="center">
  <a href="docs/screenshots/shelf.png"><img src="docs/screenshots/shelf.png" width="32%" alt="书架上有 7 本单书和一个系列文件夹，顶部可分别继续阅读和收听"></a>
  <a href="docs/screenshots/folder.png"><img src="docs/screenshots/folder.png" width="32%" alt="展开《雾港》文件夹，按卷序查看六卷封面"></a>
  <a href="docs/screenshots/book.png"><img src="docs/screenshots/book.png" width="32%" alt="《晚风过海》的书籍详情和章节目录"></a>
</p>

在书架点「＋」，选文件、扫描文件夹或粘贴正文。本地阅读无需账号或密钥。整套书可以按文件夹归入系列，长按拖动即可调整卷序。

<sub>截图使用演示书目和 AI 生成的封面。点击图片可放大查看。</sub>

## 读到哪儿，听到哪儿

阅读和收听各自记住进度。读到一半，选「朗读 → 从本页开始听」，听墨会沿用已有录音，按需补齐缺句。想看上下文，点播放器里的「读原文」就能回到正在听的那一句。

<p align="center">
  <a href="docs/screenshots/reader.png"><img src="docs/screenshots/reader.png" width="32%" alt="阅读页标出说话人和当前朗读的句子"></a>
  <a href="docs/screenshots/listening.png"><img src="docs/screenshots/listening.png" width="32%" alt="播放器突出显示当前台词，可切回原文"></a>
  <a href="docs/screenshots/playback.png"><img src="docs/screenshots/playback.png" width="32%" alt="在 2 倍速下把句间停顿调到 400 毫秒"></a>
</p>

| 怎么听 | 从哪里开始 | 需要什么 |
| --- | --- | --- |
| 临时听一章 | 阅读时点「朗读 → 用系统语音朗读本章」 | 手机的语音引擎 |
| 用一个声音读原文 | 粘贴文本或制作整书时选[原文直读](docs/guide.md#原文直读)，本机分句，不调用语言模型 | 语音合成服务 |
| 让每个角色有自己的声音 | 在「制作有声书」选[自动配音](docs/guide.md#整书制作)，也可以先做台本 | 语言模型和语音合成服务 |

- **边听边配**　点播放器里的「[连播](docs/guide.md#连续收听)」开启自动合成，设置提前准备的章数和累计费用上限。要自动制作下一卷，开启跨卷连续播放，把合成范围选为「全系列」。
- **按自己的节奏听**　点倍速按钮可单独调[句间停顿](docs/pacing.md#句间停顿)。如果 2 倍速时两句接得太紧，可以从 400 毫秒试起。睡前可以定时停止，或指定听完几章再停。

## 让声音跟着剧情走

听听[《两个铜子》](https://cdn.jsdelivr.net/gh/HunterShenSmzh/TingMo@1.7.0/docs/audio/two-coppers.mp3)里近在耳边的马蹄声，还有河对岸渐渐远去的马车。

打开动作音效后，听书和阅读时都能在文字里看到带波形的音效标签，暂停或回看时也能找到。播放器在当前句上方显示曲名和环境音。点顶部的波形图标，可以分别调节音效、配乐和环境音的音量，也能一键切回纯人声。打开「背景音闪避」，有人说话时配乐和环境音会平滑减弱，长停顿时再慢慢恢复。

在「设置 → 服务 → 沉浸音效 → 我的配乐与音效」可[添加手机里的配乐和动作音效](docs/immersion.md#添加自己的配乐和音效)，无需安装官方包。

<p align="center">
  <a href="docs/screenshots/immersive-player.png"><img src="docs/screenshots/immersive-player.png" width="32%" alt="当前台词旁显示配乐和触发的音效"></a>
  <a href="docs/screenshots/immersive-mix.png"><img src="docs/screenshots/immersive-mix.png" width="32%" alt="在声音混合中分别调节音效、背景音乐和环境音"></a>
  <a href="docs/screenshots/immersive-tracks.png"><img src="docs/screenshots/immersive-tracks.png" width="32%" alt="按句查看、试听和编辑章节音效"></a>
</p>

**[音效包](docs/guide.md#安装沉浸音效包)约 379 MB，按需安装。** 只听人声可以跳过。打开「设置 → 服务 → 沉浸音效」，任选一种方式安装。

- **应用内下载**　点「下载」，听墨会自动校验并安装。
- **手动导入**　首次安装和更新都下载同一个 [TingMo-Immersive-v3.zip](https://github.com/HunterShenSmzh/TingMo/releases/download/1.9.0/TingMo-Immersive-v3.zip)。首次点「导入」，已有资源包点「更换」，选中整个 ZIP 即可，无需解压。

看到「资源包」旁显示 **v3** 后，打开想听的音轨。默认使用本地匹配。叹气、轻咳等[人物发声](docs/effects.md)按角色资料选用，缺少对应录音时留白。开启「AI 编排」后，听墨会用已保存的语言模型为整章安排声音，另计用量。在「制作有声书 → 音效」里可以[逐句调整](docs/immersion.md#生成和编辑音效)，无需重做配音。

## 给旁白和角色选声音

在「设置 → 服务」选好模型，粘贴 API 密钥，点右上角「保存」。打开「书籍详情 → 制作有声书 → 试配一段」，核对用量，听听角色的声音。满意后再选章节或整本制作，试配中可用的录音会保留。

<p align="center">
  <a href="docs/screenshots/production.png"><img src="docs/screenshots/production.png" width="32%" alt="制作有声书时可选整本、章节或试配一段"></a>
  <a href="docs/screenshots/roles.png"><img src="docs/screenshots/roles.png" width="32%" alt="角色卡片用底色区分手动选声、自动选声和未绑定"></a>
  <a href="docs/screenshots/narrator.png"><img src="docs/screenshots/narrator.png" width="32%" alt="单独为旁白指定 BreezeTTS 2 和样音来源"></a>
</p>

- **[自动选声](docs/automatic-casting.md)**　听墨先沿用已绑定的音色，再给新角色选声。角色卡片用橙色标出手动选择，青绿色表示自动分配，灰色表示未绑定。[系列角色档案](docs/guide.md#系列书架与角色库)可以跨卷复用音色、别名和读音。
- **只换旁白**　例如全书默认用 MOSS，在旁白卡片上打开[独立朗读模型](docs/automatic-casting.md#给一个角色单独选朗读模型)，改用 BreezeTTS 2。这个选择只对本书的旁白生效，其他人物和新角色继续用 MOSS。已有录音保留到手动重配。
- **单独选样音来源**　用 MiMo、Fish 免费接口或自定义接口制作样音，再交给[支持参考音的模型](docs/automatic-casting.md#分开选样音和正文模型)朗读。选用在线音色时，首次试听或配音会按需取得参考音，保存在本机，换模型也能复用。

## 修改、续做和导出

<p align="center">
  <a href="docs/screenshots/edit.png"><img src="docs/screenshots/edit.png" width="32%" alt="修订单句的说话人、实际朗读稿、语气和停顿"></a>
  <a href="docs/screenshots/stats.png"><img src="docs/screenshots/stats.png" width="32%" alt="查看阅读和听书时长、费用估算与音频占用"></a>
  <a href="docs/screenshots/export.png"><img src="docs/screenshots/export.png" width="32%" alt="将有声书和字幕打包导出，支持 M4B、AAC 和 MP3"></a>
</p>

- **[录音质检](docs/guide.md#录音质检)**　在「制作有声书 → 校对台本」检查异常静音、音量突变和疑似截断。可带上前后句试听，检测全程在本机完成。
- **只重配有问题的句子**　长按台词可标错、改说话人、调整读音和停顿。[按句重配](docs/guide.md#换声与重配)后可以对比试听，必要时恢复上一版。
- **中断后继续**　在「制作队列」点「继续制作」，只补缺失的录音。整书制作、连续收听和整书导出可自动跳过目录、版权页等非正文。
- **节省空间**　在统计页查看音频占用、读听时长和费用，点「选书转 MP3」批量压缩。也可在「设置 → 制作」开启[每章完成后自动转 MP3](docs/guide.md#压缩录音)，默认关闭。两种方式都会在校验通过后删除不再使用的 WAV。
- **带到其他播放器**　可按章分享 MP3 或 WAV，也可以把整本书或系列[导出为 M4B、AAC 或 MP3](docs/guide.md#导出有声书)，附带字幕和章节时间表。
- **自己选导出音轨**　默认只导出人声。可以分别混入可用的动作音效、环境音和背景音乐。混音在本机完成，原始录音保持不变。

首次启动时确认一次[用户协议](app/src/main/assets/user-agreement.txt)。每次导出或分享音频时，需再次确认**仅用于非商业用途**。

## 支持的格式和服务

| 用途 | 支持范围 |
| --- | --- |
| [本地阅读](docs/reader.md) | TXT、EPUB、DOCX、HTML、FB2、UMD、未加密的 MOBI 和 AZW3，支持从 ZIP 导入。可自定义字体、主题和翻页方式 |
| [网络书源](docs/guide.md#书源与翻译听书) | 手动添加同站 HTTPS 静态文字规则，应用不预置书源 |
| 台本与翻译 | DeepSeek、[小米 MiMo](docs/guide.md#小米-mimo)、兼容 OpenAI Chat Completions 或 Anthropic Messages 的接口。旁白和对白可以分别指定语言 |
| 语音合成 | MOSS、[小米 MiMo](docs/guide.md#小米-mimo)、[Fish Audio](docs/guide.md#fish-audio)、[AudioCppHub](docs/AudioCppHub.md)（含 [BreezeTTS 2](docs/BreezeTTS.md)）和[自定义 HTTP 接口](docs/自定义接口.md) |

本地模型响应慢时，可在「设置 → 服务」分别调整语言模型和语音合成的[请求超时](docs/guide.md#服务与阅读)，最长 60 分钟。

**数据与费用**　书库、台本和录音保存在设备上。系统朗读是否联网取决于语音引擎。使用模型时，所选服务会收到必要的正文、角色资料或参考音，可能产生费用。请只使用有权处理的文字和声音，提交前核对服务地址。[用量估算](docs/计费.md) · [隐私与问题反馈](SECURITY.md)

**[备份与换机](docs/reader.md#备份与换机)**　备份应用设置时默认包含已保存的接口和密钥。**ZIP 内的密钥为明文，请勿分享。** 只备份书库或关闭密钥开关即可排除密钥。

## 从源码运行

听墨使用 Kotlin、Jetpack Compose 和 Media3 构建。

用 Android Studio 打开仓库根目录，选择 JDK 21，安装 Android SDK Platform 36 和 Build Tools 36.0.0。命令行构建还需设置 `ANDROID_HOME` 或在本地 `local.properties` 指定 `sdk.dir`。首次构建需要联网下载 Gradle 和依赖。

```sh
./gradlew :app:assembleDebug
```

Windows PowerShell 使用 `.\gradlew.bat :app:assembleDebug`。调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。构建和默认单元测试不需要模型、书库或服务密钥。

[源码导航](docs/code-map.md) · [贡献与测试](CONTRIBUTING.md) · [工程说明](docs/engineering.md) · [第三方组件与参考](THIRD_PARTY_NOTICES.md)

## 许可证

**用听墨制作的有声书仅限非商业用途，纯人声也一样。** 可以自己听，在取得相应授权后也可以免费分享。未经另行书面许可，不得售卖、设置付费章节或会员专享、收取广告分成或承接付费代制。

- [用户协议](app/src/main/assets/user-agreement.txt)适用于使用听墨制作有声书。自备音色、使用本地模型或第三方接口都适用。自己支付合成费用不等于商用。
- [音频资源非商业许可](AUDIO-LICENSE.md)单独覆盖沉浸音效包、《两个铜子》试听音频及使用这些声音的成品。即使用其他软件混音，也须遵守这份许可。
- [软件许可](LICENSE)采用 No Claude Copyleft 1.1（听墨）。源码公开，允许按许可修改和再分发，修改版同样不得用于商业有声书制作。分发时须保留许可和协议并提示用途限制。[GPLv3 全文](LICENSE-GPLv3.txt)是第 2 条引用的基础条款，本版本不单独提供 GPLv3 授权。

软件许可不向 Anthropic 及第 3 条列出的其他主体授权。独立使用 Claude 工具本身不会使你失去授权。

[第三方组件](THIRD_PARTY_NOTICES.md)保留各自的许可证。参见[试听素材来源](THIRD_PARTY_NOTICES.md#readme-试听两个铜子)。仓库不含模型权重、私人书库、参考人声或服务凭据。
