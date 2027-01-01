# 听墨 · TingMo

听墨是一款 Android 阅读与听书应用。导入本地书籍后，可以直接阅读、用系统语音朗读，或为旁白和角色分别选声，制作能离线收听的有声书。系列小说可以跨卷沿用角色的声音和读音。

**[下载 APK](https://github.com/HunterShenSmzh/TingMo/releases/latest)**（Android 8.0 及以上） · [使用指南](docs/guide.md) · [试听《两个铜子》](https://cdn.jsdelivr.net/gh/HunterShenSmzh/TingMo@1.7.0/docs/audio/two-coppers.mp3) · [安装音效包](docs/immersion.md#下载和导入)

<p align="center">
  <a href="docs/screenshots/shelf.png"><img src="docs/screenshots/shelf.png" width="32%" alt="书架上的系列文件夹和读听进度"></a>
  <a href="docs/screenshots/reader.png"><img src="docs/screenshots/reader.png" width="32%" alt="阅读页标出角色和正在朗读的句子"></a>
  <a href="docs/screenshots/immersive-player.png"><img src="docs/screenshots/immersive-player.png" width="32%" alt="播放器显示当前台词、配乐和动作音效"></a>
</p>

<sub>截图使用演示书目和 AI 生成的封面。项目开发与维护使用 AI 辅助。</sub>

## 开始阅读和听书

在书架点「＋」，选择文件、扫描文件夹或粘贴正文。支持 TXT、EPUB、DOCX、HTML、FB2、UMD、未加密的 MOBI 和 AZW3，也能从 ZIP 导入。[本地阅读](docs/reader.md)无需账号或密钥。

| 想做什么 | 从哪里开始 | 所需服务 |
| --- | --- | --- |
| 临时听一章 | 阅读时点「朗读 → 用系统语音朗读本章」 | 手机语音引擎 |
| 用一个声音读整本书 | 「制作有声书 → [原文直读](docs/guide.md#原文直读)」 | 语音合成 |
| 给不同角色配音 | 「制作有声书 → [试配一段](docs/guide.md#多角色配音)」 | 语言模型和语音合成 |

- **读听切换**　阅读时点「从本页开始听」，在播放器点「读原文」回到当前句。打开[连续收听](docs/guide.md#连续收听)可提前准备下一章，按卷序接着听。
- **选声和修订**　为[旁白和角色](docs/automatic-casting.md)分别选声。读错一句时，修改说话人、读音或停顿，只重配这一句。
- **配乐与音效**　使用[自己的音频或可选资源包](docs/immersion.md)，按场景切换配乐、环境音和动作音效。可单独调节音量，也能切回纯人声。
- **导出**　将整本书或系列[导出为 M4B、AAC 或 MP3](docs/guide.md#导出有声书)，附带字幕和章节时间表。

## 服务与数据

在「设置 → 服务」选择[语言模型和语音服务](docs/guide.md#服务与阅读)。模型服务会收到所需的正文、角色资料或参考音，可能产生[费用](docs/计费.md)。请只处理有权使用的文字和录音。

**[备份设置](docs/reader.md#备份与换机)默认包含明文 API 密钥。** 请妥善保管备份，分享前排除密钥和个人数据。详见[隐私与安全反馈](SECURITY.md)。

## 从源码构建

使用 JDK 21、Gradle 9.3.0、Android SDK Platform 36 和 Build Tools 36.0.0。设置 `ANDROID_HOME` 或在本机 `local.properties` 中指定 `sdk.dir`。在项目根目录用本机 Gradle 运行 `gradle :app:assembleDebug`，安装包位于 `app/build/outputs/apk/debug/app-debug.apk`。自行构建的应用可手动导入音效包。

## 许可

**用听墨制作的有声书仅限非商业用途，纯人声也一样。** 个人可以收听，取得相应授权后可以免费分享。未经另行书面许可，禁止销售、付费收听、广告分成和付费代制。详见[用户协议](app/src/main/assets/user-agreement.txt)。

软件采用 [No Claude Copyleft 1.1（听墨）](LICENSE)，以 [GPLv3](LICENSE-GPLv3.txt) 为基础条款，授权范围及排除对象见许可正文。分发修改版须保留许可和协议，并在使用前提示用途限制。音效包与试听音频另适用[音频资源非商业许可](AUDIO-LICENSE.md)。[第三方组件与素材来源](THIRD_PARTY_NOTICES.md)
