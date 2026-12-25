# 从哪里读代码

初次阅读可以先跟一条路径。想改页面，先看 [MainScreen](../app/src/main/java/cn/tingmo/app/ui/MainScreen.kt) 如何选择界面。想改配音，先看 [Studio.produce](../app/src/main/java/cn/tingmo/app/production/Studio.kt) 如何处理一章。想改阅读定位，先看 [PageText](../app/src/main/java/cn/tingmo/app/reader/PageText.kt) 如何对应原文与屏幕文字。

## 目录约定

应用代码位于 [app/src/main/java/cn/tingmo/app](../app/src/main/java/cn/tingmo/app/)。按功能分目录，Kotlin 包名统一为 `cn.tingmo.app`。同一目录中的文件通常一起改动。例如修改阅读菜单时，先看 `reader/ReadingMenu.kt`，再看 `reader/ReadingActions.kt` 中对应操作。常规测试位于 [app/src/test/java/cn/tingmo/app](../app/src/test/java/cn/tingmo/app/)，目录与功能对应。

## 从一本书到一句配音

1. **打开应用**　[TingMo](../app/src/main/java/cn/tingmo/app/App.kt) 提供书库、设置与服务客户端。[MainActivity](../app/src/main/java/cn/tingmo/app/MainActivity.kt) 创建 [Reader](../app/src/main/java/cn/tingmo/app/Reader.kt) 这个 ViewModel，[Privacy](../app/src/main/java/cn/tingmo/app/settings/Privacy.kt) 处理应用锁。书架见 [Books](../app/src/main/java/cn/tingmo/app/books/Books.kt)，单本书见 [BookDetails](../app/src/main/java/cn/tingmo/app/books/BookDetails.kt)。
2. **导入**　[Importer](../app/src/main/java/cn/tingmo/app/importer/Import.kt) 把文件解析成 `Manuscript` 和章节列表。[EpubReader](../app/src/main/java/cn/tingmo/app/importer/EpubReader.kt) 解析 EPUB 目录、插图和脚注。[Library](../app/src/main/java/cn/tingmo/app/books/Library.kt) 保存书籍、章节、角色和台词。按功能划分的数据库操作还会以 `fun Library.` 扩展函数的形式出现。
3. **制作**　[GenerateService](../app/src/main/java/cn/tingmo/app/production/GenerateService.kt) 与 [Studio](../app/src/main/java/cn/tingmo/app/production/Studio.kt) 分别管理后台任务和单章处理。[ChapterMarking](../app/src/main/java/cn/tingmo/app/production/ChapterMarking.kt) 处理长章分批、上下文和断点续做。[Script](../app/src/main/java/cn/tingmo/app/script/Script.kt) 把原文拆为带编号和原文位置的 `Segment`。[ChapterDirector](../app/src/main/java/cn/tingmo/app/script/ChapterDirector.kt) 负责角色标记，[SpeakerReview](../app/src/main/java/cn/tingmo/app/script/SpeakerReview.kt) 复核有疑点的对白。标记回填后形成台词 `Cue`。
4. **选声与合成**　[VoiceCasting](../app/src/main/java/cn/tingmo/app/voices/VoiceCasting.kt) 处理 MOSS 选声与绑定。按书设置的语种由 [Translation](../app/src/main/java/cn/tingmo/app/script/Translation.kt) 在合成前处理。[AudioQueue](../app/src/main/java/cn/tingmo/app/production/AudioQueue.kt) 负责复用缓存、发送合成请求并保存音频。[RequestGate](../app/src/main/java/cn/tingmo/app/production/RequestGate.kt) 控制请求节奏。
5. **播放**　[ListenService](../app/src/main/java/cn/tingmo/app/playback/ListenService.kt) 播放已制作的音频。[EnginePlayer](../app/src/main/java/cn/tingmo/app/playback/EnginePlayer.kt) 处理系统语音与 HTTP 临时朗读。读听切换时，页面按原文位置定位，播放按时间定位。

## 按任务查找

