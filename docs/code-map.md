# 从哪里读代码

[文档目录](README.md) · [工程说明](engineering.md) · [构建应用](../README.md#从源码构建)

初次阅读可以先跟一条路径。想改页面，先看 [MainScreen](../app/src/main/java/cn/tingmo/app/ui/MainScreen.kt) 如何选择界面。想改配音，先看 [Studio.produce](../app/src/main/java/cn/tingmo/app/production/Studio.kt) 如何处理一章。想改阅读定位，先看 [PageText](../app/src/main/java/cn/tingmo/app/reader/PageText.kt) 如何对应原文与屏幕文字。

[书架与阅读](#书架与阅读) · [台本与制作](#台本与制作) · [语音服务与样音](#语音服务与样音) · [播放与沉浸音效](#播放与沉浸音效) · [导出与存储](#导出与存储) · [设置与用量](#设置与用量)

## 目录约定

应用代码位于 [app/src/main/java/cn/tingmo/app](../app/src/main/java/cn/tingmo/app/)。按功能分目录，Kotlin 包名统一为 `cn.tingmo.app`。同一目录中的文件通常一起改动。例如修改阅读菜单时，先看 `reader/ReadingMenu.kt`，再看 `reader/ReadingActions.kt` 中对应操作。

## 从一本书到一句配音

1. **打开应用**　[TingMo](../app/src/main/java/cn/tingmo/app/App.kt) 提供书库、设置与服务客户端。[MainActivity](../app/src/main/java/cn/tingmo/app/MainActivity.kt) 创建 [Reader](../app/src/main/java/cn/tingmo/app/Reader.kt)  作为页面的 ViewModel，[Privacy](../app/src/main/java/cn/tingmo/app/settings/Privacy.kt) 处理应用锁。书架见 [Books](../app/src/main/java/cn/tingmo/app/books/Books.kt)，单本书见 [BookDetails](../app/src/main/java/cn/tingmo/app/books/BookDetails.kt)。
2. **导入**　[Importer](../app/src/main/java/cn/tingmo/app/importer/Import.kt) 按文件类型创建 `BookInput`。[TextInput](../app/src/main/java/cn/tingmo/app/importer/TextInput.kt) 分块解码并识别 TXT 标题，[ChapterWriter](../app/src/main/java/cn/tingmo/app/importer/ChapterWriter.kt) 按原文顺序输出章节和长章小节。[EpubReader](../app/src/main/java/cn/tingmo/app/importer/EpubReader.kt) 解析 EPUB 目录、插图和脚注。[Library](../app/src/main/java/cn/tingmo/app/books/Library.kt) 保存书籍、章节、角色和台词。按功能划分的数据库操作还会以 `fun Library.` 扩展函数的形式出现。
3. **制作**　[GenerateService](../app/src/main/java/cn/tingmo/app/production/GenerateService.kt) 与 [Studio](../app/src/main/java/cn/tingmo/app/production/Studio.kt) 分别管理手动制作队列和单章处理。[ChapterMarking](../app/src/main/java/cn/tingmo/app/production/ChapterMarking.kt) 处理长章分批、上下文和断点续做。[Script](../app/src/main/java/cn/tingmo/app/script/Script.kt) 把原文拆为带编号和原文位置的 `Segment`。[ChapterDirector](../app/src/main/java/cn/tingmo/app/script/ChapterDirector.kt) 负责角色标记，[SpeakerReview](../app/src/main/java/cn/tingmo/app/script/SpeakerReview.kt) 复核有疑点的对白。标记回填后形成台词 `Cue`。
4. **选声与合成**　[VoiceCasting](../app/src/main/java/cn/tingmo/app/voices/VoiceCasting.kt) 处理 MOSS 选声与绑定。按书设置的语种由 [Translation](../app/src/main/java/cn/tingmo/app/script/Translation.kt) 在合成前处理。[AudioQueue](../app/src/main/java/cn/tingmo/app/production/AudioQueue.kt) 负责复用缓存、发送合成请求并保存音频。[RequestGate](../app/src/main/java/cn/tingmo/app/production/RequestGate.kt) 控制请求节奏。
5. **播放**　[ListenService](../app/src/main/java/cn/tingmo/app/playback/ListenService.kt) 播放已制作的音频。[EnginePlayer](../app/src/main/java/cn/tingmo/app/playback/EnginePlayer.kt) 处理系统语音与 HTTP 临时朗读。读听切换时，页面按原文位置定位，播放按时间定位。 开启自动合成后，[ListeningBuffer](../app/src/main/java/cn/tingmo/app/production/ListeningBuffer.kt) 会根据当前收听位置准备后续章节。

目录归档见 [FolderSeries](../app/src/main/java/cn/tingmo/app/books/FolderSeries.kt)。整书制作与连播共用的非正文规则见 [ChapterScope](../app/src/main/java/cn/tingmo/app/books/ChapterScope.kt)。

## 按任务查找

### 书架与阅读

| 要改的功能 | 先看源码 |
| --- | --- |
| 书架、导入与插图 | [ShelfImport](../app/src/main/java/cn/tingmo/app/books/ShelfImport.kt) · [ExtraDocuments](../app/src/main/java/cn/tingmo/app/importer/ExtraDocuments.kt) · [Art](../app/src/main/java/cn/tingmo/app/importer/Art.kt) |
| 封面拖动、系列文件夹与卷序 | [ShelfIcons](../app/src/main/java/cn/tingmo/app/books/ShelfIcons.kt) · [ShelfDrag](../app/src/main/java/cn/tingmo/app/books/ShelfDrag.kt) · [ShelfMotion](../app/src/main/java/cn/tingmo/app/books/ShelfMotion.kt) · [SeriesFolder](../app/src/main/java/cn/tingmo/app/books/SeriesFolder.kt) · [SeriesTransfer](../app/src/main/java/cn/tingmo/app/books/SeriesTransfer.kt) · [FolderPaging](../app/src/main/java/cn/tingmo/app/books/FolderPaging.kt) · [SeriesShelf](../app/src/main/java/cn/tingmo/app/books/SeriesShelf.kt) |
| 书籍详情与选章 | [BookDetails](../app/src/main/java/cn/tingmo/app/books/BookDetails.kt) · [BookDialogs](../app/src/main/java/cn/tingmo/app/books/BookDialogs.kt) · [ProductionConfirm](../app/src/main/java/cn/tingmo/app/production/ProductionConfirm.kt) |
| 阅读排版与翻页 | [ReadingScreen](../app/src/main/java/cn/tingmo/app/reader/ReadingScreen.kt) · [PageSurface](../app/src/main/java/cn/tingmo/app/reader/PageSurface.kt) · [ReadingPanel](../app/src/main/java/cn/tingmo/app/reader/ReadingPanel.kt) |
| 操作、菜单与定位 | [ReadingMenu](../app/src/main/java/cn/tingmo/app/reader/ReadingMenu.kt) · [ReadingActions](../app/src/main/java/cn/tingmo/app/reader/ReadingActions.kt) · [ReadingLayout](../app/src/main/java/cn/tingmo/app/reader/ReadingLayout.kt) |
| 播放器与阅读页听书控制 | [Player](../app/src/main/java/cn/tingmo/app/playback/Player.kt) · [ReadingPlayback](../app/src/main/java/cn/tingmo/app/reader/ReadingPlayback.kt) · [ListenService](../app/src/main/java/cn/tingmo/app/playback/ListenService.kt) |

### 台本与制作

| 要改的功能 | 先看源码 |
| --- | --- |
| 制作有声书与校对 | [WorkshopScreen](../app/src/main/java/cn/tingmo/app/production/WorkshopScreen.kt) · [WorkshopProduction](../app/src/main/java/cn/tingmo/app/production/WorkshopProduction.kt) · [Proofread](../app/src/main/java/cn/tingmo/app/production/Proofread.kt) · [Retakes](../app/src/main/java/cn/tingmo/app/production/Retakes.kt) |
| 原文直读与队列恢复 | [Production](../app/src/main/java/cn/tingmo/app/production/Production.kt) · [ChapterMarking](../app/src/main/java/cn/tingmo/app/production/ChapterMarking.kt) · [Studio](../app/src/main/java/cn/tingmo/app/production/Studio.kt) |
| 台本校对与逐句修改 | [ChapterScreen](../app/src/main/java/cn/tingmo/app/script/ChapterScreen.kt) · [CueEditor](../app/src/main/java/cn/tingmo/app/script/CueEditor.kt) · [CueReview](../app/src/main/java/cn/tingmo/app/script/CueReview.kt) |
| 语言模型、译稿与配音语言 | [ChatCompatibility](../app/src/main/java/cn/tingmo/app/script/ChatCompatibility.kt) · [ListeningLanguage](../app/src/main/java/cn/tingmo/app/script/ListeningLanguage.kt) · [Translation](../app/src/main/java/cn/tingmo/app/script/Translation.kt) |
| 角色、声音设计与重配 | [Cast](../app/src/main/java/cn/tingmo/app/voices/Cast.kt) · [ReviewedVoices](../app/src/main/java/cn/tingmo/app/voices/ReviewedVoices.kt) · [VoiceCasting](../app/src/main/java/cn/tingmo/app/voices/VoiceCasting.kt) · [VoiceDirector](../app/src/main/java/cn/tingmo/app/voices/VoiceDirector.kt) · [Revoice](../app/src/main/java/cn/tingmo/app/voices/Revoice.kt) |
| 语言模型和语音合成超时 | [ServiceSettings](../app/src/main/java/cn/tingmo/app/settings/ServiceSettings.kt) · [ModelTimeout](../app/src/main/java/cn/tingmo/app/speech/ModelTimeout.kt) · [BreezeHub](../app/src/main/java/cn/tingmo/app/speech/hub/BreezeHub.kt) |
| 息屏制作、网络恢复和暂停 | [GenerateService](../app/src/main/java/cn/tingmo/app/production/GenerateService.kt) · [BackgroundProduction](../app/src/main/java/cn/tingmo/app/production/BackgroundProduction.kt) · [ProductionRuntime](../app/src/main/java/cn/tingmo/app/production/ProductionRuntime.kt) · [ProductionNetwork](../app/src/main/java/cn/tingmo/app/production/ProductionNetwork.kt) |

### 语音服务与样音

| 要改的功能 | 先看源码 |
| --- | --- |
| 云端合成与自定义请求 | [SpeechProvider](../app/src/main/java/cn/tingmo/app/speech/SpeechProvider.kt) · [CustomSpeech](../app/src/main/java/cn/tingmo/app/speech/CustomSpeech.kt) · [Cloud](../app/src/main/java/cn/tingmo/app/speech/Cloud.kt) |
| MiMo 文字、朗读与角色制样 | [MiMoSpeech](../app/src/main/java/cn/tingmo/app/speech/MiMoSpeech.kt) · [MiMoUi](../app/src/main/java/cn/tingmo/app/settings/MiMoUi.kt) · [ChatCompatibility](../app/src/main/java/cn/tingmo/app/script/ChatCompatibility.kt) · [SampleSources](../app/src/main/java/cn/tingmo/app/speech/SampleSources.kt) |
| Fish Audio 选声与合成 | [FishApi](../app/src/main/java/cn/tingmo/app/speech/fish/FishApi.kt) · [FishSpeech](../app/src/main/java/cn/tingmo/app/speech/fish/FishSpeech.kt) · [FishUi](../app/src/main/java/cn/tingmo/app/speech/fish/FishUi.kt) |
| Fish Audio 自动设计与音色克隆 | [FishDesign](../app/src/main/java/cn/tingmo/app/speech/fish/FishDesign.kt) · [FishDesignUi](../app/src/main/java/cn/tingmo/app/speech/fish/FishDesignUi.kt) · [FishCloneUi](../app/src/main/java/cn/tingmo/app/speech/fish/FishCloneUi.kt) |
| Hub 自动选声、参考音与漏读修复 | [HubAutoVoices](../app/src/main/java/cn/tingmo/app/speech/hub/HubAutoVoices.kt) · [BreezeSession](../app/src/main/java/cn/tingmo/app/speech/hub/BreezeSession.kt) · [Retakes](../app/src/main/java/cn/tingmo/app/production/Retakes.kt) |
| 自定义 TTS 自动选声 | [CustomSpeech](../app/src/main/java/cn/tingmo/app/speech/CustomSpeech.kt) · [ReviewedVoices](../app/src/main/java/cn/tingmo/app/voices/ReviewedVoices.kt) |
| 独立制样、免费接口切换与样音复用 | [来源设置](../app/src/main/java/cn/tingmo/app/settings/SampleSourcePanel.kt) · [制样与转换](../app/src/main/java/cn/tingmo/app/speech/SampleSources.kt) · [自定义参考音](../app/src/main/java/cn/tingmo/app/speech/CustomReferences.kt) |
| AudioCppHub 的模型与传输 | [HubModels](../app/src/main/java/cn/tingmo/app/speech/hub/HubModels.kt) · [HubRequests](../app/src/main/java/cn/tingmo/app/speech/hub/HubRequests.kt) · [BreezeHub](../app/src/main/java/cn/tingmo/app/speech/hub/BreezeHub.kt) |
| 音频工具与结果保存 | [HubTools](../app/src/main/java/cn/tingmo/app/speech/hub/HubTools.kt) · [HubToolsTask](../app/src/main/java/cn/tingmo/app/speech/hub/HubToolsTask.kt) · [HubToolsOutput](../app/src/main/java/cn/tingmo/app/speech/hub/HubToolsOutput.kt) |

### 播放与沉浸音效

| 要改的功能 | 先看源码 |
| --- | --- |
| 停顿、响度与朗读跟随 | [Pacing](../app/src/main/java/cn/tingmo/app/playback/Pacing.kt) · [SpeechLevel](../app/src/main/java/cn/tingmo/app/playback/SpeechLevel.kt) · [PlayerFollow](../app/src/main/java/cn/tingmo/app/playback/PlayerFollow.kt) |
| 连播与跨卷自动合成 | [Continuity](../app/src/main/java/cn/tingmo/app/playback/Continuity.kt) · [ListenService](../app/src/main/java/cn/tingmo/app/playback/ListenService.kt) · [ListeningBuffer](../app/src/main/java/cn/tingmo/app/production/ListeningBuffer.kt) |
| 沉浸音效下载、导入与校验 | [ImmersionUi](../app/src/main/java/cn/tingmo/app/immersion/ImmersionUi.kt) · [SoundPacks](../app/src/main/java/cn/tingmo/app/immersion/SoundPacks.kt) · [Immersion](../app/src/main/java/cn/tingmo/app/immersion/Immersion.kt) |
| 旧章节补配与手动编排 | [ChapterSoundOffer](../app/src/main/java/cn/tingmo/app/immersion/ChapterSoundOffer.kt) · [ChapterSoundPlans](../app/src/main/java/cn/tingmo/app/immersion/ChapterSoundPlans.kt) · [TrackEventDialog](../app/src/main/java/cn/tingmo/app/production/TrackEventDialog.kt) |
| 素材筛选、跨章记忆和 AI 编排 | [SoundSelection](../app/src/main/java/cn/tingmo/app/immersion/SoundSelection.kt) · [SoundMemory](../app/src/main/java/cn/tingmo/app/immersion/SoundMemory.kt) · [SoundDirector](../app/src/main/java/cn/tingmo/app/immersion/SoundDirector.kt) |
| 音效编辑与分轨播放 | [WorkshopTracks](../app/src/main/java/cn/tingmo/app/production/WorkshopTracks.kt) · [ScenePlayback](../app/src/main/java/cn/tingmo/app/playback/ScenePlayback.kt) · [MusicLayer](../app/src/main/java/cn/tingmo/app/playback/MusicLayer.kt) |

### 导出与存储

| 要改的功能 | 先看源码 |
| --- | --- |
| 按章压缩与分享 | [Compression](../app/src/main/java/cn/tingmo/app/books/Compression.kt) · [Recording](../app/src/main/java/cn/tingmo/app/books/Recording.kt) · [ChapterMp3](../app/src/main/java/cn/tingmo/app/backup/ChapterMp3.kt) · [ChapterShare](../app/src/main/java/cn/tingmo/app/backup/ChapterShare.kt) |
| 每章自动转 MP3、统计页批量压缩 | [AutoMp3](../app/src/main/java/cn/tingmo/app/books/AutoMp3.kt) · [StorageDialog](../app/src/main/java/cn/tingmo/app/books/StorageDialog.kt) · [压缩流程](engineering.md#有声书导出) |
| 有声书混音 | [ExportMix](../app/src/main/java/cn/tingmo/app/backup/ExportMix.kt) · [MixWave](../app/src/main/java/cn/tingmo/app/backup/MixWave.kt) |
| 整书与系列导出 | [AudioEdition](../app/src/main/java/cn/tingmo/app/backup/AudioEdition.kt) · [M4b](../app/src/main/java/cn/tingmo/app/backup/M4b.kt) · [AacStream](../app/src/main/java/cn/tingmo/app/backup/AacStream.kt) · [Mp3Copies](../app/src/main/java/cn/tingmo/app/backup/Mp3Copies.kt) |
| 设置、隐私与备份 | [OptionsScreen](../app/src/main/java/cn/tingmo/app/settings/OptionsScreen.kt) · [ArchiveSettings](../app/src/main/java/cn/tingmo/app/backup/ArchiveSettings.kt) · [ArchiveData](../app/src/main/java/cn/tingmo/app/backup/ArchiveData.kt) |

### 设置与用量

| 要改的功能 | 先看源码 |
| --- | --- |
| 设置页与服务切换 | [OptionsScreen](../app/src/main/java/cn/tingmo/app/settings/OptionsScreen.kt) · [ServiceSettings](../app/src/main/java/cn/tingmo/app/settings/ServiceSettings.kt) · [CompatibleUi](../app/src/main/java/cn/tingmo/app/settings/CompatibleUi.kt) |
| 费用和统计 | [Billing](../app/src/main/java/cn/tingmo/app/usage/Billing.kt) · [Meter](../app/src/main/java/cn/tingmo/app/usage/Meter.kt) · [UsagePanel](../app/src/main/java/cn/tingmo/app/usage/UsagePanel.kt) |
| 首次启动与导出确认 | [UserAgreement](../app/src/main/java/cn/tingmo/app/ui/UserAgreement.kt) · [ExportConsent](../app/src/main/java/cn/tingmo/app/backup/ExportConsent.kt) |

## 排查一句台词

一行台词有三种位置。阅读页按原文字符定位，台本按句子编号引用，播放器按录音偏移定位。改动时先分清要保留哪一种位置。

- **文字显示不对**　从 [PageText](../app/src/main/java/cn/tingmo/app/reader/PageText.kt) 的显示文本与原文映射入手。排版变动后，书签仍要指向原文。
- **说话人不对**　从 [ChapterDirector](../app/src/main/java/cn/tingmo/app/script/ChapterDirector.kt) 的姓名与别名匹配，追到 [SpeakerReview](../app/src/main/java/cn/tingmo/app/script/SpeakerReview.kt) 的对白复核和 [CueReview](../app/src/main/java/cn/tingmo/app/script/CueReview.kt) 的人工校对。
- **显示正确但读音不对**　看 [SpeechTextFilter](../app/src/main/java/cn/tingmo/app/speech/SpeechTextFilter.kt) 处理过的朗读稿和 [AudioQueue](../app/src/main/java/cn/tingmo/app/production/AudioQueue.kt) 提交的请求。修改读音时保留原文和句子位置。
- **听到旧录音**　看[换声与录音复用](engineering.md#语音请求与扩展)，核对角色绑定、请求指纹和这一句当前引用的音频。
