# 第三方组件与参考

[项目许可证](LICENSE)适用于听墨的原创代码和文档。沉浸音效包和试听音频适用独立的[音频资源非商业许可](AUDIO-LICENSE.md)。下列组件保留各自的声明。依赖版本以 [Android 构建文件](app/build.gradle.kts) 和 [根构建文件](build.gradle.kts) 为准。

## 构建与运行

| 组件 | 用途 | 许可或声明 |
| --- | --- | --- |
| [Kotlin](https://github.com/JetBrains/kotlin) 和 [Android Gradle Plugin](https://developer.android.com/build) | 编译与构建 | [Apache-2.0](licenses/Apache-2.0.txt) |
| [AndroidX](https://github.com/androidx/androidx)、[Media3](https://github.com/androidx/media) | Compose、Material、Activity、Lifecycle 和播放 | [Apache-2.0](licenses/Apache-2.0.txt) |
| [OkHttp](https://github.com/square/okhttp) | HTTP 客户端 | [Apache-2.0](licenses/Apache-2.0.txt) |
| [ZXing Core 3.6.0](https://github.com/zxing/zxing) | 本机二维码识别 | [Apache-2.0](licenses/Apache-2.0.txt)，ZXing authors |
| [ZXing Android Embedded 4.3.0](https://github.com/journeyapps/zxing-android-embedded) | 相机预览和扫码 | [Apache-2.0](licenses/Apache-2.0.txt)，ZXing authors、Journey Mobile |
| [RE2/J 1.8](https://github.com/google/re2j) | 正则表达式匹配 | [Go 许可](licenses/re2j-LICENSE.txt) |
| [jsoup](https://jsoup.org/) | HTML 和 XML 解析 | [MIT](licenses/jsoup-MIT.txt)，Jonathan Hedley |
| [jump3r 1.0.5](https://repo.maven.apache.org/maven2/de/sciss/jump3r/1.0.5/jump3r-1.0.5-sources.jar) | 离线 MP3 编码，LAME 的 Java 移植，未修改上游代码 | [LGPL-2.1-or-later](app/src/main/assets/LGPL-2.1.txt)，LAME Project、Ken Händel、Vadym Vikulin、Hanns Holger Rutz |

OkHttp 包内的 `publicsuffixes.gz` 根据 [Public Suffix List](https://publicsuffix.org/list/public_suffix_list.dat) 编译，其上游 NOTICE 指明该数据使用 [MPL 2.0](https://mozilla.org/MPL/2.0/)。

## 设计参考

章节处理与角色分配参考 [SonicVale](https://github.com/xcLee001/SonicVale)。本地 TXT、EPUB 导入和阅读交互参考开源阅读。响度处理参考 [ITU-R BS.1770-5](https://www.itu.int/rec/R-REC-BS.1770-5-202311-I/en)。

## 试听与音效素材

[《两个铜子》](docs/audio/two-coppers.mp3)为原创故事，旁白和角色人声由 MossTTS 合成。配乐《越过千峰》、雨声、马蹄和马车等音效由 OpenAI Sound 生成。

[沉浸音效包](docs/immersion.md)中的声音包括 OpenAI Sound 生成的配乐和音效、程序拟音与分层混音。各分包的 `CREDITS.md` 列出逐项来源。试听音频和资源包均适用[音频资源非商业许可](AUDIO-LICENSE.md)。