| 要改的功能 | 先看源码 | 对应测试 |
| --- | --- | --- |
| 书架、导入与插图 | [ShelfImport](../app/src/main/java/cn/tingmo/app/books/ShelfImport.kt) · [ExtraDocuments](../app/src/main/java/cn/tingmo/app/importer/ExtraDocuments.kt) · [Art](../app/src/main/java/cn/tingmo/app/importer/Art.kt) | [ImportEdgeTest](../app/src/test/java/cn/tingmo/app/importer/ImportEdgeTest.kt) · [ArtTest](../app/src/test/java/cn/tingmo/app/importer/ArtTest.kt) |
| 书源规则与抓取 | [SourceRules](../app/src/main/java/cn/tingmo/app/sources/SourceRules.kt) · [SourceClient](../app/src/main/java/cn/tingmo/app/sources/SourceClient.kt) | [SourceTest](../app/src/test/java/cn/tingmo/app/sources/SourceTest.kt) |
| 阅读排版与翻页 | [ReadingScreen](../app/src/main/java/cn/tingmo/app/reader/ReadingScreen.kt) · [PageSurface](../app/src/main/java/cn/tingmo/app/reader/PageSurface.kt) · [ReadingPanel](../app/src/main/java/cn/tingmo/app/reader/ReadingPanel.kt) | [InteractiveReaderTest](../app/src/test/java/cn/tingmo/app/reader/InteractiveReaderTest.kt) |
| 角色、声音设计与重配 | [Cast](../app/src/main/java/cn/tingmo/app/voices/Cast.kt) · [VoiceDirector](../app/src/main/java/cn/tingmo/app/voices/VoiceDirector.kt) · [Revoice](../app/src/main/java/cn/tingmo/app/voices/Revoice.kt) | [VoiceCastingTest](../app/src/test/java/cn/tingmo/app/voices/VoiceCastingTest.kt) · [RevoiceTest](../app/src/test/java/cn/tingmo/app/voices/RevoiceTest.kt) |
| 语言模型、译稿与配音语言 | [ChatCompatibility](../app/src/main/java/cn/tingmo/app/script/ChatCompatibility.kt) · [ListeningLanguage](../app/src/main/java/cn/tingmo/app/script/ListeningLanguage.kt) · [Translation](../app/src/main/java/cn/tingmo/app/script/Translation.kt) | [CompatibleTest](../app/src/test/java/cn/tingmo/app/speech/CompatibleTest.kt) · [TranslationTest](../app/src/test/java/cn/tingmo/app/script/TranslationTest.kt) |
| 云端合成与自定义请求 | [SpeechProvider](../app/src/main/java/cn/tingmo/app/speech/SpeechProvider.kt) · [CustomSpeech](../app/src/main/java/cn/tingmo/app/speech/CustomSpeech.kt) · [Cloud](../app/src/main/java/cn/tingmo/app/speech/Cloud.kt) | [PipelineTest](../app/src/test/java/cn/tingmo/app/production/PipelineTest.kt) · [CompatibleTest](../app/src/test/java/cn/tingmo/app/speech/CompatibleTest.kt) |
| AudioCppHub 的模型与传输 | [HubModels](../app/src/main/java/cn/tingmo/app/speech/hub/HubModels.kt) · [HubRequests](../app/src/main/java/cn/tingmo/app/speech/hub/HubRequests.kt) · [BreezeHub](../app/src/main/java/cn/tingmo/app/speech/hub/BreezeHub.kt) | [HubModelsTest](../app/src/test/java/cn/tingmo/app/speech/hub/HubModelsTest.kt) · [HubTransportTest](../app/src/test/java/cn/tingmo/app/speech/hub/HubTransportTest.kt) |
| 停顿、响度与朗读跟随 | [Pacing](../app/src/main/java/cn/tingmo/app/playback/Pacing.kt) · [SpeechLevel](../app/src/main/java/cn/tingmo/app/playback/SpeechLevel.kt) · [PlayerFollow](../app/src/main/java/cn/tingmo/app/playback/PlayerFollow.kt) | [PacingTest](../app/src/test/java/cn/tingmo/app/playback/PacingTest.kt) · [SpeechLevelTest](../app/src/test/java/cn/tingmo/app/playback/SpeechLevelTest.kt) |
| 费用和统计 | [Billing](../app/src/main/java/cn/tingmo/app/usage/Billing.kt) · [Meter](../app/src/main/java/cn/tingmo/app/usage/Meter.kt) · [UsagePanel](../app/src/main/java/cn/tingmo/app/usage/UsagePanel.kt) | [BillingTest](../app/src/test/java/cn/tingmo/app/usage/BillingTest.kt) · [MeterTest](../app/src/test/java/cn/tingmo/app/usage/MeterTest.kt) |
| 设置、隐私与备份 | [OptionsScreen](../app/src/main/java/cn/tingmo/app/settings/OptionsScreen.kt) · [ArchiveSettings](../app/src/main/java/cn/tingmo/app/backup/ArchiveSettings.kt) · [ArchiveData](../app/src/main/java/cn/tingmo/app/backup/ArchiveData.kt) | [PrivacyTest](../app/src/test/java/cn/tingmo/app/settings/PrivacyTest.kt) · [ArchiveTest](../app/src/test/java/cn/tingmo/app/backup/ArchiveTest.kt) |
| 书籍详情与批量制作 | [BookDetails](../app/src/main/java/cn/tingmo/app/books/BookDetails.kt) · [BookDialogs](../app/src/main/java/cn/tingmo/app/books/BookDialogs.kt) · [ProductionConfirm](../app/src/main/java/cn/tingmo/app/production/ProductionConfirm.kt) | [BookToolsUiTest](../app/src/test/java/cn/tingmo/app/books/BookToolsUiTest.kt) · [ProductionTest](../app/src/test/java/cn/tingmo/app/production/ProductionTest.kt) |
| 操作、菜单与定位 | [ReadingMenu](../app/src/main/java/cn/tingmo/app/reader/ReadingMenu.kt) · [ReadingActions](../app/src/main/java/cn/tingmo/app/reader/ReadingActions.kt) · [ReadingLayout](../app/src/main/java/cn/tingmo/app/reader/ReadingLayout.kt) | [ReaderTest](../app/src/test/java/cn/tingmo/app/reader/ReaderTest.kt) · [InteractiveReaderTest](../app/src/test/java/cn/tingmo/app/reader/InteractiveReaderTest.kt) |
| 播放器与阅读页听书控制 | [Player](../app/src/main/java/cn/tingmo/app/playback/Player.kt) · [ReadingPlayback](../app/src/main/java/cn/tingmo/app/reader/ReadingPlayback.kt) · [ListenService](../app/src/main/java/cn/tingmo/app/playback/ListenService.kt) | [ScreenTest](../app/src/test/java/cn/tingmo/app/ui/ScreenTest.kt) · [PlaybackTest](../app/src/test/java/cn/tingmo/app/playback/PlaybackTest.kt) |
| 台本校对与逐句修改 | [ChapterScreen](../app/src/main/java/cn/tingmo/app/script/ChapterScreen.kt) · [CueEditor](../app/src/main/java/cn/tingmo/app/script/CueEditor.kt) · [CueReview](../app/src/main/java/cn/tingmo/app/script/CueReview.kt) | [SpeakerReviewTest](../app/src/test/java/cn/tingmo/app/script/SpeakerReviewTest.kt) · [DesignReviewTest](../app/src/test/java/cn/tingmo/app/ui/DesignReviewTest.kt) |
| 设置页与服务切换 | [OptionsScreen](../app/src/main/java/cn/tingmo/app/settings/OptionsScreen.kt) · [ServiceSettings](../app/src/main/java/cn/tingmo/app/settings/ServiceSettings.kt) · [CompatibleUi](../app/src/main/java/cn/tingmo/app/settings/CompatibleUi.kt) | [CompatibleUiTest](../app/src/test/java/cn/tingmo/app/settings/CompatibleUiTest.kt) · [BreezeUiTest](../app/src/test/java/cn/tingmo/app/speech/hub/BreezeUiTest.kt) |

## 从断点续做的测试入手

- [长章中断后继续标记](../app/src/test/java/cn/tingmo/app/production/StudioTest.kt) 的 `longChapterOverlapsResumeWithoutDuplicateCalls` 验证上文重叠、断点恢复和重复请求。
- [从本页补齐缺句](../app/src/test/java/cn/tingmo/app/production/PipelineTest.kt) 的 `pageListenReusesGapsAndKeepsEarlierLinesAndPausedBatch` 验证缓存复用、页前音频和暂停中的批量任务。

## 排查一句台词

如果阅读页文字正确、合成时却多读了标点，先用 [SpeechTextFilterTest](../app/src/test/java/cn/tingmo/app/speech/SpeechTextFilterTest.kt) 中的自写样例复现。依次检查分段边界、台词的原文位置、[朗读过滤](../app/src/main/java/cn/tingmo/app/speech/SpeechTextFilter.kt)和合成请求里的最终文本。直接更改书库原文会影响书签、选区和跟读定位。

[协议与数据处理细节](engineering.md) · [构建和测试](../CONTRIBUTING.md)
