# Dot 维护交接 · 听墨 PC 0.2.1

开发分支为 `dot/desktop`。这次迭代从 `286e76d` 接续，目标是让用户在 Windows 上从 TXT 一路做到可编辑、可另存的本地章节音频。Android 源码、主线、发布标签和签名流程保持原样。使用说明和环境要求见 [desktop/README.md](../desktop/README.md)。

## 12/28 逐句录音版本接续

新界面不变，录音层 `shell/recordings.cjs` 将经过校验的单声道 PCM WAV 按 SHA-256 保存为不可变文件，`Library` 的 schema-2 可选表按书/章/台词绑定当前与上一版。`speakCue` 供试听与整章制作共用；`retakeCue` 重新生成，成功后才切换引用；`restoreCue` 恢复上一版。录音缓存与持久文件分离，失败保留已有版本，重复内容文件可复用但引用隔离。没有实现一般音频剪辑回写或历史文件清理。

验证：前端格式检查、8 项 Node 单测、使用 Kotlin 2.3.21 编译真实非 Compose JVM 源码和 14 项 JUnit 测试、`npm run test:bridge`（实际 StudioBridge 子进程与 SQLite、模拟合成、重启、跨书隔离/失败/回退）均通过。Gradle 插件仓库在云环境不可达，因此未完成标准 Gradle 全量构建和 Compose 测试；Linux Electron 已下载，但启动时系统 socket 操作被拒，无法运行窗口测试。Windows 原生 Electron UI 和系统语音交互需重新验收。

下一阶段优先复用主线可复用的语音服务协议和计费规则，保留本机语音；随后多角色 AI 台本、整书队列、断点及导出。下面的书内精修设计继续保留，等生产闭环基础就绪补齐。不要为增加服务而改变当前录音版本语义；非 WAV 需建立经过验证的解码/标准化路径。

## 下一项任务　书内单句剪辑

先读[书内音频编辑设计](desktop-audio-editing.md)。第一项交付从「制作 → 编辑音频」开始。剪掉一句中的多余停顿，带前后文试听，点「应用到本书」，回到原句继续听。重启后播放和整章导出都应保留改动，并且能恢复原音。保留独立文件编辑和另存 WAV。

建议按以下顺序改动。

1. 在 `playback.mjs` 的 `produce(single)` 到 `editor.load` 之间补传书籍、章节、台词和源录音版本，记录人声与句后停顿的真实采样边界。保持从本地文件打开时不绑定书籍。
2. 让 `editor.mjs` 管理选段和前后文试听，复用 `pcm.mjs`。通过 `DesktopApi` 和 `Library` 按书保存编辑版本，保留原始语音缓存。让逐句播放和整章拼接读取同一生效版本。
3. 补齐回退、写入失败、重启、共享缓存隔离和导出一致性测试。随后增加从播放头进入、多句选段、局部保调变速和独立音效轨。更新[首页状态表](../README.md)时只标记已实际验收的能力。

## 接手时先跑一遍

0.2.1 在 `5d05135` 上增加封面联动。重点回归书架悬停、快速切换、右键自选图、固定主题、恢复原图和重新启动。在 `desktop/` 运行 `npm run test:ui` 时自动串行执行基础窗口与封面两套测试。测试使用原创样书和程序绘制的封面，禁止将私人书库提交到 Git 或上传为测试附件。

1. 从仓库根目录执行 `.\start-desktop.ps1 -Verify`。窗口测试创建独立目录，使用自写短文、程序生成的静音 WAV 和本机已安装音色，扬声器输出静音。没有系统语音时会显示 `SKIP no local narrator`，该次结果不能证明合成可用。
2. 检查 `desktop/build/reports/tests/test/index.html` 以及 `desktop/build/ui-test/` 中本轮生成的截图。文件选择和另存对话框在测试中返回隔离路径。上线前仍需人工核对原生选择器、实际听感、设备切换和不同屏幕缩放。测试目录、录音、个人数据和生成物都不提交。
3. 在新目录执行 `.\start-desktop.ps1 -DataDir .\.local\demo`，打开「雾港来信」，给一句对白改配音文字，指定本机角色音色后试听。制作本章，在音频页选区、淡出、撤销、重做并另存。关窗后再用相同目录启动，检查书签、角色、核对状态和续读。也可以直接打开「音频」编辑独立文件。
4. 如果修改分章或锚点，跑 `python -X utf8 -B tools/check_android_regex.py` 和对应 Android 回归。当前 Android 工作流不承担桌面发布职责。正式签名、上传安装包、发布 Release 和主线合并均需单独安排。

