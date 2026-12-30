# 参与开发

先看[源码导航](docs/code-map.md)，按功能找到入口和测试。接口与数据处理细节见[工程说明](docs/engineering.md)。应用入口和各功能模块位于 `app/src/main/java/cn/tingmo/app/`，测试与其使用相同的包名。请保持提交聚焦，说明用户会看到的变化、验证方法和未覆盖的情况。

## 源码与格式

按功能选择源码目录，测试放在对应的测试目录。项目使用同一个 Kotlin 包 `cn.tingmo.app`，文件路径与声明的包名可以不同。以类名、函数名或[源码导航](docs/code-map.md)查找代码。阅读、合成和备份共用原文位置与台词编号，变更分段时请同时检查定位和缓存复用。

Kotlin 代码使用 [ktfmt](https://github.com/facebook/ktfmt) 0.64 的 `--kotlinlang-style`，缩进 4 个空格。若已下载独立的带依赖 JAR，可在仓库根目录检查格式，将下面的 JAR 路径替换为本地路径。去掉 `--dry-run --set-exit-if-changed` 会直接格式化文件。构建与运行应用无需安装格式化器。

```sh
java -jar ktfmt-0.64-with-dependencies.jar --kotlinlang-style --dry-run --set-exit-if-changed app/src
```

## 开发检查

开发环境见 [README](README.md)。使用仓库自带的 Gradle Wrapper。以下命令在 Windows 下将 `./gradlew` 换为 `.\gradlew.bat`。

```sh
# 编译应用
./gradlew :app:compileDebugKotlin

# 按类筛选测试，可重复使用 --tests
./gradlew :app:testDebugUnitTest --tests 'cn.tingmo.app.EngineTest' --tests 'cn.tingmo.app.SourceTest'

# 本地完整检查
./gradlew :app:testDebugUnitTest :app:lintDebug
```

默认测试使用构造文本、协议样本和回环模拟服务，无需启动语音模型或调用付费 API。首次运行 Robolectric 需要下载 Android 测试运行时。测试报告在 `app/build/reports/tests/testDebugUnitTest/index.html`。界面测试生成的截图保存在 `app/build/reports/screens/`。

Windows 可选用 PowerShell 7 的 `./build-local.ps1`。默认只编译，`-Tests "*FirstTest,*EngineTest"` 运行指定测试，`-Full` 运行全量测试、Lint 并构建调试包。脚本将本地缓存放在 `.local/`。可用 `python tools/check_android_regex.py` 在 Windows 10/11 的 ICU 上检查正则兼容性。

## 自选整书检查

仅在需要时，在当前终端把环境变量 `TINGMO_NOVEL` 指向一本有权使用的本地书。加入下列 Gradle 属性才会编译 `app/src/corpusTest/`。这项检查在本地验证分段、语音请求文本与下划线位置，不调用实际服务。没有提供路径时测试会跳过。

```sh
./gradlew :app:testDebugUnitTest -PtingmoCorpus=true --tests cn.tingmo.app.NovelPunctuationTest --rerun
```

## 提交前

- 变更解析规则或接口时，附最小的自写文本或模拟响应。新增服务请同时验证请求、错误处理和[费用记录](docs/计费.md)。
- 不上传密钥、真实书籍、私人录音、设备信息、账号截图、数据库、签名文件或完整请求日志。请检查暂存区，尤其是新文件。
- [沉浸音效包](docs/immersion.md#维护资源包)作为独立发布附件，勿放进源码或 APK。修改素材或授权说明后，重新核对整包摘要、分包索引、[音频资源许可](AUDIO-LICENSE.md)和[安装指南](docs/guide.md#安装沉浸音效包)。
- 界面改动可以用虚构书名和角色展示。安全问题按[安全反馈指引](SECURITY.md)处理。
- 提交的原创贡献按项目的 [No Claude Copyleft 1.1（听墨）](LICENSE) 许可。分发修改版时保留许可和[用户协议](app/src/main/assets/user-agreement.txt)，在使用前明确提示有声书制作仅限非商业用途。引入第三方材料时说明来源和许可，并更新[第三方说明](THIRD_PARTY_NOTICES.md)。

## 签名

`assembleDebug` 和 Windows 脚本的 `-Preview` 都使用本地调试签名。默认 Release 构建没有设置正式签名。发布时请使用独立保管的签名密钥，并保留对应版本的完整源码和构建说明。

官方 APK 构建时用 `-PtingmoSoundBase` 指定同一版 GitHub Release 的 HTTPS 附件目录，地址中不要包含文件名或凭据。默认自行构建时留空，用户可以手动导入。发布时核对 APK 签名和资源包校验值，并分别验证应用内下载与手动导入。
