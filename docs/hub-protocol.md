# audio.cpp Hub 0.0.6 接口核对

依据安装包 `audio.cpp-hub.exe` 文件版本 0.0.6.0、`classes/models.json`、`web/app.js`、`web/audio-picker.js`、`README.md`。以下行号对应安装包文件。已提取 26 项公开模型定义的协议字段到 [离线测试数据](../app/src/test/resources/audiohub/models.json)，包含参数类型、上下限、步长、枚举与默认值。

目录共有 14 个 tts、6 个 asr、2 个 sep、4 个 other。Vevo 2 属于 other，但有语音合成路由，可接入听书的共 15 个。目录和就绪实例分开管理，客户端不会自动拉取模型或创建实例。兼容性测试只使用本机模拟服务。

## 请求流程

1. 通过 `GET /api/models` 取得目录数组。通过 `GET /api/instances` 筛选模型 ID 一致且 `status=READY` 的实例。实例 ID 用来投递任务，模型 ID 用来校验和取回历史结果。OpenAI 兼容代理的服务名另有规则。依据 app.js 139、879–939、1211–1220。
2. 音频字段需要 Hub 可读的服务器路径。用 `POST /api/audio/upload` 上传二进制 WAV，取响应的 `path`。音色库通过 `GET /api/voices` 返回数组。网页使用 `vid`、`name`、`durationSec`、`path`，没有分页或参考音转写的假设。`GET /api/voices/{vid}/audio` 用于试听，使用时取条目中的 `path`。依据 audio-picker.js 278–296、482–540。手机本机 URI 不能直接提交。
3. `POST /api/tasks` 的 JSON 外层含 `instanceId` 和 `request`。下文“顶层”指 `request` 内直接字段。数值、布尔、高级选项通常放入 `request.options`。对未声明的顶层字段，Hub 可能静默忽略。非空默认值由官方面板预填，空字符串和未指定种子通常省略。依据 app.js 1425–1497、2462–2475。
4. 使用提交响应的 `id` 轮询 `GET /api/tasks/{id}`。官方前端每两秒检查 QUEUED / RUNNING，终态为 DONE、FAILED 或 CANCELLED。核对 `id` 和 `modelId`，本地暂停或轮询超时不代表服务器取消。依据 app.js 1250–1297。
5. **只有 category=tts 从 `GET /api/history/{modelId}/{id}/audio` 下载 WAV**。其余通过 `GET /api/tasks/{id}/result` 获取 JSON，包括 Vevo 2 的朗读路由。音频在 `audio`（Base64 WAV）或 `named_audio_outputs`（每项有 `id`、`audio`，可能带 `channels`、`sample_rate`）。依据 app.js 1301–1323、1363–1377、2377–2389、2498–2523。

## 有声书合成

每项都需要目标 `text`。表中参考音为 `voice_ref`，参考转写为 `reference_text`，均在顶层。采样率来自目录说明，仅作解码参考，播放应读取实际 WAV 头。表格列出关键差别，完整的采样参数与默认值见离线定义。

| 模型 ID | 声音来源与必填项 | 参数位置及限制 |
| --- | --- | --- |
| index_tts2 | 必填参考音 | 顶层 language 为 auto、zh 或 en。支持情感控制，22.05 kHz。 |
| index_tts2_5 | 必填参考音 | options.lang 可为 auto、zh、en、ja、es、ar。duration_factor 为 0.5–2，支持 `<文字\|发音>`，22.05 kHz。 |
| miotts | 必填参考音 | options 中 max_tokens 为 50–4096，搭配 temperature、top_k、top_p。44.1 kHz。 |
| irodori_tts | 参考音可选 | 顶层 language=ja。options.caption、num_inference_steps。48 kHz。 |
| moss_tts_local | 参考音、参考转写可选 | options 中 temperature、top_p、top_k、max_tokens，默认 4096 tokens，48 kHz。 |
| moss_tts_nano | 参考音、参考转写可选 | 与 Local 同类，max_tokens 默认 300，48 kHz。 |
| omnivoice | 提供参考音时必须提供准确转写 | 顶层 instruct。options 中 num_inference_steps、guidance_scale、speed，24 kHz。 |
| vibevoice | 可省略全部参考音，或按顺序指定 | 按行使用 `Speaker 1: 台词`，最多 4 位。options.voice_samples 为按说话人排序的逗号分隔路径字符串，不能有空位且须覆盖脚本的最大编号。24 kHz。 |
| qwen3_tts_base | 必填参考音，推荐配转写 | 顶层 language、reference_text。官方表单允许省略转写，24 kHz。 |
| qwen3_tts_customvoice | 顶层 speaker | Aiden、Dylan、Eric、Ono_anna、Ryan、Serena、Sohee、Uncle_fu、Vivian，顶层可另传 instruct、language。24 kHz。 |
| qwen3_tts_voicedesign | 顶层 instruct 必填 | serverTask=vdes。顶层 language 和 seed，options 中 do_sample 等。24 kHz。 |
| breeze-tts | 设计需 options.instruction，克隆需参考音和准确转写 | options.text_chunk_mode、text_chunk_size、guidance_scale、depth_temperature、seed 等。 |
| supertonic | 顶层 voice_id | M1–M5、F1–F5。顶层 language 为 en、ko、es、pt、fr。options.speaking_rate 为 0.5–2。约 44.1 kHz。 |
| vevo2 | 必填参考音 | 顶层 task_route=zero_shot_tts。取任务 result 的 JSON 音频分支，24 kHz。 |
| voxcpm2 | 可选参考音和转写 | options 中 temperature、max_tokens、num_inference_steps、guidance_scale、retry_badcase。 |

