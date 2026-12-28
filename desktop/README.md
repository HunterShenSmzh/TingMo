# 听墨 PC · 暮色 0.2.0

Windows 桌面开发版。书架、阅读、制作、音频编辑和设置共用同一个窗口。空书架显示六本短篇样书，打开时才导入本机。可以从「音频」直接开始剪辑，无需先导书。版本号只标识开发快照，尚未提供安装包。

## Windows 启动

需要 JDK 21、Node.js 22.12 或更高版本（本机验证用 24）、npm 和 Git。在仓库根目录用 PowerShell 运行。默认找 `JAVA_HOME` 或 Android Studio 的 JBR，也可以传 `-Jdk`。无需 Android SDK。

```powershell
.\start-desktop.ps1
.\start-desktop.ps1 -DataDir .\.local\preview
.\start-desktop.ps1 -Verify
```

第一条启动常用书库，第二条指定独立试用目录。第三条执行构建、JVM 测试、前端格式检查、音频单测和隔离窗口测试。首次运行需要联网下载 Gradle 9.3.0、Maven 和 npm 依赖、固定版本的 foliate-js 与 Electron 运行时。启动脚本将缓存放在仓库的 `.local/`，只在缺少 `desktop/node_modules` 时自动安装依赖。依赖锁发生变化时在 `desktop` 内用 `npm ci --ignore-scripts` 重建专用依赖目录。

## 分步开发

以下命令从仓库根目录开始，Windows 下使用 `.\gradlew.bat`。Electron 会从 `JAVA_HOME` 或 PATH 找到 Java。可在启动命令后追加 `--import=<TXT 绝对路径>` 打开指定书籍。

```bash
./gradlew -p desktop test studioRuntime
cd desktop
npm ci --ignore-scripts
npm run check
npm test
npm run test:ui
npm start -- --data-dir=../.local/preview
```

原有 `./gradlew -p desktop run` 仍启动经典 Compose 书库，适合验证旧界面。新界面由上面的脚本或 `npm start` 启动。两者都能读取本分支的桌面库，请避免同时操作同一目录。

## 目前的功能

- 选择本地 TXT（64 MB 以内）；自动识别 UTF-8、含 BOM 的 UTF-16LE/BE 以及 GB18030，沿用 Android 的章节识别与长章节分段。
- 导入时将源文件复制至临时快照、解析成有序章节并在 SQLite 事务里写入；导入完成后不再依赖原文件。重复导入同一规范化正文不会重置进度。
- 阅读按章滚动或分页，支持目录搜索、书签、点击原文跳转和逐句高亮。使用 UTF-16 偏移逐章保存进度。左右键翻页或换句，Ctrl 加左右键换章，Esc 关闭侧栏或停止播放。
- 制作页按标点和引号区分旁白与对白，可编辑角色、音色、配音文本、语气和停顿，筛选待核对句。配音文本独立保存，不修改原文。支持单句试听、按句或整章生成音频。本机语音使用 Windows System.Speech 的已安装音色，情绪预设调整语速与音量。首次合成前时长为估算，合成后用真实音频更新波形。没有 AI 角色识别或付费模型调用。
- 音频页可接收合成结果，或打开不超过 64 MiB 的 WAV、MP3、M4A、OGG、FLAC 文件，能否解码取决于运行时。支持单声道和双声道，解码后合计最多 4000 万个采样值。拖动选择或输入起止时间，试听、裁切、删除、静音、增益、标准化、淡入淡出。撤销最多 24 步，长音频受内存上限约束。剪辑只保留在当前会话中，离开前请另存为 16 位 PCM WAV。导出拒绝覆盖同名文件。
- 设置页管理外观、动效、启动续读、字号行距、翻页、默认语音、播放音量、连续播放和合成采样率。无可用系统语音时仍可阅读、修改台本和编辑本地音频。

## 书库与升级

数据目录为 Windows 的 `%LOCALAPPDATA%/TingMoDesktop`、Linux 的 `$XDG_DATA_HOME/TingMoDesktop`（默认 `~/.local/share/TingMoDesktop`）、macOS 的 `~/Library/Application Support/TingMoDesktop`。书库与非敏感设置在 `library.sqlite`，本地语音缓存在 `speech/`，Electron 配置在 `studio/`。无云同步或 Android 备份互通。

**首次打开旧桌面库时自动升级至 SQLite schema 2。** 原分支的 0.1 客户端无法读取升级后的库。升级前请关闭旧客户端并备份整个数据目录，或先用 `-DataDir` 指向空目录体验。回滚时使用升级前的副本，保留新库以便恢复本次编辑。

## 结构与依赖

`desktop` 的独立 Gradle settings 不配置 Android 插件。只共享 Android importer 下的 `BookInput.kt`、`TextInput.kt`、`ChapterWriter.kt` 三个源文件；模型声明从原 `Import.kt` 原样拆出，没有复制 TXT 规则或修改正则。Android 的现有检查范围不变。桌面 SQLite 实现和 UI 位于 `desktop/src/main`；后续将逐步扩充共享核心，而不一次搬迁 Android 业务。

新界面位于 `ui/`。Electron 通过沙箱 preload 和受限 IPC 调用 `shell/`，文件选择与导出由主进程处理。私有 JVM 子进程通过标准输入输出调用 `DesktopApi`，无需启动 HTTP 服务。阅读器只接收转义过的单章纯文本，渲染和定位由 foliate-js 完成。音频处理用 Web Audio 和可独立测试的 PCM 函数。详见[维护交接](../docs/desktop-handoff.md)及[第三方声明](../THIRD_PARTY_NOTICES.md)。
