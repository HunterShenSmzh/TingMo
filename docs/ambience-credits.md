# 听墨环境音素材

第三版包含 14 段立体声循环。户外小雨、窗边听雨、海浪、风吹树叶、林间鸟鸣和夏夜虫鸣已用 OpenAI Sound 独立重制，保留原编号。摆钟滴答和绿皮火车也由 OpenAI Sound 生成。远雷、飞瀑、池塘蛙声、树叶沙沙、壁炉炉火和喷泉水声为听墨程序拟音。

本版适用[音频资源非商业许可](../AUDIO-LICENSE.md)。每条素材的来源见分包内的 `CREDITS.md`。重建本版请参阅[维护资源包](immersion.md#维护资源包)。

## 旧版录音与授权

以下仅供核对第一、二版的历史录音。这些录音均未收录在第三版中。

以下各项的原作者页面均标有 [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/deed.zh-hans) 授权。感谢录音者开放作品。点击作品名可以查看原作者、录制说明和授权信息。

| 环境音 | 原作 | 录音者 | 循环时长 |
| --- | --- | --- | --- |
| 户外小雨 | [Soft rain.WAV](https://freesound.org/people/barkenov/sounds/640655/) | barkenov | 45 秒 |
| 窗边听雨 | [rain against window 2](https://freesound.org/people/bastipictures/sounds/243781/) 和上方的户外小雨 | bastipictures、barkenov | 45 秒 |
| 海浪 | [Calm ocean waves](https://freesound.org/people/SamsterBirdies/sounds/578524/) | SamsterBirdies | 45 秒 |
| 风吹树叶 | [Soft Wind in the Trees - Leaves rustle](https://freesound.org/people/Borgory/sounds/751473/) | Borgory | 33 秒 |
| 林间鸟鸣 | [Forest ambience with singing birds](https://freesound.org/people/priesjensen/sounds/488328/) | priesjensen | 45 秒 |
| 夏夜虫鸣 | [Southern Summer Evening Ambience with Crickets 5](https://freesound.org/people/RyanKingArt/sounds/746366/) | RyanKingArt | 39 秒 |

每段录音都经过选段、滤波、音量调整和首尾交叉淡化。窗边听雨还混入了经过低通滤波的户外小雨，让远处的雨幕和近处落在玻璃上的雨滴同时可闻。

## 复现环境音包

以下步骤供制作资源包的维护者使用。听书时无需安装这些工具。

1. 准备 Python 3.10 或更高版本、带有 libmp3lame 的 FFmpeg。
2. 在上表原作页面逐一确认授权。取页面分享区提供的高质量 MP3 预览文件（文件名以 `-hq.mp3` 结尾）。按页面上的录音编号重命名，例如 `640655.mp3`，放到同一个素材目录。完整 WAV、低质量预览和重新编码过的 MP3 与脚本记录的校验值不同。
3. 在仓库根目录执行以下命令。把 `source-dir` 换成素材目录，把 `output-dir` 换成一个新的输出目录。

```sh
python tools/ambience/build.py source-dir output-dir
```

[制作脚本](../tools/ambience/build.py)会先比对各份原始文件的 SHA-256，再输出 44.1 kHz 单声道、96 kbps 的 MP3，校验解码后的时长、音量、峰值和循环接缝。输出目录里的 `pack` 存放成品，`manifest.json` 记录每个文件的大小、时长、平均电平和 SHA-256。不同版本的编码器可能产生不同的文件，请以实际成品校验值为准。
