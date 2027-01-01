# 听墨 · TingMo

听墨是一款轻量的 Android 阅读与听书应用，支持**全自动多角色配音**。从当前页开始边听边配，或把整套小说做成能离线收听的有声书。听到下一卷，熟悉的角色依然是熟悉的声音。

**[下载 APK](https://github.com/HunterShenSmzh/TingMo/releases/latest)**（Android 8.0 及以上） · [使用指南](docs/guide.md) · [服务配置](docs/guide.md#服务与阅读) · [安装音效包](docs/immersion.md#下载和导入) · [文档目录](docs/README.md)

**沉浸音效试听 ·《两个铜子》**　点下方播放，听听近在耳边的马蹄声和河对岸渐渐远去的马车。也可以[只听音频（MP3）](https://cdn.jsdelivr.net/gh/HunterShenSmzh/TingMo@1.7.0/docs/audio/two-coppers.mp3)。

https://github.com/user-attachments/assets/27250634-8cbb-4659-9a3a-d46ccd726d37

<p align="center">
  <a href="docs/screenshots/shelf.png"><img src="docs/screenshots/shelf.png" width="32%" alt="书架上的系列文件夹和读听进度"></a>
  <a href="docs/screenshots/reader.png"><img src="docs/screenshots/reader.png" width="32%" alt="阅读页标出角色和正在朗读的句子"></a>
  <a href="docs/screenshots/immersive-player.png"><img src="docs/screenshots/immersive-player.png" width="32%" alt="播放器显示当前台词、配乐和动作音效"></a>
</p>

<sub>点击图片可放大查看。截图使用演示书目和 AI 生成的封面。项目开发与维护使用 AI 辅助。</sub>

## 读到哪儿，听到哪儿

在书架点「＋」，选择文件、扫描文件夹或粘贴正文。[本地阅读](docs/reader.md)无需账号或密钥。整套书可以按文件夹归入[系列](docs/guide.md#系列书架与角色库)，长按拖动即可调整卷序。

使用「找书」前请先[导入书源](docs/sources.md)。本项目未附带任何可用书源。

阅读和收听各自记住进度。读到一半，点「朗读 → 从本页开始听」，听墨会沿用已有录音，按需补齐缺句。想看上下文，点播放器里的「读原文」就能回到正在听的那一句。

| 想做什么 | 从哪里开始 | 所需服务 |
| --- | --- | --- |
| 临时听一章 | 阅读时点「朗读 → 用系统语音朗读本章」 | 手机语音引擎 |
| 用一个声音读整本书 | 「制作有声书 → [原文直读](docs/guide.md#原文直读)」 | 语音合成 |
| 给不同角色配音 | 「制作有声书 → [试配一段](docs/guide.md#多角色配音)」 | 语言模型和语音合成 |

在播放器点「[连播](docs/guide.md#连续收听)」，开启自动合成后可设置提前准备的章数和累计费用上限。点倍速按钮能单独调整[句间停顿](docs/pacing.md#句间停顿)。睡前可以定时，也可以指定听完几章再停。

## 给旁白和角色选声音

在「书籍详情 → 制作有声书」里点「试配一段」。先听听旁白和人物对白，满意后再选章节或制作整本书。试配时录好的台词可以接着用。

- **[自动选声](docs/automatic-casting.md)**　听墨先沿用已绑定的音色，再给新角色选声。也可以为主角[设计专属音色](docs/voice-design.md)，通过[系列角色档案](docs/guide.md#系列书架与角色库)跨卷复用。
- **只换旁白**　可以[单独为旁白选朗读模型](docs/automatic-casting.md#给一个角色单独选朗读模型)。例如旁白用 BreezeTTS 2，其他人物继续用 MOSS。
- **只改一句**　长按台词修改说话人、读音或停顿。[按句重配](docs/guide.md#修订与重配)后可对比试听，也能恢复上一版。

## 让声音跟着剧情走

听墨可以跟着剧情自动切换配乐和音效。已有录音也能[添加和调整沉浸音效](docs/immersion.md)，无需重新配音。

想在其他播放器里听，可以把单本或系列[导出为 M4B、AAC 或 MP3](docs/guide.md#导出有声书)，附带字幕和章节时间表。默认只导出人声，也可以自行选择要混入的音轨。

## 支持的格式和服务

| 用途 | 支持范围 |
| --- | --- |
| [本地阅读](docs/reader.md) | TXT、EPUB、DOCX、HTML、FB2、UMD、未加密的 MOBI 和 AZW3，也能从 ZIP 导入 |
| [LLM 语言模型](docs/guide.md#llm-语言模型) | DeepSeek、OpenAI 兼容接口、Anthropic 兼容接口、小米 MiMo，用于拆分台本、识别角色和[翻译听书](docs/guide.md#翻译听书) |
| [TTS 语音合成](docs/guide.md#tts-语音合成) | MOSS、Fish Audio、[AudioCppHub](docs/AudioCppHub.md)（含 [BreezeTTS 2](docs/BreezeTTS.md)）、[自定义 HTTP 接口](docs/自定义接口.md)、小米 MiMo |

在「设置 → 服务」选择[语言模型和语音服务](docs/guide.md#服务与阅读)。模型服务会收到所需的正文、角色资料或参考音，可能产生[费用](docs/计费.md)。请只处理有权使用的文字和录音。

**[备份设置](docs/reader.md#备份与换机)默认包含明文 API 密钥。** 请妥善保管备份，分享前排除密钥和个人数据。详见[隐私与安全反馈](SECURITY.md)。

## 从源码构建

第一次读代码，可以跟着[源码导航](docs/code-map.md)看一本书怎样变成一句句录音。[工程说明](docs/engineering.md)介绍台本、制作队列、录音缓存和读听定位的实现。

使用 JDK 21、Gradle 9.3.0、Android SDK Platform 36 和 Build Tools 36.0.0。设置 `ANDROID_HOME` 或在本机 `local.properties` 中指定 `sdk.dir`。在项目根目录用本机 Gradle 运行 `gradle :app:assembleDebug`，安装包位于 `app/build/outputs/apk/debug/app-debug.apk`。自行构建的应用可手动导入音效包。

## 许可

**用听墨制作的有声书仅限非商业用途，纯人声也一样。** 个人可以收听，取得相应授权后可以免费分享。未经另行书面许可，禁止销售、付费收听、广告分成和付费代制。详见[用户协议](app/src/main/assets/user-agreement.txt)。

软件采用 [No Claude Copyleft 1.1（听墨）](LICENSE)，以 [GPLv3](LICENSE-GPLv3.txt) 为基础条款，授权范围及排除对象见许可正文。分发修改版须保留许可和协议，并在使用前提示用途限制。音效包与试听音频另适用[音频资源非商业许可](AUDIO-LICENSE.md)。[第三方组件与素材来源](THIRD_PARTY_NOTICES.md)
