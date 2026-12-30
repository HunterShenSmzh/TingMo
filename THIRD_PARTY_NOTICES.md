# 第三方组件与参考

[项目许可证](LICENSE)适用于听墨的原创代码和文档。沉浸音效包和试听音频适用独立的[音频资源非商业许可](AUDIO-LICENSE.md)。下列组件保留各自的声明。依赖版本以 [Android 构建文件](app/build.gradle.kts) 和 [根构建文件](build.gradle.kts) 为准。

## 构建与运行

| 组件 | 用途 | 许可或声明 |
| --- | --- | --- |
| [Gradle Wrapper](https://github.com/gradle/gradle) | 仓库附带的启动脚本和 Wrapper JAR | [Apache-2.0](licenses/Apache-2.0.txt)，保留上游文件声明 |
| [Kotlin](https://github.com/JetBrains/kotlin) 和 [Android Gradle Plugin](https://developer.android.com/build) | 编译与构建 | [Apache-2.0](licenses/Apache-2.0.txt) |
| [AndroidX](https://github.com/androidx/androidx)、[Media3](https://github.com/androidx/media) | Compose、Material、Activity、Lifecycle 和播放 | [Apache-2.0](licenses/Apache-2.0.txt) |
| [OkHttp](https://github.com/square/okhttp) | HTTP 客户端 | [Apache-2.0](licenses/Apache-2.0.txt) |
| [jsoup](https://jsoup.org/) | HTML、XML 与书源解析 | [MIT](licenses/jsoup-MIT.txt)，Jonathan Hedley |
| [jump3r 1.0.5](https://repo.maven.apache.org/maven2/de/sciss/jump3r/1.0.5/jump3r-1.0.5-sources.jar) | 离线 MP3 编码，LAME 的 Java 移植，未修改上游代码 | [LGPL-2.1-or-later](app/src/main/assets/LGPL-2.1.txt)，LAME Project、Ken Händel、Vadym Vikulin、Hanns Holger Rutz |

OkHttp 包内的 `publicsuffixes.gz` 根据 [Public Suffix List](https://publicsuffix.org/list/public_suffix_list.dat) 编译，其上游 NOTICE 指明该数据使用 [MPL 2.0](https://mozilla.org/MPL/2.0/)。

测试使用 AndroidX 测试组件、MockWebServer、[JUnit 4](https://github.com/junit-team/junit4)、[Robolectric](https://github.com/robolectric/robolectric) 和 [JSON-java](https://github.com/stleary/JSON-java)。构建时通过依赖仓库解析。分发二进制包前，应按实际构建的依赖版本一并核对传递依赖和声明。

## 桌面工作台

桌面版本由 [Gradle 配置](desktop/build.gradle.kts) 和 [npm 锁文件](desktop/package-lock.json) 固定。新增的本地依赖包括下列组件。

| 组件 | 用途 | 许可或声明 |
| --- | --- | --- |
| [Compose Multiplatform](https://github.com/JetBrains/compose-multiplatform)、[kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) | 经典窗口与测试 | Apache-2.0 |
| [SQLite JDBC](https://github.com/xerial/sqlite-jdbc) | 桌面书库 | Apache-2.0，SQLite 核心为 public domain |
| [jsoup 1.18.3](https://jsoup.org/) | 文档和静态书源解析 | [MIT](licenses/jsoup-MIT.txt)，Jonathan Hedley |
| [RE2/J 1.8](https://github.com/google/re2j/tree/re2j-1.8) | 净化规则和分章表达式 | [许可全文](licenses/RE2J-1.8.txt)与[上游声明](https://github.com/google/re2j/blob/re2j-1.8/LICENSE) |
| [ICU4J 76.1](https://github.com/unicode-org/icu/tree/release-76-1) | 简体、繁体阅读转换 | [Unicode-3.0 和附属数据声明](licenses/ICU-76.1.txt)，见[上游许可](https://github.com/unicode-org/icu/blob/release-76-1/LICENSE) |
| [OkHttp 4.12.0](https://github.com/square/okhttp)、[Okio 3.6.0](https://github.com/square/okio) | 桌面静态书源请求 | [Apache-2.0](licenses/Apache-2.0.txt)，OkHttp 内附的公共后缀列表见上文 |
| [JSON-java](https://github.com/stleary/JSON-java) | JVM 本地接口 | 20250107 版本 Maven 元数据声明 Public Domain |
| [Electron](https://github.com/electron/electron) | 桌面窗口、Chromium 与 Web Audio | MIT，分发时一并保留运行时自带的 LICENSE 和 LICENSES.chromium.html |
| [Eclipse Temurin 21.0.13.1+2](https://github.com/adoptium/temurin21-binaries/releases/tag/jdk-21.0.13.1%2B2) | Windows x64 便携包内的 JVM | OpenJDK GPLv2 + Classpath Exception，完整声明随运行时位于 `resources/jre/legal`，对应源码随同版发布提供 |
| [resedit](https://github.com/jet2jet/resedit-js) 与 [pe-library](https://github.com/jet2jet/pe-library-js) | 构建时写入 Windows 图标和版本信息 | MIT，仅构建时使用 |
| [Undici 7.30.5](https://github.com/nodejs/undici/tree/v7.30.5) | 模型请求超时与代理路由 | [MIT](https://github.com/nodejs/undici/blob/v7.30.5/LICENSE)，Matteo Collina and Undici contributors |
| [foliate-js](https://github.com/johnfactotum/foliate-js/tree/78914aef4466eb960965702401634c2cb348e9b1) | 阅读分页与定位 | [MIT](https://github.com/johnfactotum/foliate-js/blob/78914aef4466eb960965702401634c2cb348e9b1/LICENSE)，John Factotum |
| [Playwright Core](https://github.com/microsoft/playwright)、[Prettier](https://github.com/prettier/prettier) | 窗口测试与格式检查 | 分别为 Apache-2.0、MIT |

桌面样书与封面绘制代码为本项目原创。朗读调用 Windows 系统中已安装的音色，源码未捆绑音色或录音。发行前须按最终产物核对传递依赖、JVM、字体和系统语音的分发要求。

可选的录音压缩、沉浸混音导出和 MP3、AAC、M4B 转码调用本机单独安装的 [FFmpeg](https://ffmpeg.org/)，仓库不包含其二进制文件或编码器。

桌面端沿用[听墨用户协议](app/src/main/assets/user-agreement.txt)。外置沉浸音效包的各分包通过 `CREDITS.md` 标明素材来源。重新分发独立素材时应同时保留适用的许可和来源声明。

## 接口和设计参考

- [工程说明](docs/engineering.md)列出了 SonicVale 的章节处理思路和开源阅读的本地导入、阅读交互参考。
- [AudioCppHub 协议](docs/hub-protocol.md)说明了测试用模型字段的来源。测试数据只包含接口字段和取值约束。外部服务和模型由用户自行配置，使用时遵守对应服务及模型的条款。
- [播放间隔与响度](docs/pacing.md)记录了响度测量参考与听墨采用的参数。
- `app/src/test/resources/silence.mp3` 是供单元测试使用的静音片段。
