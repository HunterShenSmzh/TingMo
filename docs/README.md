# 听墨文档

第一次使用，先看[使用指南](guide.md)。想了解应用是怎样实现的，从[源码导航](code-map.md)开始。

## 开发与接口

| 想了解什么 | 从哪里开始 |
| --- | --- |
| 代码放在哪里，改一项功能会涉及哪些文件 | [源码导航](code-map.md) · [从一本书到一句配音](code-map.md#从一本书到一句配音) |
| 怎么保存阅读位置、管理制作队列、恢复中断任务 | [工程说明](engineering.md) · [制作范围与任务队列](engineering.md#制作范围与任务队列) · [息屏制作](engineering.md#息屏制作) |
| 角色识别、翻译、重配与录音复用 | [角色识别与异常恢复](engineering.md#角色识别与异常恢复) · [请求和缓存](engineering.md#语音请求与扩展) |
| 连接模型服务或添加计费支持 | [自定义接口](自定义接口.md) · [接入新服务](计费.md#接入新服务) |
| 编译应用，查看第三方组件 | [从源码构建](../README.md#从源码构建) · [第三方组件与参考](../THIRD_PARTY_NOTICES.md) |

## 阅读与制作

| 想做什么 | 操作指南 |
| --- | --- |
| 导入书籍、调整排版、迁移书库 | [本地阅读](reader.md) · [系列书架与角色库](guide.md#系列书架与角色库) · [备份与换机](reader.md#备份与换机) |
| 使用「找书」 | [书源导入说明](sources.md) · [基础格式](sources.md#基础格式) · [使用声明](sources.md#使用声明) |
| 试配、制作整书、翻译对白 | [使用指南](guide.md) · [原文直读](guide.md#原文直读) · [多角色配音](guide.md#多角色配音) · [翻译听书](guide.md#翻译听书) |
| 边听边配、调整节奏、查看中断原因 | [连续收听](guide.md#连续收听) · [播放间隔与响度](pacing.md) · [息屏制作与诊断](guide.md#息屏制作与诊断) |
| 修正错读、释放空间、导出整套书 | [修订与重配](guide.md#修订与重配) · [压缩录音](guide.md#压缩录音) · [导出有声书](guide.md#导出有声书) |

## 模型与声音

| 想做什么 | 操作指南 |
| --- | --- |
| 选模型、估算用量 | [LLM 语言模型](guide.md#llm-语言模型) · [TTS 语音合成](guide.md#tts-语音合成) · [用量和费用](计费.md) |
| 给旁白和角色分别配音 | [自动选声](automatic-casting.md) · [各模型如何选声](automatic-casting.md#各模型如何选声) · [专属音色设计](voice-design.md) |
| 使用局域网语音模型 | [AudioCppHub](AudioCppHub.md) · [BreezeTTS 2](BreezeTTS.md) |
| 安装音效包、调节音量、逐句编辑音效 | [沉浸音效使用指南](immersion.md) |

[项目首页](../README.md) · [用户协议](../app/src/main/assets/user-agreement.txt) · [音频资源许可](../AUDIO-LICENSE.md) · [隐私与安全](../SECURITY.md)