- IndexTTS 情感音频使用顶层 `audio`。向量模式用 `options.emotion_vector` 配合 `use_random_emotion=false`，按高兴、愤怒、悲伤、恐惧、反感、低落、惊讶、自然的顺序传 8 个 0–1 值。文本模式用 `options.use_emotion_text=true`，可加 `options.emotion_text`。三类情感模式都可配 `options.emotion_alpha`，范围 0–1。
- Qwen3 TTS 三变体的 language 枚举使用 Auto 及英文语言全名。枚举大小写见离线定义。VoiceDesign 的 seed 是特例，其他声明 seed 的模型放入 options。
- 对照 app.js 1468–1497、1614–1624、1723–1835、1852–1868。文本说明未声明的语种、输出格式、路由细节不作实机验证承诺。

## 语音识别与音频工具

识别和分离均需顶层 `audio`。识别结果读取 `text`，可选 `language`、`words`、`segments`、`speaker_turns`、`timing` 等保留在 JSON 中。识别模型中的 Higgs 和 Nemotron 标有 streaming 能力，此处使用官方 Web 面板的离线任务流程。依据 app.js 2305–2359、2377–2407、2410–2523。

| 模型 ID | 输入和参数 | 主要结果 |
| --- | --- | --- |
| citrinet_asr | 英语，无其他参数 | 文本 |
| higgs_audio_stt | 顶层 language 选 auto、en、zh、ja、ko，options.max_new_tokens 16–8192 | 文本 |
| hviske_asr | language=da，options 中 temperature、top_p、top_k、num_beams | 文本 |
| nemotron_asr | language 选 auto、en-US、da-DK，options.max_tokens 16–8192 | 文本 |
| qwen3_asr | 可选顶层 text 上下文和 language，options.max_new_tokens 16–4096 | 文本 |
| vibevoice_asr | options.max_new_tokens 1024–65536 | 文本及可用的说话人分段信息 |
| qwen3_forced_aligner | 必填 audio 和逐字 text，language 为 zh、en、ja、ko、yue | 时间戳 JSON |
| htdemucs | audio | 人声、鼓、贝斯、其他音轨 |
| mel_band_roformer | audio | 分离音轨 |
| miocodec | audio 和 voice_ref 都必填 | 换声 WAV |
| stable_audio | 必填英文 text。duration_seconds 1–190、num_inference_steps 1–100、guidance_scale 0–20、negative_prompt 均在 options | 音频 WAV |

Vevo 2 还声明了 `text_to_singing`、`svs`、`style_preserved_vc`、`style_converted_vc`、`editing`、`style_preserved_svc`、`style_converted_svc`、`singing_style_conversion`、`humming_to_singing`、`instrument_to_singing`。官方通用面板在顶层提交 `task_route`、`voice_ref`、`audio`、`text`。目录要求参考音，原音与文本按用途提供。安装包表单没有逐路由给出其他专有约束，实际可用路由仍取决于实例。

### 听墨工具约定

工具页打开时只读本地目录。点击查找实例后可选取已就绪的目标。用户确认后，再次按模型与实例 ID 核对状态，上传所选 WAV 并提交。停止等待不会取消服务器任务，工具未关闭时可继续取回，避免重复投递。输入使用原始 WAV，不重采样或混合声道。单份 WAV 最大 32 MiB，包含 Base64 的响应 JSON 总计最大 48 MiB，长文件和多轨分离建议先截短。

文本结果可导出 TXT 及 JSON，音频可按轨试听或导出 WAV。分离任务优先使用多轨，缺失时回退单轨。其他工具同时保留具名轨道和通用音频，导出元数据时去掉 Base64。测试只核对回环模拟服务器上的数据结构，不评价模型质量或声明每条路由已在真实模型运行。
