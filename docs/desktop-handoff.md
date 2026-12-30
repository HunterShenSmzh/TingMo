# 听墨 PC 0.4.0 · 桌面模块说明

桌面开发分支为 `dot/desktop`。Windows 入口、操作路径、数据目录和升级说明见[桌面指南](../desktop/README.md)。当前完成情况与功能缺口见[首页](../README.md)。

## 数据与接口

- [书库](../desktop/src/main/kotlin/cn/tingmo/desktop/Library.kt)管理导入、元数据、台本及录音引用。[BookJournal](../desktop/src/main/kotlin/cn/tingmo/desktop/BookJournal.kt)处理听书位置、制作锚点、历史、书摘和检索。`open` 的 read、listen、studio 和 peek 区分阅读、收听、制作与预览。批量处理用 compact 省去整书目录，导出用 readOnly 避免生成台本记录。
- [制作队列](../desktop/ui/production.mjs)保存范围和章节，重启后由用户续做，跳过已经有录音的台词。直读临时使用原文与单一音色。自动识别跳过已核对、已有录音或已改稿的台词，联网前核对所用服务和预估用量。
- [在线服务](../desktop/shell/services.cjs)负责请求、额度预留与凭据隔离。[书源](../desktop/shell/sources.cjs)使用独立规则文件和私有 JVM 通道。服务凭据与文件关联不进入书库、导出或书库备份。
- [录音层](../desktop/shell/recordings.cjs)按文件内容摘要保存 WAV 或可选 MP3。单句重配和剪辑在校验新文件后按原版本切换，当前及上一版引用按书、章、句隔离。原文锚点和试听速度不改变录音内容。独立文件或整章拼接只能另存。
- [按章导出](../desktop/shell/exporter.cjs)从已完成录音构建成品和时间表。[备份恢复](../desktop/shell/backup.cjs)复制一致的 SQLite 快照和引用中的音频，恢复到独立目录，文件通过校验后才发布可打开的书库。

## 台本与录音的对应关系

- [连续收听](../desktop/ui/continuity.mjs)按本书或系列保存范围和预估费用。每次付费操作前检查授权和当日上限。台本与译稿的批次调用复用[制作任务](../desktop/ui/production.mjs)中的处理函数。
- [短句合成](../desktop/shell/recording-group.cjs)先锁定同章连续句，写完音频文件后在同一事务中核对原版本、原台本并切换。服务返回错误后不能自动改成多次单句请求。
- [按句重配](../desktop/ui/retake-plan.mjs)核对录音原有的模式、服务范围、音色和语言。输入摘要只涵盖会影响发音的参数，早期录音无摘要时保留手动核对入口。角色和词典变化不会主动删除音频。
- [按章压缩](../desktop/shell/audio-compression.cjs)先生成并校验副本，切换前检查是否仍在播放或暂停。可丢弃的额外副本与转码待办保留在本机。导出 M4B 时每卷独立计算章节时间，系列索引另存全局累计时间。

## 验证

窗口测试按基础功能、封面联动、跨页面工作流顺序串行运行。用于测试的书籍、波形和封面在隔离目录中生成。

1. 从仓库根目录执行 `.\start-desktop.ps1 -Verify`。窗口测试创建独立目录，使用自写短文、程序生成的静音 WAV 和本机已安装音色，扬声器输出静音。没有系统语音时会显示 `SKIP no local narrator`，该次结果不能证明合成可用。
2. 检查 `desktop/build/reports/tests/test/index.html` 以及 `desktop/build/ui-test/` 中本轮生成的截图。文件选择和另存对话框在测试中返回隔离路径。上线前仍需人工核对原生选择器、实际听感、设备切换和不同屏幕缩放。测试目录、录音、个人数据和生成物都不提交。
3. 在新目录执行 `.\start-desktop.ps1 -DataDir .\.local\demo`，打开「雾港来信」，给一句对白改配音文字，指定本机角色音色后试听。制作本章，在音频页选区、淡出、撤销、重做并另存。关窗后再用相同目录启动，检查书签、角色、核对状态和续读。也可以直接打开「音频」编辑独立文件。
4. 如果修改分章或锚点，跑 `python -X utf8 -B tools/check_android_regex.py` 和对应 Android 回归。当前 Android 工作流不承担桌面发布职责。正式签名、上传安装包、发布 Release 和主线合并均需单独安排。

## 从哪里改