## 从哪里改

| 位置 | 职责与约束 |
| --- | --- |
| [ui/app.mjs](../desktop/ui/app.mjs)、[ui/shelf.mjs](../desktop/ui/shelf.mjs)、[ui/art.mjs](../desktop/ui/art.mjs) | 路由、设置、台本、书架和原创封面。页面切换或关闭时应等待台本与位置写入。保留深浅主题、减少动效和窄窗适配。 |
| [ui/visuals.mjs](../desktop/ui/visuals.mjs)、[ui/art-dialog.mjs](../desktop/ui/art-dialog.mjs)、[ui/landscapes.mjs](../desktop/ui/landscapes.mjs) | 预览和最近阅读分开管理。双画布叠化通过请求序号丢弃迟到图片，图片按需读取。固定主题只改变显示优先级。 |
| [BookImages.kt](../desktop/src/main/kotlin/cn/tingmo/desktop/BookImages.kt) | 从 EPUB 压缩包或 TXT 同名图片读取有界位图。图片经重采样存进可选的 book_images 表，原封面与两种自选图分开。打包时需要 java.desktop 和 jsoup。 |
| [ui/reader.mjs](../desktop/ui/reader.mjs) | 给 foliate-js 传单章纯文本。正文、书签和台词共用原文 UTF-16 偏移，调整字号、翻页或改配音文本不能重置位置。升级阅读引擎要同步检查主进程资源白名单、滚动和分页定位。 |
| [shell/main.cjs](../desktop/shell/main.cjs)、[shell/preload.cjs](../desktop/shell/preload.cjs) | 主进程提供受限本地协议、原生文件对话框和 JVM 私有管道。渲染进程没有 Node 权限。保留来源检查、纯文本转义和另存不覆盖的约束。 |
| [Kotlin 桌面模块](../desktop/src/main/kotlin/cn/tingmo/desktop) | `StudioBridge` 按行收发 JSON，`DesktopApi` 校验参数，`Library` 管理事务。首次打开章节才用 `DesktopCue` 生成台本。已保存的台词 ID 与原文起止位置必须稳定。 |
| [shell/narrator.cjs](../desktop/shell/narrator.cjs)、[ui/playback.mjs](../desktop/ui/playback.mjs) | Windows 语音进程从标准输入接收 JSON，正文不进入命令行。缓存键覆盖音色、实际文本、语速与音量。停顿在播放或拼接时处理。 |
| [ui/editor.mjs](../desktop/ui/editor.mjs)、[ui/pcm.mjs](../desktop/ui/pcm.mjs) | 波形和选区用秒，底层编辑用各声道相同的半开采样区间。保留原始缓冲区、撤销上限和未导出关闭提醒。长音频应先做分块处理再放宽限制。 |

## 维护优先级

- **数据与恢复**。首次打开 v1 桌面库会在事务内升级到 v2。旧程序无法读取新版，回退要用升级前关闭程序后备份的整目录。继续迭代时保留迁移测试，优先增加剪辑工程保存与恢复、缓存大小和清理入口。用户设置以明文存储，禁止把服务凭据加入偏好。
- **生产能力**。书内编辑可以先用现有 Windows 本机语音实现。后续再抽出可替换的语音提供方接口，保留 Windows 离线实现。用模拟服务验证限流、超时、取消、重试、费用与断点续作，再接真实服务。当前按引号区分旁白和对白，具体角色由用户指派。
- **发行**。在原生 Windows 上检查大书性能、不同缩放、离线安装与升级回退。打包需同时包含 Electron、阅读器资源、JVM 运行时和 `studioRuntime` 的依赖，复核[许可](../THIRD_PARTY_NOTICES.md)。现有 Compose 的 `createDistributable` 仅覆盖经典入口。EPUB 原版式与章内插图、MP3/M4B 输出、Android 备份互通和跨平台语音仍待实现。
