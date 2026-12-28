# 听墨 PC · 暮色 0.2.1

Windows 桌面开发版。书架、阅读、制作、音频编辑和设置共用同一个窗口。空书架显示六本短篇样书，打开时才导入本机。版本号只标识开发快照，尚未提供安装包。见[分支状态与功能缺口](../README.md)。

## 音频编辑的当前边界

在「制作」选中台词后点「编辑音频」，可把该句送入波形编辑器。「制作本章」会把整章送入编辑器。也可以从「音频」直接打开独立文件。**当前只能另存 WAV，剪辑不会更新书内播放版本。** 已生成的单句录音按书内台词保存，修改台本或配音参数后可点击「重配本句」，失败保留旧录音；「恢复上一版」可切回前一个成功版本。单句试听与整章制作共用当前录音。播放器倍速只影响收听，设置里的合成语速影响语音生成。

下一步优先让用户从书内快速定位、剪辑和试听一段声音，保存后回到原处继续听。局部保调变速、插入或叠加音效也在规划中。详见[书内音频编辑设计与验收](../docs/desktop-audio-editing.md)。

## Windows 启动

需要 JDK 21、Node.js 22.12 或更高版本（本机验证用 24）、npm 和 Git。在仓库根目录用 PowerShell 运行。默认找 `JAVA_HOME` 或 Android Studio 的 JBR，也可以传 `-Jdk`。无需 Android SDK。

```powershell
.\start-desktop.ps1
.\start-desktop.ps1 -DataDir .\.local\preview
.\start-desktop.ps1 -Verify
```

第一条启动常用书库，第二条指定独立试用目录。第三条执行构建、JVM 测试、前端格式检查、音频单测和隔离窗口测试。首次运行需要联网下载 Gradle 9.3.0、Maven 和 npm 依赖、固定版本的 foliate-js 与 Electron 运行时。启动脚本将缓存放在仓库的 `.local/`，只在缺少 `desktop/node_modules` 时自动安装依赖。依赖锁发生变化时在 `desktop` 内用 `npm ci --ignore-scripts` 重建专用依赖目录。

## 分步开发

以下命令从仓库根目录开始，Windows 下使用 `.\gradlew.bat`。Electron 会从 `JAVA_HOME` 或 PATH 找到 Java。可在启动命令后追加 `--import=<TXT 或 EPUB 绝对路径>` 打开指定书籍。

```bash
./gradlew -p desktop test studioRuntime
cd desktop
npm ci --ignore-scripts
npm run check
npm test
npm run test:bridge
npm run test:ui
npm start -- --data-dir=../.local/preview
```

原有 `./gradlew -p desktop run` 仍启动经典 Compose 书库，适合验证旧界面。新界面由上面的脚本或 `npm start` 启动。两者都能读取本分支的桌面库，请避免同时操作同一目录。

## 随书切换的背景

- 在书架上悬停或用 Tab 聚焦一本书，顶部标题、背景和阅读按钮会随之切换。预览保留到选择另一本或按 Esc 返回。预览本身不会导入样书、写入进度或改变最近打开顺序。打开「减少动态效果」可关闭 500 毫秒的背景过渡。
- 选择「导入书籍」导入文字版 EPUB，自动读取书内封面。导入 TXT 时会尝试同目录的同名 JPG、JPEG、PNG，如 `海风.txt` 与 `海风.jpg`。已有 TXT 可带图重导，正文相同时保留进度。原图不必一直留在原位置。
- 有封面时，从图片提取主色，模糊延展为横幅。阅读和制作界面沿用较淡的书籍色彩。没有图时，按书名稳定选择灯塔、城市、森林、星空、古都或海洋插画。
- 右键点击书籍，或点击「听书」旁的图片按钮，可以预览并保存封面和独立横幅。选择 12 MiB 以内的 JPG 或 PNG，横幅建议为 3∶1。移除自选图会恢复原封面。使用「设置 → 外观与动效 → 背景主题」可固定一套插画，切回「跟随书籍封面」后按独立横幅、自选封面、原封面、内置插画的次序显示。