| 位置 | 职责与约束 |
| --- | --- |
| [ui/app.mjs](../desktop/ui/app.mjs)、[ui/shelf.mjs](../desktop/ui/shelf.mjs)、[ui/art.mjs](../desktop/ui/art.mjs) | 路由、设置、台本、书架和原创封面。页面切换或关闭时应等待台本与位置写入。保留深浅主题、减少动效和窄窗适配。 |
| [ui/settings-navigation.mjs](../desktop/ui/settings-navigation.mjs)、[ui/workspace.css](../desktop/ui/workspace.css) | 设置分类、窄窗导航、搜索与键盘焦点。新增服务卡片时同步检查关键词、命中高亮和回车定位。 |
| [ui/editor.mjs](../desktop/ui/editor.mjs)、[ui/audio-selection.mjs](../desktop/ui/audio-selection.mjs) | 波形与选区使用同一时间范围。拖动边界、方向键微调和输入秒数都要防止起止点交叉，并在试听前更新范围。 |
| [ui/visuals.mjs](../desktop/ui/visuals.mjs)、[ui/art-dialog.mjs](../desktop/ui/art-dialog.mjs)、[ui/landscapes.mjs](../desktop/ui/landscapes.mjs) | 预览和最近阅读分开管理。双画布叠化通过请求序号丢弃迟到图片，图片按需读取。固定主题只改变显示优先级。 |
| [BookImages.kt](../desktop/src/main/kotlin/cn/tingmo/desktop/BookImages.kt) | 从 EPUB 压缩包或 TXT 同名图片读取有界位图。图片经重采样存进可选的 book_images 表，原封面与两种自选图分开。打包时需要 java.desktop 和 jsoup。 |
| [ui/reader.mjs](../desktop/ui/reader.mjs) | 给 foliate-js 传单章及图注标记，显示净化和简繁转换要保留原文 UTF-16 偏移。检查主题重排、快速关闭、跨章跨卷和书签定位。 |
| [shell/main.cjs](../desktop/shell/main.cjs)、[shell/preload.cjs](../desktop/shell/preload.cjs) | 主进程提供受限本地协议、原生文件对话框和 JVM 私有管道。渲染进程没有 Node 权限。保留来源检查、纯文本转义和另存不覆盖的约束。 |
| [Kotlin 桌面模块](../desktop/src/main/kotlin/cn/tingmo/desktop) | `StudioBridge` 按行收发 JSON，`DesktopApi` 校验参数，`Library` 管理事务。首次打开章节才用 `DesktopCue` 生成台本。已保存的台词 ID 与原文起止位置必须稳定。 |
| [shell/narrator.cjs](../desktop/shell/narrator.cjs)、[ui/playback.mjs](../desktop/ui/playback.mjs) | Windows 语音进程从标准输入接收 JSON，正文不进入命令行。缓存键覆盖音色、实际文本、语速与音量。停顿在播放或拼接时处理。 |
| [ui/editor.mjs](../desktop/ui/editor.mjs)、[ui/pcm.mjs](../desktop/ui/pcm.mjs) | 波形和选区用秒，底层编辑用各声道相同的半开采样区间。保留原始缓冲区、撤销上限和未导出关闭提醒。长音频应先做分块处理再放宽限制。 |

- [批次计费](../desktop/ui/request-cost.mjs)按组预留额度，主进程[按请求收集用量](../desktop/shell/request-cost.cjs)。已写入账单的预留计入本批，收到回执后修正。无法获知提交结果时保留预留，不能靠自动重试推断是否收费。
- [服务配置换机](../desktop/shell/services-vault.cjs)单独校验配置、加密、验证口令和导入。只允许手动选择，拒绝引用文件和非本机凭据，普通快照继续排除服务凭据。迁入的配置须手动启用。

## 维护优先级

- **数据与恢复**。首次打开 v1 桌面库会在事务内升级到 v2。旧程序无法读取新版，回退要用升级前关闭程序后备份的整目录。继续迭代时保留迁移测试，优先增加剪辑工程保存与恢复、缓存大小和清理入口。用户设置以明文存储，禁止把服务凭据加入偏好。
- **长篇验证**。队列、自动合成与手动重配需各自确认授权，验证切换书籍、服务和预算后的恢复策略。服务提交结果不明时先核对服务商记录，避免重复扣费。
- 在 Windows x64 上执行 `.\start-desktop.ps1 -Package` 可生成[便携包](../desktop/README.md#便携包)。[打包脚本](../desktop/tools/package-win.ps1)校验并装入 JRE，[应用组装脚本](../desktop/tools/package-win.mjs)复制 Electron、阅读器资源和 `studioRuntime` 的依赖。[离线验收](../desktop/tests/package-win.e2e.mjs)使用解压后的程序。分发前复核[许可](../THIRD_PARTY_NOTICES.md)、签名、升级与回退。Compose 的 `createDistributable` 仅覆盖经典入口。
