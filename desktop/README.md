# 听墨 PC · 开发版

这是独立桌面工程，业务方向为有声书制作工作台。目前只有本地 TXT 书库、目录、正文浏览以及阅读位置记录，还没有台本分析、合成或播放能力；不是正式发行版。

## 运行

需要 JDK 21，使用仓库根目录的 Gradle 9.3.0 wrapper（无需配置 Android SDK）：

```bash
./gradlew -p desktop test
./gradlew -p desktop run
```

Windows PowerShell：

```powershell
.\gradlew.bat -p desktop test
.\gradlew.bat -p desktop run
```

Gradle 首次运行需要下载 Maven Central、Google Maven 及 Gradle Plugin Portal 的依赖。桌面独立使用 Kotlin 2.3.21、Compose Multiplatform 1.10.3，Android 工程继续使用原来的 Gradle 设置和 AGP。

## 目前的功能

- 选择本地 TXT（64 MB 以内）；自动识别 UTF-8、含 BOM 的 UTF-16LE/BE 以及 GB18030，沿用 Android 的章节识别与长章节分段。
- 导入时将源文件复制至临时快照、解析成有序章节并在 SQLite 事务里写入；导入完成后不再依赖原文件。重复导入同一规范化正文不会重置进度。
- 点击书籍及章节浏览；在正文点击或选择阅读位置后按「保存光标位置」，以 UTF-16 偏移保存（不是屏幕像素位置）。切换章节记录章节开始位置，重开书库恢复已打开书籍及已保存位置。
- 没有云端同步、模型/API 访问、Android 备份互通或迁移。

数据目录为 Windows 的 `%LOCALAPPDATA%/TingMoDesktop`、Linux 的 `$XDG_DATA_HOME/TingMoDesktop`（默认 `~/.local/share/TingMoDesktop`）、macOS 的 `~/Library/Application Support/TingMoDesktop`。这是桌面端独立 SQLite 库，**不是 Android 数据库格式**。

开发验证可使用隔离目录和自写样例：

```bash
./gradlew -p desktop run --args='--data-dir=/tmp/tingmo-preview --import=/tmp/sample.txt'
```

## 结构与依赖

`desktop` 的独立 Gradle settings 不配置 Android 插件。只共享 Android importer 下的 `BookInput.kt`、`TextInput.kt`、`ChapterWriter.kt` 三个源文件；模型声明从原 `Import.kt` 原样拆出，没有复制 TXT 规则或修改正则。Android 的现有检查范围不变。桌面 SQLite 实现和 UI 位于 `desktop/src/main`；后续将逐步扩充共享核心，而不一次搬迁 Android 业务。

Kotlin、Compose Multiplatform、kotlinx.coroutines、SQLite JDBC 的项目许可均为 Apache-2.0，SQLite 核心为 public domain。以各依赖发行包的实际 LICENSE/NOTICE 为准；发布原生包之前还须核对完整传递依赖及运行时声明。本仓库许可证保持不变。