## 目前的功能

- 选择本地 TXT（64 MB 以内）；自动识别 UTF-8、含 BOM 的 UTF-16LE/BE 以及 GB18030，沿用 Android 的章节识别与长章节分段。
- 支持 64 MiB 以内的无 DRM 文字版 EPUB，导入标题、纯文字章节与封面。暂不展示 EPUB 原版式、章内插图和交互脚注，不支持 PDF 或纯图片书。
- 导入时将源文件复制至临时快照、解析成有序章节并在 SQLite 事务里写入。导入完成后不再依赖原文件。重复导入同一规范化正文不会重置进度。
- 阅读按章滚动或分页，支持目录搜索、书签、点击原文跳转和逐句高亮。使用 UTF-16 偏移逐章保存进度。左右键翻页或换句，Ctrl 加左右键换章，Esc 关闭侧栏或停止播放。
- 制作页按标点和引号区分旁白与对白，可编辑角色、音色、配音文本、语气和停顿，筛选待核对句。配音文本独立保存，不修改原文。支持单句试听、按句或整章生成音频。本机语音使用 Windows System.Speech 的已安装音色，情绪预设调整语速与音量。首次合成前时长为估算，合成后用真实音频更新波形。没有 AI 角色识别或付费模型调用。
- 音频页可接收合成结果，或打开不超过 64 MiB 的 WAV、MP3、M4A、OGG、FLAC 文件，能否解码取决于运行时。支持单声道和双声道，解码后合计最多 4000 万个采样值。拖动选择或输入起止时间，试听、裁切、删除、静音、增益、标准化、淡入淡出。撤销最多 24 步，长音频受内存上限约束。剪辑只保留在当前会话中，离开前请另存为 16 位 PCM WAV。导出拒绝覆盖同名文件。
- 设置页管理外观、动效、启动续读、字号行距、翻页、默认语音、播放音量、连续播放和合成采样率。无可用系统语音时仍可阅读、修改台本和编辑本地音频。

## 书库与升级

数据目录为 Windows 的 `%LOCALAPPDATA%/TingMoDesktop`、Linux 的 `$XDG_DATA_HOME/TingMoDesktop`（默认 `~/.local/share/TingMoDesktop`）、macOS 的 `~/Library/Application Support/TingMoDesktop`。书库与非敏感设置在 `library.sqlite`，本地语音临时缓存在 `speech/`，生效及历史录音按内容哈希保存于 `recordings/`，版本引用存 SQLite（schema 2 可选扩展表），Electron 配置在 `studio/`。当前保留录音文件，尚未实现孤立文件及历史版本空间回收；备份应包含整个数据目录。无云同步或 Android 备份互通。

**首次打开旧桌面库时自动升级至 SQLite schema 2。** 原分支的 0.1 客户端无法读取升级后的库。升级前请关闭旧客户端并备份整个数据目录，或先用 `-DataDir` 指向空目录体验。回滚时使用升级前的副本，保留新库以便恢复本次编辑。

## 结构与依赖

`desktop` 的独立 Gradle settings 不配置 Android 插件。与 Android importer 共享 `BookInput.kt`、`TextInput.kt`、`ChapterWriter.kt`、`EpubReader.kt`。桌面端的 `EpubSupport.kt` 适配读取上限、分段与外链过滤。桌面库通过可选的 `book_images` 表分别保存原始封面的本地缩放副本、自选封面和横幅。旧版 schema 2 客户端仍可打开书库。

新界面位于 `ui/`。Electron 通过沙箱 preload 和受限 IPC 调用 `shell/`，文件选择与导出由主进程处理。私有 JVM 子进程通过标准输入输出调用 `DesktopApi`，无需启动 HTTP 服务。阅读器只接收转义过的单章纯文本，渲染和定位由 foliate-js 完成。音频处理用 Web Audio 和可独立测试的 PCM 函数。详见[维护交接](../docs/desktop-handoff.md)及[第三方声明](../THIRD_PARTY_NOTICES.md)。
