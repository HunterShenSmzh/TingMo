# 工程说明

[文档目录](README.md) · [源码导航](code-map.md) · [使用指南](guide.md)

按功能定位实现和数据约定。第一次读代码时，可以先看[从一本书到一句配音](code-map.md#从一本书到一句配音)。

| 关注点 | 相关实现 |
| --- | --- |
| 书库与定位 | [分章和范围](#目录和听书范围) · [书架](#书架和系列文件夹) · [跨页拖动](#跨页拖动与系列归属) · [进度](#阅读与收听进度) · [书签](#阅读和书签) |
| 台本与角色 | [原文和标记](#原文和标记分离) · [增量分析](#增量分析与标记) · [角色识别](#角色识别与异常恢复) · [角色继承](#系列角色与读音) · [校对与选声](#校对与自动选声) |
| 后台制作 | [息屏与联网](#息屏制作) · [队列模式](#制作范围与任务队列) · [请求与缓存](#语音请求与扩展) · [私有音色](#私有音色与试听) |
| 音频与存储 | [录音复用](#句中连读与录音复用) · [流式合成](#合并流式和私有音色) · [沉浸音效](#沉浸音效) · [录音质检](#录音质检) · [导出](#有声书导出) · [备份与用量](#备份录音历史与费用估算) |

## 息屏制作

| 任务 | 入口 | 持续范围 |
| --- | --- | --- |
| 手动制作 | [GenerateService](../app/src/main/java/cn/tingmo/app/production/GenerateService.kt) | 处理台本、翻译、选声与合成，暂停时保留已完成的部分。 |
| 连播自动合成 | [ListenService](../app/src/main/java/cn/tingmo/app/playback/ListenService.kt) → [ListeningBuffer](../app/src/main/java/cn/tingmo/app/production/ListeningBuffer.kt) | 每次领取一章，覆盖等待第一段录音和跨章准备。 |
| AI 音效编排 | [SoundDirector](../app/src/main/java/cn/tingmo/app/immersion/SoundDirector.kt) | 从请求模型到保存本章方案，可独立于手动队列完成。 |

后两类任务由 [BackgroundProduction](../app/src/main/java/cn/tingmo/app/production/BackgroundProduction.kt) 跟踪。首个任务尝试启动独立的前台服务，最后一个任务结束时撤下通知。每个任务独立持有唤醒锁，取消一个任务不会释放另一个任务的锁。若系统拒绝启动新服务，任务仍会记录限制并监听网络。

- [ProductionRuntime](../app/src/main/java/cn/tingmo/app/production/ProductionRuntime.kt) 为每个任务申请有超时的局部唤醒锁，每次有效期 10 分钟，每 4 分钟续期。收到屏幕或系统休眠状态变化时立即刷新，结束时注销监听并释放锁。
- 息屏本身不会阻止提交。系统进入深度休眠且应用未获电池优化豁免，或者默认网络被阻止时，待提交的请求最多等 30 分钟。等待期间可以暂停。恢复联网后继续，超时后保留进度。
- [Cloud](../app/src/main/java/cn/tingmo/app/speech/Cloud.kt) 和 [CompatibleApi](../app/src/main/java/cn/tingmo/app/speech/CompatibleApi.kt) 用 `SubmitOnce` 记录请求体是否开始写入。连接阶段确认未发送的临时故障可以重试。开始写入后若收不到响应，提交结果未知，自动重发可能产生额外费用。
- [ProductionNetwork](../app/src/main/java/cn/tingmo/app/production/ProductionNetwork.kt) 在同一任务的并发请求间共享网络状态。[RequestGate](../app/src/main/java/cn/tingmo/app/production/RequestGate.kt) 控制语音合成的并发和重试间隔。只读查询可重试。生成请求收到明确的临时限流响应时按策略退避，提交结果未知时保留预算预留。
- [ProductionGuide](../app/src/main/java/cn/tingmo/app/production/ProductionGuide.kt) 展示最近 100 条本地制作记录，只记录受控事件，不写入异常原文、链接、音色 ID、书名或正文。操作入口见[息屏制作与诊断](guide.md#息屏制作与诊断)。

## 目录和听书范围

- TXT 与单文件共用 64 MiB 上限。先按块校验编码并统计标题规则，再按文件顺序逐节计算原有内容指纹。只对新书重读本地临时文件，在同一事务里写入章节及原始字节。章节序号来自写入顺序，标题中的数字不参与排序和去重。重排预览只保留前六个标题和一小段正文。
- TXT 原始数据每块 48 KiB，按旧格式写入 `text_sources`，备份恢复和重新分章沿用相同的文件上限。即使原文没有换行，导入时也只缓存当前小节和读取缓冲区。
- 从数据库版本 21 起，导入和旧库升级时按整章建立 `chapter_extras`，不改原文、分章、定位或音频键。独立书和系列的完整目录偏好分别保存在 `book_unfiltered` 和 `series_unfiltered`。这些表和手动移出的记录 `shelf_detached` 随书库备份，旧备份恢复时从原文补建识别结果。
- 目录扫描把父目录的文件提供方和文档标识一起计算摘要，ZIP 则按归档文件和内部相对目录区分。目录映射 `shelf_folders` 和增量扫描缓存只留在本机。按正文去重后再归档，增量扫描命中的书仍参与匹配。已归档的书不会被移动，手动移出或解散系列时记录例外。
- `automaticScope` 只过滤自动选择的后续章节和整书制作范围。手动选章、指定句、已入队任务、当前收听断点和自选播放队列保留。上下卷共用开关，跨卷合成仍受用户原有授权和限额控制。
- 最近收听根据有收听记录的书的 `used` 时间选择。读取保存的原句和偏移后按实际文件判断可播性，不依赖整章完成数。MOSS 和 Fish 在自动配音中筛除本书及系列已分配的公用音色。独立音色不足时暂停，已有手选绑定保留。

## 原文和标记分离

阅读、标记和配音共用原文位置。说话人、注音、停顿和翻译分别作为附加信息保存，修订朗读稿时仍可定位到原文。

1. [Importer](../app/src/main/java/cn/tingmo/app/importer/Import.kt) 按 TXT 标题规则命中与间隔挑选分章方式。[EpubReader](../app/src/main/java/cn/tingmo/app/importer/EpubReader.kt) 从 container.xml 获取 OPF，按 spine 顺序读取 XHTML，结合 nav 或 NCX 和同页锚点断章。只读取归档内的静态内容。数据库保存解析后的正文和目录。
2. [Script](../app/src/main/java/cn/tingmo/app/script/Script.kt) 在本地按自然段、嵌套引语和标点切分，保留 UTF-16 起始位置。无字引语不会粘到上一段。通常一章不超过 108 个有效片段且不超过 8500 个字符，直接通读和标记。更长时先以一次单独的语言模型请求通读本节，写入角色增量和提要。再按每批最多 64 段、2800 个 UTF-16 代码单元处理。导入时已切为多个小节的超长章节，按导入小节分析。每批带上已完成的最近 8 段、最多 4 段后文及提要和前批摘要。上一章已拆完时可沿用尾部语境。重叠内容不发放新编号，不写入新台词。按本批及前后文动态检索角色，规则见下节。
3. 示例输入片段为 `[[1,0,"林夏说："],[2,1,"“我们走吧。”"]]`。第 2 列标识引语。输出可为 `{"last":2,"r":[["林夏","female","adult","温柔",["小夏"]]],"m":[[2,"林夏",8,2,0]]}`。`last` 校验批次尾号，`r` 仅补充角色资料，`m` 表示编号、角色、情绪、额外停顿的十分之一秒数和语言码。普通旁白省略。客户端按编号回填原文，禁止使用模型生成的正文替代本地内容。返回不完整时按[异常恢复规则](#角色识别与异常恢复)缩小批次。
4. 选角先保留绑定，再按性别、年龄、普通话、音色标签和旁白场景加权，降低重复音色的优先级。角色称谓冲突可人工合并。发音替换只发生在送入 TTS 的副本。情绪微调基于单句模型标记，在基础播放速度上乘 0.94 到 1.05。
5. [GenerateService](../app/src/main/java/cn/tingmo/app/production/GenerateService.kt) 以前台数据同步服务顺序执行任务。MOSS 合成默认最多并发两路，相邻请求至少间隔 1.6 秒。遇到明确未送达的临时连接错误或 429 时，队列降低并发，最多重试 3 次。等待时间、暂停条件和重复计费风险见[息屏制作](#息屏制作)。每批台本和每句音频单独提交到 SQLite。模型、音色、发音文本、停顿及语言等请求字段构成缓存键。音频先写临时文件，校验格式和时长后再保存。启动时核对缓存文件大小，回收无引用音频。手动暂停、进程退出后需要用户主动恢复。
6. ListenService 使用 Media3 MediaSessionService 与 ExoPlayer，按序播放本地 MP3 和 WAV 列表，不额外拼一份大文件。[播放时间轴](pacing.md)累加每句时长与补入的停顿，句首对应语音片段的起点。补入的静音通过 SilenceMediaSource 和下一句组成同一个播放项。拖到停顿区时保留上一句的高亮，恢复进度时从下一句开始。进度按书、章节、句号和句内毫秒保存。当前播放的系统媒体控件以单个片段为单位，应用内显示整章进度。

## 书架和系列文件夹

- [Books](../app/src/main/java/cn/tingmo/app/books/Books.kt) 中的书和系列各占一个格子。首页保留已设置的列数、封面大小和排序。进入多选只叠加勾选框和底部操作栏，保留最近阅读、系列和滚动位置。
- 文件夹只在显示时缩短重复的系列名前缀。识别到数字卷号与副标题时，卷号随书移动，缺卷不自动补号。[EpubReader](../app/src/main/java/cn/tingmo/app/importer/EpubReader.kt) 导入时会用文件名替代空标题、`Unknown` 和 `Untitled`。若元数据指定的根目录封面不存在，单斜杠路径会再按 OPF 所在目录查找一次，只读当前 ZIP。旧书的标题、封面仍按原有记录显示。
- [ShelfDrag](../app/src/main/java/cn/tingmo/app/books/ShelfDrag.kt) 在长按成立后接收指针事件。普通滑动仍交给书架或文件夹。拖动时 [ShelfMotion](../app/src/main/java/cn/tingmo/app/books/ShelfMotion.kt) 复用原封面位图，放大、旋转和落位动画独立于手指坐标。主书架按实时可见位置识别落点，源书滚出屏幕后依然能拖动。
- [ShelfPlacement](../app/src/main/java/cn/tingmo/app/books/ShelfPlacement.kt) 通过网格槽位计算插入位置，排除头部。拖动时只改变预览，松手后保存书籍 ID 和带前缀的系列 ID，取消手势不写入。仅在独立书中央停留 450 毫秒后允许合并。手动排序追加在原排序枚举末尾，位置随书架偏好备份。
- [SeriesFolder](../app/src/main/java/cn/tingmo/app/books/SeriesFolder.kt) 根据屏幕和字号决定每页容量。文件夹内按拖动开始时的卷序匹配固定格位，其他卷预览让位，悬停左右边缘 530 毫秒后翻页。松手前只预览位置，取消手势或放回原位不写入。
- 已建系列只在落位后调用 [reorderVolumes](../app/src/main/java/cn/tingmo/app/books/SeriesShelf.kt)，在事务内核对当前成员、初始卷序及目标排列，仅更新 `series_books.ord`。保留系列成员行及其独立选声，不重建角色档案。

## 跨页拖动与系列归属

- [ShelfDrag](../app/src/main/java/cn/tingmo/app/books/ShelfDrag.kt) 在长按后按触点 ID 跟踪提起书的手指。拖动期间暂停分页器的默认滑动，[FolderPaging](../app/src/main/java/cn/tingmo/app/books/FolderPaging.kt) 单独计算第二个触点的水平位移，避免两指移动相互影响。一次横滑最多翻一页，抬起翻页手指后可以继续滑。
- 第二个触点按下后暂停边缘翻页，按书的手指回到宫格内侧后可再次触发。翻页过程中暂停预览让位。松开按书的手指时，按目标页和原始格位计算落点，沿用已有保存事务。取消手势不改卷序。
- [ShelfDrag](../app/src/main/java/cn/tingmo/app/books/ShelfDrag.kt) 用按书触点的窗口坐标和文件夹外框判断移出。标题、页码、宫格与文件夹之间的留白都在框内。仅在已保存、可编辑的系列里，主触点在框外松开才提交。动画绘制与触摸边界分离。
- [SeriesFolder](../app/src/main/java/cn/tingmo/app/books/SeriesFolder.kt) 把浮动封面绘制在文件夹上方，等待独立书籍出现在书架后，按实际封面位置播放落位动画。触点身份不依赖播放进度等书籍元数据。
- [SeriesShelf](../app/src/main/java/cn/tingmo/app/books/SeriesShelf.kt) 在事务内检查初始成员和卷序，移除指定成员并连续编号。不重建剩余成员，不重新分配音色。退出系列会解除该卷的独立选声标记，当前音色保存在本卷角色上。空系列仍可通过系列管理编辑。
- [ShelfDrag](../app/src/main/java/cn/tingmo/app/books/ShelfDrag.kt) 在原控件持续跟踪按书触点。离开系列后，把触点的窗口坐标换算到书架上检测文件夹。停在同一目标 450 毫秒后展开。松开前离开目标会收起预览，可以继续选择。
- [SeriesTransfer](../app/src/main/java/cn/tingmo/app/books/SeriesTransfer.kt) 在同一窗口呈现目标系列，复用卷册宫格、翻页和页码控件。用插入空位预演卷序，隐藏原格的封面。第二根手指可以翻页。仅松开按书的手指时确定最终位置。
- [SeriesShelf](../app/src/main/java/cn/tingmo/app/books/SeriesShelf.kt) 在事务内检查两侧的成员及原始顺序。跨系列直接修改同一行的系列 ID，保留单卷独立选声，随后更新两边的顺序。独立书归组只新增成员关系。两种路径均使用现有书籍 ID，并沿用目标系列的角色同步规则。
- 已有系列的拖入不经过新建预览。松手后由书架完成写入，目标打开时保留落点所在页。预览和正式文件夹复用已加载的封面，缓存只存弱引用。

## 系列角色与读音

- 数据库版本 18 增加 [系列、卷序、角色档案、本卷例外和词典](../app/src/main/java/cn/tingmo/app/books/SeriesShelf.kt)。升级时只建表，由用户确认归档。换序在同一事务中完成，保留仍属于该系列的卷及其本卷例外。版本 12 至 17 的备份缺省这五张表。
- [系列角色库](../app/src/main/java/cn/tingmo/app/books/SeriesCast.kt)在拆分前按姓名与别名补全候选。第六项档案只在有资料时传入模型，音色绑定不参与台本提示。未出场的候选不写入新卷的本地角色表。更换音色复用原有的旧声音指纹和显式重配逻辑，外部引擎按模型保存绑定。
- 读音按词去重后优先匹配长词。用量估算、重配计划和实际制作都从同一本书加载分层词典。系列费用从各卷台账聚合，保留不完整标记。
- [SeriesVoicePicker](../app/src/main/java/cn/tingmo/app/books/SeriesVoicePicker.kt) 可直接从档案选择当前引擎的音色。[SeriesCast](../app/src/main/java/cn/tingmo/app/books/SeriesCast.kt) 在同一事务内更新系列角色和匹配的卷内角色。默认保留独立角色，跳过待核对的设计任务。已有音频仍使用原来的重配流程。
- 「设置 → 选声」保存成功后打开书籍选择，复用各书的角色与音色页面。手动选声优先显示尚未绑定、选声方式为手选的角色。

## 私有音色与试听

- 数据库版本 20 新增 `voice_labels`，按密钥摘要与音色 ID 保存名称和移除状态。它随书库备份，旧备份还原时保留现有标签。同步替换 `personal_voices` 缓存，不覆盖标签。样音链接和样音文件不随标签导出。
- 工作室和角色选择器共用 [VoicePreview](../app/src/main/java/cn/tingmo/app/voices/VoicePreview.kt)。[Cloud](../app/src/main/java/cn/tingmo/app/speech/Cloud.kt) 通过 OkHttp 读取 HTTPS 签名样音，单次上限 12 MiB，下载时不附带服务密钥。Media3 ExoPlayer 从内存解码播放，避免部分手机直接播放签名链接时提前停止。
- 样音不可用时按当前绑定或旧录音指纹尝试本机短句，排除单人模式和其他引擎。若仍缺音，用 `keyword` 查询并精确匹配音色 ID，尝试预览与样本地址。付费短句试听需确认，使用已有 ID 和固定文本，从设置页发起时以 `book=0` 计入总用量。

## 阅读与收听进度

- 数据库版本 17 在原书库上新增 [listen_history 和 cue_flags](../app/src/main/java/cn/tingmo/app/playback/ListeningLog.kt)。两表外键引用原台词编号，台本重置时级联删除。历史记录只保存在本机，标错随书库导出。恢复版本 12 至 16 的旧备份时跳过标记表。
- 阅读位置用原文 UTF-16 偏移量，播放位置用台词编号与句内毫秒数。「从收听处读」优先取播放器实时位置，播放器关闭后按本书记录定位。旧台本无起点时按原文顺序回查，避免同文重复句落到第一处。
- [连续收听](../app/src/main/java/cn/tingmo/app/playback/Continuity.kt)按用户卷序查找相邻章节。手动播放列表优先，样片和列表末尾停止。默认连播不发起合成，跨卷自动合成需要系列授权。
- [自动合成](../app/src/main/java/cn/tingmo/app/production/ListeningBuffer.kt)由播放服务管理。逐章占用制作通道，复用已有台本和录音，保留批量待办。章节窗口包含已缓存章节，受定时章数约束。累计预算先预留再结算，播放授权和预算单独存放在本机。
- [BookDetails](../app/src/main/java/cn/tingmo/app/books/BookDetails.kt) 分开阅读、收听与制作。收听时优先使用已有录音，否则打开临时朗读。读听进度互跳保留句子锚点。阅读起点缺少录音时转入制作页并预选该章。

## 制作范围与任务队列

- [WorkshopProduction](../app/src/main/java/cn/tingmo/app/production/WorkshopProduction.kt) 统一处理整书与部分章节。选章对话框按起止序号和勾选状态返回章节 ID。分步制作只提交所选的待分析章节，台本就绪后切换到校对稿配音。直接配音只取未完成的章节，明确选取的范围不自动追加后续章节。
- [VoiceSample](../app/src/main/java/cn/tingmo/app/production/VoiceSample.kt) 在制作页内预览试配片段。折叠预览不改变原文或句子范围。各模式复用原有用量确认、暂停和队列保护逻辑。
- [样片选段](../app/src/main/java/cn/tingmo/app/production/VoiceSample.kt)在本地按已有角色、引号和连续句长度排序。选段至多 8 句，通常不超过 180 个 UTF-16 代码单元，单个长句保持完整。复用阅读页的临时任务，估算、生成和播放器都使用同一对首尾编号，未选择样片时尾号为 0。完整台本和有效音频留在书库，暂停中的批量待办保持原样。样片不触发连播、不保存正式进度。
- [制作面板](../app/src/main/java/cn/tingmo/app/production/WorkshopScreen.kt)把任务按书籍和制作模式分组。重新启动或暂停后继续时，沿用入队时的模式。

| 模式 | 用途 | 继续时核对 |
| --- | --- | --- |
| 1 | 分析台本和译稿 | 跳过已完成部分，保留人工修订 |
| 2 | 按范围制作、试听、边听边配 | 根据所选范围和可用录音补齐缺失的句子 |
| 3 · `REVIEWED_AUDIO` | 按校对稿配音 | 检查台本完整性、语言、翻译指纹和录音模式。缺译稿时提示先分析，未绑定角色按选声设置处理 |
| 4 · `DIRECT_TEXT` | 原文直读 | 在本机分句，使用单一旁白。跳过语言模型、翻译和角色选声 |

## 角色识别与异常恢复

- 仅标记引语时，如果引语已经标全，`last` 误填成最后一句引语的编号，或在后续批次误填成本批段数，听墨会从原文补齐旁白。其他尾号不符的情况交给 [ChapterMarking](../app/src/main/java/cn/tingmo/app/production/ChapterMarking.kt) 折半重试，最多 3 次。后续批次沿用缩小后的上限，只有通过校验的片段才推进断点。
- [角色检索](../app/src/main/java/cn/tingmo/app/script/ChapterDirector.kt)在本地按名字、别名、近期发言、档案词对、锁定状态与重要程度排序。直接命中优先，低相关候选只补足至 12 人。上限 48 人，序列化行合计最多 7200 个 UTF-16 代码单元。服务返回后仍用完整角色库解析别名。前两卷各带最多两条结尾摘要，每条最多 120 字，随卷序变更，跳过未完成的章节。不会另发请求生成摘要。疑点复核沿用用户选择的模型。
- [ChapterDirector](../app/src/main/java/cn/tingmo/app/script/ChapterDirector.kt) 先按规范名及唯一别名匹配角色。遗漏的说话人可以在本地补建。补建时把角色名记录在逐句提示中，[CueReview](../app/src/main/java/cn/tingmo/app/script/CueReview.kt) 据此生成校对原因。已存在的逐句提示和校对记录向后兼容。
- [GenerateService](../app/src/main/java/cn/tingmo/app/production/GenerateService.kt) 在分析模式逐章处理失败。当前章的错误和已保存台本留在书库，后面的任务继续执行。全局故障、用户暂停和配音任务保留整批暂停逻辑。[制作队列](../app/src/main/java/cn/tingmo/app/production/ProductionUi.kt) 逐章显示原因并按原顺序筛选失败章节。

## 校对与自动选声

- [Proofread](../app/src/main/java/cn/tingmo/app/production/Proofread.kt) 检查台本、译稿、配音模式及上次建声状态。已录制或静音的台词不需要补音色。校对标记和选声均可留给用户按需修改。
- [ReviewedVoices](../app/src/main/java/cn/tingmo/app/voices/ReviewedVoices.kt) 按队列顺序统计待配角色，跨章去重。[确认页](../app/src/main/java/cn/tingmo/app/production/ProductionConfirm.kt) 只读估算，分别展示语音合成、语言模型拟写描述和新增专属音色的用量。
- [VoiceCasting](../app/src/main/java/cn/tingmo/app/voices/VoiceCasting.kt) 优先使用已有绑定和描述，只给需要设计的角色补写描述。普通任务遇到需要手选但尚未绑定的角色时会暂停。超出专属上限、无法拟写或描述格式错误的角色匹配公用音色。失败的拟写名额不会转给后续章节。外部语音引擎按各自支持的指令格式和绑定处理。遇到上次建声结果不明、预算或服务故障时保留暂停机制。

## 句中连读与录音复用

- [Pacing](../app/src/main/java/cn/tingmo/app/playback/Pacing.kt) 按台本编号、原文位置、声音属性和标点判断句中连续片段。[播放器](../app/src/main/java/cn/tingmo/app/playback/Player.kt) 在一张卡上展示这些片段，用文字偏移映射原有播放进度与点击位置。
- [Takes](../app/src/main/java/cn/tingmo/app/production/AudioQueue.kt) 先拼接句中片段，再把能容纳的完整短句合并。台本行、缓存记录和重配历史仍逐条保存。原句内部的音频切点在字数估计处附近选取，避免被较远的静音吸走。
- [Retakes](../app/src/main/java/cn/tingmo/app/production/Retakes.kt) 用原先按台本行分组的规则核对旧录音。只有已有逐句记录、当前参数未变、旧缓存键全部匹配且可连读的片段才作为可选项展示。默认批量选择跳过这些片段。
- 数据库版本 19 新增 `proofs` 和 `render_keys`，均随台词级联删除。前者保存台词和疑点的校对指纹，后者将本次录音关联到单句请求指纹，避免合并音频或随机重配键干扰比较。仅备份文字时忽略录音指纹。旧备份跳过两表。按句重配确认后重算清单与报价，合成成功再在同一事务中保留上版和切换当前录音。

## 沉浸音效

- [资源包](immersion.md#下载和导入)独立于 APK。应用内下载与文件导入共用 [SoundFiles.installArchive](../app/src/main/java/cn/tingmo/app/immersion/SoundPacks.kt)。整包先校验 SHA-256，再逐项核对分包、索引和录音。新库全部通过才替换旧目录。切换目录时若中断，下次读取会恢复可用的版本。
- [场景标记](../app/src/main/java/cn/tingmo/app/script/SceneDirections.kt)随常规台本请求返回，供未开启 AI 编排时的自动音轨使用。[语音稿](../app/src/main/java/cn/tingmo/app/reader/TextRules.kt)在拼装 TTS 请求前剥离这些标记，重配和转码仍保留纯人声。
- [SoundDirector](../app/src/main/java/cn/tingmo/app/immersion/SoundDirector.kt) 使用独立请求编排整章。先在本机[筛选候选素材](../app/src/main/java/cn/tingmo/app/immersion/SoundSelection.kt)，再提交经净化的台本、候选编号和相关前情。DeepSeek 和 MiMo 的编排请求启用思考，其他兼容接口按各自协议构造请求。编排失败时仍可继续合成和播放。
- [章节方案](../app/src/main/java/cn/tingmo/app/immersion/ChapterSoundPlans.kt)按来源分开保存。手动编辑优先，换音色不影响触发点。[音效备份](../app/src/main/java/cn/tingmo/app/backup/SoundArchive.kt)随书库迁移章节方案，可选个人素材，沿用暂存校验和还原日志。混音偏好随设置迁移，官方包和 AI 编排授权留在本机。
- [个人素材](../app/src/main/java/cn/tingmo/app/immersion/PersonalSounds.kt)在后台解码为 48 kHz 单声道 PCM16 WAV，按类型和内容摘要引用。手动选声和导出可用，自动选材和模型目录排除个人素材。
- [背景音闪避](../app/src/main/java/cn/tingmo/app/playback/VoiceDucking.kt)从人声播放器已解码的 PCM16 取样，按播放位置读取固定大小的活动记录。配乐和环境音在原有淡化增益上乘以平滑系数，保留解码器。离线混音按采样插值，分块读取长曲。

## 录音质检

- [录音读取与缓存](../app/src/main/java/cn/tingmo/app/production/RecordingScan.kt)按卷、章、句读取，兼容独立 WAV、MP3 和按偏移存放的 MP3 片段。复用导出解码流程，输出 48 kHz 单声道 PCM16 小块，不写临时音频。
- [检测规则](../app/src/main/java/cn/tingmo/app/production/RecordingQuality.kt)结合短时能量、持续音量变化、句尾、时长和角色响度分布计算疑点。每卷分别统计角色和语言。缓存只存文件标识与数值，台本、前后句或基准变化时重新判断。
- [质检界面](../app/src/main/java/cn/tingmo/app/production/RecordingCheck.kt)复用台词修订流程，试听独立于正式播放队列。确认记录按录音和台词版本保存，与手动标错和台本校对分开。

## 有声书导出

- [用户协议](../app/src/main/assets/user-agreement.txt)在本机首次确认，记录不进入备份。每次音频导出或分享前都要通过[导出确认](../app/src/main/java/cn/tingmo/app/backup/ExportConsent.kt)，确认后才启动文件选择器或分享流程。
- [导出音轨](../app/src/main/java/cn/tingmo/app/backup/ExportMix.kt)默认关闭，选中时按本次写入的台词起止时间重新定位音效。按手动、已缓存的模型编排、本地编排的顺序读取，没有方案时用本地时间线。[混音](../app/src/main/java/cn/tingmo/app/backup/MixWave.kt)以小块处理临时 WAV，曲目循环与切换时交叉淡化。不会改动原始录音或请求模型。
- [整书导出](../app/src/main/java/cn/tingmo/app/backup/AudioEdition.kt)默认沿用当前书籍或系列的非正文过滤选项，确认时可临时覆盖。使用逐句解码、48 kHz 单声道 PCM16、响度与停顿处理，按写入样本位置生成 SRT。[Android 平台编码器](https://developer.android.com/media/platform/supported-formats)提供 AAC-LC，逐章 ADTS 或按册连续编码为 M4B。M4B 使用 `chpl` 章节表，按[格式的 255 条标记上限](https://www.ffmpeg.org/doxygen/trunk/movenc_8c_source.html)和 12 小时估算分册，索引落盘。纯人声 MP3 优先走兼容帧直接拼接，移除原 ID3 和 Xing/Info 头，按帧累计时间。WAV 使用 jump3r 进行本地 MP3 编码。
- 数据库版本 23 增加 `role_readers` 和 `role_origins`，分别按书与角色保存独立朗读模型和分模型的选声方式。角色记录只引用服务配置，不保存密钥。多角色制作仍按原台词顺序提交，同一批请求只使用一个模型，预算由整个队列共享。
- 数据库版本 22 增加 `mp3_parts`。每章的 WAV 分句独立编码为 48 kHz、96 kbps 单声道帧，依次写入同一文件。索引记录每句的偏移、长度、校验值和首尾静音。重新读取文件核对帧与校验值后，按章原子提交，保留原音时不切换播放引用。删除原音前检查其他台词和重配历史的引用。
- [自动压缩](../app/src/main/java/cn/tingmo/app/books/AutoMp3.kt)默认关闭。启用后，最后一批录音与 `auto_mp3` 待办在同一事务中写入。制作完成后，后台按章处理待办。应用重启时只继续未完成的待办。重新配音会替换该章的任务编号。
- 播放器加载或使用本章时，先生成 MP3 副本，保留 WAV。切章或退出后，重新校验副本再切换播放引用。校验失败会保留原音。复用缓存时，每条台词分别持有分片索引，删除其中一本书不影响其他书。
- `Library.recordingLock` 保护缓存命中到写入引用、压缩切换与录音清理。编码阶段不持锁。数据库事务内会重新访问 `SQLiteOpenHelper`，因此录音操作使用独立的锁，避免互相等待。
- 播放、试听和导出仅访问该句的字节范围。备份把当前压缩录音按句写入，恢复时无需原来的索引。分享仅授权临时目录中的单个文件，启动或再次分享时清理超过一天的分享副本。

## 备份、录音历史与费用估算

- [ArchiveServices](../app/src/main/java/cn/tingmo/app/backup/ArchiveServices.kt) 在设置备份中默认迁移有密钥的服务。清单的 `keys` 仅标识是否包含独立的明文 `services.json`，缺少该字段时按旧备份处理。校验接口和凭据后，在目标设备重新加密，再随设置提交。恢复日志只保留原设备密文，用于事务中断时回滚。只备份书库、关闭密钥选项或没有已保存密钥时均省略该文件。

- 书库从 15 升至 16 时，在同一升级事务内迁移 `production_jobs`，保留旧待办次序和单句编号。`ord` 记录组内顺序，`run_order` 仅表示这次确认的范围，暂停后清空运行顺序。按书、制作模式和单句编号取组，后台服务不会自动启动其他组。
- [CueHistory](../app/src/main/java/cn/tingmo/app/production/CueHistory.kt) 为每句保留一版可恢复的本地录音。编辑后直接配音时，翻译结果先留在内存中。新文件校验通过后，旧版、修订、译稿、新文件引用、语音用量及章节计数在同一事务提交。历史录音参与缓存清理和空间统计。旧版和待办不随书库备份迁移，版本 16 继续接受版本 12 至 15 的备份。
- [SpeechEstimate](../app/src/main/java/cn/tingmo/app/production/SpeechEstimate.kt) 在后台逐章核对有效缓存，复用翻译分批和语音请求规划逻辑。已知音色和朗读稿使用实际请求字符数，按组判断缓存并跨章节去重。预估不发网络请求、不写库、不占用预算。

## 增量分析与标记

ChapterDirector 负责装配提示、校验并回填。在 r 中，规范名和唯一别名都能匹配角色。保留既有音色与锁定属性，不覆盖人工选角。存在相互冲突的别名证据时保留独立角色以便人工合并。默认只允许引语交给人物，可手动启用无引号对白。台本记录与摘要在同一笔事务落库。断点恢复从首个未标记编号继续。

初次标记先以摘要确认视角、发问和应答关系。SpeakerReview 在台本写入前检查两类冲突。第一类是引语中疑似当面称呼说话人本人或别名。第二类是发问提示后紧跟问题，又出现同一人应答、应答者称呼自己或问答落在分批边界。检测依赖句式和标点，无法覆盖所有误判。

每批有疑点才增加一次 JSON Object 请求。将最多 8 个待核编号按相邻关系分组，每组带前 3 句和后 4 句及局部候选人。上下批只读片段使用编号 0。复核不传初判标签，返回 `{"m":[[4,"陈青"]]}` 这样的短标记。空名字表示不改，缺行、越界、重复或未入选的角色会使整份复核失效。仅可改本批待核台词的角色，原文、情绪、停顿、注音及角色绑定保持原状。发生改判时用最近发言顺序替代可能错误的批次摘要，保留全章提要和最近 8 句。用量随所在书记录。网络或授权错误按原有任务错误流程处理。台本页按当前数据重新计算建议核对项。

| 字段 | 作用 |
| --- | --- |
| s | 全章概览或当前批次的情境摘要 |
| p | 每项为片段编号、从片段起点到标点结束的 Unicode 码点数、额外停顿的十分之一秒数。只接受有效的句中标点位置，每段最多 3 处自动停顿 |
| d | 每项为片段编号、在该段出现的汉字词、拼音。音节数必须与汉字数一致，在本段局部替换 |

例如原文为「单于回头，向他挥手。」且编号为 1，首个逗号前后共计 5 个字符（不计示例的外层引号）。`{"last":1,"r":[],"m":[],"p":[[1,5,4]],"d":[[1,"单于","chan2 yu2"]],"s":"单于挥手"}` 会得到 `chan2 yu2 回头，[pause 0.4s]向他挥手。`。标记与原文分开保存。

## 语音请求与扩展

[请求超时](../app/src/main/java/cn/tingmo/app/speech/ModelTimeout.kt)按语言模型和语音合成分别保存。默认值 0 沿用服务原有限制，手动设置最长 3,600 秒。AudioCppHub 另用同一时长限制单个任务的排队和推理总时间。

[MiMo 合成](../app/src/main/java/cn/tingmo/app/speech/MiMoSpeech.kt)只在服务明确返回 `finish_reason=length` 时尝试按标点或字界拆句，递归最多 3 层。两段都成功后才拼接保存。内容审核、网络中断和格式异常不会触发拆句重发。

SpeechProvider 定义请求模板、朗读文本、预览、音色拉取、请求构造和合成操作。Studio 按配置取适配器，负责进度、请求限速和缓存。MossSpeech 对接 MOSS 2.0 Pro。HubSpeech 使用 [AudioCppHub 异步任务](AudioCppHub.md)。HubModels 声明能力与字段约束，HubRequests 组装各模型的请求，HubSession 处理参考音、任务恢复与结果。按模型取回 WAV 或 JSON 中的音频，统一为 24 kHz 单声道 PCM16 后进入原有的分句、时间轴和句级缓存。章节表中的 `hub_model` 记录制作时使用的模型 ID，云端 MOSS 对应空字符串。原有 breeze 两列分别保留引擎标志与角色的分模型音色映射。下文的请求模板、流式协议和私有 ID 适用于 MOSS。

- 模板仅用于 JSON 请求体。字符串位置可引用 `{{input}}`、`{{voice_id}}`、`{{language}}`、`{{role}}`、`{{mood}}`。先解析 JSON 再替换值，小说里的引号、反斜杠或占位符不会变成模板指令。不要填写密钥。默认模板使用同步 MP3，锁定 API 地址、鉴权、音色和正文来源，支持默认模型及 2026-12-15 快照。编辑器只验证本地格式，服务端仍可拒绝不支持的字段。
- 生成请求决定语音缓存键。默认模板下情绪只影响本地播放，单改情绪不会清空片段。显式清除或更换角色、修改导致合成请求变化的字段会使该句待合成。模板、词典等全局设置仅影响新合成请求。
- 更换绑定时，`Library.changeActor` 只给对应书、引擎及角色的多角色录音写入原音色指纹 `lines.prior_voice`，不改播放引用。重复换声仍记实际录音的指纹。换回原绑定或提交新片段才清除对应标记。清空音频时同步清除标记。
- `revoicePlan` 以原台本、当前朗读修订和设置生成待配范围、预计用量及请求摘要。前台服务重算并核对摘要，按章复用 `AudioQueue`。新文件验证成功后，音频引用、时长和计费记录在同一事务中提交。未完成的标记可用于续跑，无需占用章节队列。
- SQLite 用 `cue_meta` 和 `chapter_notes` 保存台词元数据和章节备注。台本缺少位置时按顺序查找原文。说话人标签通过 ReplacementSpan 绘制，不修改文本缓冲区。

## 合并、流式和私有音色

- AudioQueue 用同一组请求摘要去重，跳过已有完整文件的句子。多个任务并发时按台本编号保存。暂停会取消挂起中的网络调用，其他请求出错时先保存已经完成的结果。已抵达服务端的请求可能已扣费。
- 默认开启合并，仅处理连续且绑定相同角色、语言和情绪的短句，最多 3 个短句。句中连读不加停顿。MOSS 会在独立短句之间插入 0.3 秒停顿，已指定停顿时不叠加。一个组的请求体摘要、字数权重和组内序号共同确定句级缓存键。每组执行一次数据库事务。重写缺失句时仅对未命中的句子规划新请求，不会为了补一句把前后音频重新收费制作。
- [MOSS 语音接口](https://platform.moss.cn/docs/reference/speech)的同步模板以 MP3 为基础。流式或合并请求改为 `stream=true`、`stream_format=sse`、`response_format=pcm`，去掉 delivery_method、sample_rate 和 async。按 speech.created 验证格式和采样率，逐帧接收 Base64 音频，双声道混为单声道。收到 speech.audio.done 后才提交本组，优先记录服务端 input_characters。缺少完成事件时丢弃半句，恢复时以请求为单位续做。
- 切分时在文字估计点附近寻找安静区，必要时用附近低能量窗口。所有采样点连续且不重叠，不保证字级对齐。组内逐句 WAV 保存后，播放器将就绪的连续区间附加到播放列表。首句仍在下载时不播放残帧。播放器的长静音处理在本机实时完成，默认关闭。
- SQLite 按已保存密钥的摘要区分私有音色，公开音色更新不会清空私有表。角色跨卷继承复制无冲突的角色资料、别名、声音描述、音色和优先级。不会复制原文、台本或创建中的状态。公用音色匹配排除私有条目。[自动设计与绑定](voice-design.md)会复用已有角色的声音。分级优先考虑手动设置，其次为模型识别的主角，再按本书已知台词数判定，5 句起主角，2–4 句配角，否则客串。已有绑定不随分级变化。
- [音色设计](https://platform.moss.cn/docs/reference/voice-generations)同步请求可选择仅试听，或创建音色。后者用返回的 voice_id，前者没有可直接转存的 ID。[注册](https://platform.moss.cn/docs/reference/voices-create)上传授权音频，使用返回的 id。[私有列表](https://platform.moss.cn/docs/reference/voices-private)按游标分页。注册和设计遇到网络失败时，先同步确认云端结果，避免重复提交。

## 阅读和书签

[本地阅读](reader.md#阅读与朗读)中的书签、翻页和跟读共用章节原文的字符位置。

- SQLite 中的 `reading` 和 `bookmarks` 均引用书库中的章节。进度按原文章节与 UTF-16 字符位置独立保存。页面随布局重算，听书仍保留每句毫秒位置。阅读时长按前台正文显示秒数累计，打开菜单、离开应用或锁屏时暂停，无法判断用户是否实际在看。
- PageText 生成带样式的显示文本与原文位置表。简繁转换、替换词、自动分段、标题与缩进均只作用于阅读视图。全文检索直接扫描本地原文，限制显示前 300 处，净化隐藏的命中会定位到邻近文字。书签附带最多 140 个字符的摘录与 1000 个字符的笔记。
- PageSurface 使用同一个 TextView 的实测行顶坐标进行分页、滚动定位与长按选取。翻页时仅为当前页抓取临时位图，仿真采用对角线折页与明暗渐变。超过 500 万像素的页面跳过动画。自定义字体与背景图各保留一个本地文件，重新选择会替换对应文件。
- 阅读页在本地按台词原文顺序查找句首，定位当前页最近的句子。手动翻页会退出跟随播放。TTS 中的中文尖括号只对发送的朗读稿做转换，原文索引和本地台本保持一致。
