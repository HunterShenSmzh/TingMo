# 桌面版场景与验收

听墨桌面版 0.4.0 的对照版本是 [Android 1.7.0](https://github.com/HunterShenSmzh/TingMo/tree/1.7.0)。操作依据为[使用指南](https://github.com/HunterShenSmzh/TingMo/blob/1.7.0/docs/guide.md)、[阅读与书库](https://github.com/HunterShenSmzh/TingMo/blob/1.7.0/docs/reader.md)和[自动选声](https://github.com/HunterShenSmzh/TingMo/blob/1.7.0/docs/automatic-casting.md)。下表列出功能验收入口。桌面版的独立音频剪辑另见[书内音频编辑](desktop-audio-editing.md)。

## 从一本新书到可交付的音频

本轮同步参照 [1.7.0 沉浸音效说明](https://github.com/HunterShenSmzh/TingMo/blob/1.7.0/docs/immersion.md)。桌面操作见[沉浸音效与编排](../desktop/README.md#沉浸音效与编排)。

| 场景 | 桌面操作和通过条件 | 对应测试 |
| --- | --- | --- |
| 资源包 | 识别 v1、v2 和官方分包，校验失败保留原库，移除素材不删除编排 | sound-packs、sound-workshop、data-location |
| 自动编排 | 本机匹配过滤假设与对白，AI 只发送当前章和有关候选，计入费用上限，关闭 AI 不丢手改 | sound-plan、services-sound、sound-workshop、chapter-production |
| 手动与播放 | 按字定位、时间微调、试听、改删和恢复自动，播放中切换纯人声，重开保留记录 | sound.e2e、SoundPlanTest |
| 交付 | 首次使用与每次导出分别确认，默认人声，选轨混音不改原文件，字幕与人声同步 | export-mix、sound.e2e、workflows |
| 超时 | 语音与文字分别保存，Hub 排队和推理合计超时，跨设备设置导入仍须重新核对 | services-timeout、services.e2e、SoundPlanTest |
| 台本截断 | 明确截断或只返回从头连续的部分标注时缩小后续批次，最多重试三次。核对已保存的台词没有重复或缺漏。拒绝与断网不触发缩批 | script-context、services |
| MiMo 长句 | 仅在明确返回长度上限时拆短，保留音色与语气，检查每段的费用上限。全部成功后合成一条完整录音 | services-reading |
| 加入本地书架 | 选目录、拖入或粘贴，复扫相同正文不会重复入库。移出时只删除书库副本，可清理独占录音，保留原文件和共用录音。迁移位置后书架与音频仍可用。 | shelf-folders、shelf-groups、shelf-originals、data-location、workflows |
| 系列与追更 | 改系列名后验证角色和卷序。解散后保留每卷内容。按书源更新时检查新章、重排章节、进度和已有录音。 | shelf-series、SeriesStateTest、sources-update、sources-progress |
| 阅读与书摘 | 搜索命中词、选中原文建笔记、编辑与删除。分别切换滚动、单页、双页和深色，检查跨章定位、插图和读听位置。 | reader-find、reader-style、reader-strip、reader-art、ReadingLengthsTest |
| 临时朗读与试配 | 临时朗读能逐句跳转，录音不会写入书内。试配只做选段，正式配音复用已有结果。直读不分析角色或调用翻译。 | player-temporary、player-sample、production-mode |
| 连续收听 | 关闭跟随查阅另一章，再跳回正在播的句子。检验现成录音衔接、制作中等待、队列末尾、定时和跨卷累计费用。 | player-features、player-listening、player-route、player-next、continuity |
| 配置服务 | 保存 MOSS 后即可搜索账号下的公用与私有音色。Fish 可检查权限、选择旁白和折算单价。更换服务时检查保存的选项、账号隔离及失效绑定。 | services、services-moss-save、services-moss-catalogue、services-fish-connect、services-fish-rates、services-mobile |
| 给角色选声 | 从角色面板新建或选择朗读模型，核对本卷音色、首选和备用制样。确认前不提交需要付费的设计、注册或克隆。切回原模型要重新核对。 | services-reader、services-routes、services-sample-routes、services-hub、cast-library |
| 台本与译稿 | 检查长章分批上下文、术语、角色、建议复核、停顿和读音。换角色或原文后复核译稿，重跑保留手改稿与已有录音。 | script-context、services-directions、translation-draft、script-review、script-desk |
| 批量制作 | 检查整书与自选章节、非正文、单批上限、逐章调序、暂停和续做。明确限流按服务策略重试，结果未知时不自动重发。 | batch-plan、production-groups、production-monitor、services-limit、services-usage |
| 听到一句需要修改 | 制作页选择原句，编辑音频并应用到本书，重开后核对当前录音、上一版、导出效果和撤销。 | studio、recording-bridge、recording-native、edit-effects、retake-plan |
| 节省空间与交付 | 按书、按章选择，先生成 MP3 副本，再检查是否换用。验证整章、整本、系列 ZIP、字幕、M4B 分册及输出定位。 | audio-compression、audio-maintenance、exporter、result-actions |
| 核对时间和账单 | 切换日期与累计，按书名、作者、服务和模型筛选。历史累计值扣除逐日记录，迁入费用不占今天额度。 | stats-history、stats-period、AndroidShelfStateTest、services-rates |
| 换机与隐私 | 手机备份可仅迁偏好或带书库。先恢复到新位置，再检查书架、台本和录音。桌面凭据另存加密文件，解锁前不能访问书库。 | backup-android、backup-bridge、backup-settings、services-vault、privacy |

## 复验

关闭占用构建目录的开发窗口。在仓库根目录按[桌面指南](../desktop/README.md)准备 JDK、Node.js 和依赖。若本机已有可用的 FFmpeg，可一并开启实际转码验证。

```powershell
$env:TINGMO_TEST_FFMPEG = '1'
.\start-desktop.ps1 -Verify
```

测试文件位于 [desktop/tests](../desktop/tests) 和 [JVM 测试目录](../desktop/src/test/kotlin/cn/tingmo/desktop)。窗口测试使用临时书库、原创短文与自造音频。服务模拟覆盖异常响应、拒绝授权、限流和余额边界，运行它们无需在线账号。

## Windows 上的差异和复核范围

- 阅读常亮、后台制作和暂停使用桌面窗口、系统媒体键与托盘。Windows Hello、息屏唤醒和媒体键的实际效果受系统与设备影响。
- 导出后可以打开文件所在位置，或在 Windows 上复制文件到剪贴板后粘贴分享。用户自行选择接收方。软件更新只打开项目发布页。
- 桌面恢复使用独立目录。Android 备份中的原始密钥、设备授权、接口地址及模板不直接启用。换机需要重新关联密钥文件或单独导入桌面加密配置。
- 模拟服务能验证请求、选择和账单逻辑。付费制样、私有音色删除、不同档位的接口权限、局域网 Hub、超大归档与硬件相关行为需要对应环境验证。
- Windows x64 [便携包](../desktop/README.md#便携包)提供未签名 ZIP。打包时运行 `package-win.e2e.mjs` 验证解压后的离线启动与书库持久化。签名安装和跨版本升级尚待验证。
