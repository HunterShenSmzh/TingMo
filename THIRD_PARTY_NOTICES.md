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

## 接口和设计参考

- [工程说明](docs/engineering.md)列出了 SonicVale 的章节处理思路和开源阅读的本地导入、阅读交互参考。
- [AudioCppHub 协议](docs/hub-protocol.md)说明了测试用模型字段的来源。测试数据只包含接口字段和取值约束。外部服务和模型由用户自行配置，使用时遵守对应服务及模型的条款。
- [播放间隔与响度](docs/pacing.md)记录了响度测量参考与听墨采用的参数。
- `app/src/test/resources/silence.mp3` 是供单元测试使用的静音片段。

## README 试听《两个铜子》

[50 秒试听](https://cdn.jsdelivr.net/gh/HunterShenSmzh/TingMo@1.7.0/docs/audio/two-coppers.mp3)使用原创故事，旁白和角色人声由 MossTTS 合成。配乐[《越过千峰》](docs/music-credits.md)、雨声、马蹄、马车、近场爆炸和石块坍塌声均由 OpenAI Sound 生成。试听适用[音频资源非商业许可](AUDIO-LICENSE.md)，不打入 APK。
