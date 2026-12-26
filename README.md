# 听墨 · TingMo 1.0.1

> [!WARNING]
> 本项目在开发中大量使用了 AI，后续维护也会继续大量使用 AI。**不喜勿入。**

听墨是一款 Android 阅读与多角色听书应用。导入一本书，可以直接阅读、调用系统朗读，也可以把章节做成按角色配音的有声书。台本可逐句修改，角色音色跨章节复用，已生成的音频可离线播放。

**Android 8.0+** · Kotlin · Jetpack Compose · Media3 · [No Claude Copyleft 1.0](LICENSE)

1.0.1 支持逐句试听和恢复上版录音。不同书的待办可以分别管理，临时补配一句会保留暂停的批量任务。制作前会核对可复用的录音，按预计新增的语音用量估价。

换机时，在「设置 → 本机」备份应用设置，默认会带上已保存的 API 密钥和对应接口。**备份 ZIP 内的密钥为明文**，请妥善保管。只备份书库或关闭密钥开关可排除密钥。

## 从一本书开始

1. 在书架点「＋」，导入本地文件、扫描目录或粘贴正文。阅读本地书无需账号和 API 密钥。
2. 打开章节，点正文调出菜单。选择「朗读」可使用系统语音。若要制作多角色配音，在「设置 → 服务」分别配置语言模型和语音合成服务。
3. 从章节右侧的波形入口进入台本，先点「仅生成台本」，核对旁白和角色。可修改发音、情绪与停顿，再试听或合成。
4. 阅读时选「从本页边配边听」，沿用已有录音，只补从当前页到章末缺失的句子。也可在书籍详情批量制作。

[使用指南](docs/guide.md) · [阅读和书源](docs/reader.md) · [角色音色](docs/voice-design.md) · [停顿与响度](docs/pacing.md)

## 功能与服务

| 功能 | 支持范围 |
| --- | --- |
| 本地阅读 | TXT、EPUB、DOCX、HTML、FB2、UMD、未加密 MOBI / AZW3 和 ZIP。支持插图、书签、排版、主题与多种翻页方式 |
| 网络书源 | 手动添加同站 HTTPS 静态文字规则。项目不提供、托管或预置书源 |
| 台本与翻译 | DeepSeek、OpenAI 兼容 Chat Completions、Anthropic 兼容 Messages。可整本设置配音语言，也能为旁白和对白分别指定语言 |
| 语音合成 | MOSS、[AudioCppHub](docs/AudioCppHub.md)（含 [BreezeTTS 2](docs/BreezeTTS.md)）和[自定义 HTTP 接口](docs/自定义接口.md) |
| 播放与管理 | 原文定位、逐句切换、断点续做、角色换声重配、睡眠定时、用量统计和本地备份 |

**数据与费用**　书库、台本和缓存保存在设备上。开启模型功能会将所需正文、人物资料或参考音发送到你选择的服务，可能产生费用。系统朗读是否联网取决于所选语音引擎。只使用有权处理的文字和声音，并在提交前核对服务地址。[用量估算](docs/计费.md) · [隐私与问题反馈](SECURITY.md)

## 从源码运行

用 Android Studio 打开仓库根目录，选择 JDK 21，安装 Android SDK Platform 36 和 Build Tools 36.0.0。命令行构建还需设置 `ANDROID_HOME` 或在本地 `local.properties` 指定 `sdk.dir`。首次构建需要联网下载 Gradle 和依赖。

```sh
./gradlew :app:assembleDebug
```

Windows PowerShell 使用 `.\gradlew.bat :app:assembleDebug`。调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。构建和默认单元测试不需要模型、书库或服务密钥。

[源码导航](docs/code-map.md) · [贡献与测试](CONTRIBUTING.md) · [工程说明](docs/engineering.md) · [第三方组件与参考](THIRD_PARTY_NOTICES.md)

## 许可证

听墨的原创代码和文档采用 [No Claude Copyleft 1.0](LICENSE)。[GPLv3 全文](LICENSE-GPLv3.txt) 是该许可第 2 条引用的基础条款。本版本不单独提供 GPLv3 授权。

本许可不向 Anthropic 及第 3 条列出的其他主体授权。独立使用 Claude 工具本身不会使你失去授权。分发项目时，请遵守第 4 条关于保留许可声明和转交材料的规定。

[第三方组件](THIRD_PARTY_NOTICES.md)保留各自的许可证。仓库不含模型权重、小说、参考人声或服务凭据。
