# NextProto QS668 完整蓝牙方案（uui77/NextProto）

![社区封面](img/04-uui77-nextproto.png)

- 仓库：<https://github.com/uui77/NextProto>
- 作者：uui77
- 数据：Python（桌面）+ JavaScript（微信小程序）；62 个文件；7 star / 2 fork；**MIT**；最近推送 2026-08-31
- 定位：*一份协议、两套端*——桌面 Python 全功能版 + 微信小程序随身版
- **本地克隆核验**：工作区 `D:\project\dsh\record cards web\` 即本仓库克隆，关键文件 SHA-256 与 GitHub zip **逐字节一致**（`README.md`=4c881459…、`desktop/recorder/protocol.py`=1578ba60…、`desktop/recorder/asr.py`=b1893c54…、`miniprogram/utils/ble.js`=db5255f6…）。本次以 GitHub 仓库为准。

## 1. 定位与目标用户

README：「蓝牙连接 QS668 AI 录音笔，支持文件管理、实时录音、语音转写（ASR）、AI 摘要生成。提供 PC 桌面版和微信小程序版」（`README.zh.md:3`）。

**目标用户**：想在电脑上完整操控录音笔的极客 + 想在手机上"扫一扫就能用"的普通用户。它用**双端**覆盖了"能力完整"与"随手可用"这对矛盾。

值得注意：README「参考」一节明确写「协议源项目：lomehong/record」（`README.zh.md:416`）——它是在 `lomehong/record` 基础上扩展双端，两者的 `desktop/recorder/` 目录结构高度相似。这是社区内的**谱系关系**，不是巧合。

## 2. 技术栈

| 端 | 技术 | 证据 |
|---|---|---|
| 桌面 BLE | `bleak>=0.22` + `winsdk>=1.0.0b10`（Windows 原生配对 WinRT） | `desktop/requirements.txt` |
| 桌面 ASR | **`funasr-onnx>=0.4.0`**（ONNX 量化，非 torch 版 FunASR） | `desktop/requirements-asr.txt` |
| 桌面 Web | FastAPI + uvicorn + WebSocket | `desktop/requirements-web.txt`；`desktop/recorder/web.py`（80 KB） |
| 桌面 UI | 原生 HTML/JS/CSS（`desktop/web/index.html` 48 KB、`app.js` 135 KB、`style.css` 56 KB） | 文件树 |
| 小程序 | 原生 WXML/WXSS/JS，微信 BLE API | `miniprogram/` |
| 打包 | PyInstaller（`build.spec`、`build.bat`），ffmpeg 随包 | `desktop/build.bat`；`README.zh.md:327-336` |
| 测试 | unittest，40 项、无需真机/蓝牙 | `desktop/tests/`；`README.zh.md:391-403` |

## 3. 功能清单

桌面版（`README.zh.md:48-58, 222-254`）：

1. **设备信息**：电量/容量/固件/授权码/时间同步（连接后自动）。
2. **文件**：列表、WAV/Opus 下载（候选名回退）、断点续传、分段下载（`seg`）、删除（二次确认）。
3. **实时录音**：`rt start|stop|pause|resume`，Opus 码流落盘。
4. **录音控制**：开始/保存/暂停/继续、状态/时长/文件名、增益查询与设置。
5. **语音转写**：本地离线（SenseVoiceSmall 默认 / Paraformer-zh），支持 `spk` 说话人开关、`language`、`volume_gain`。
6. **AI 摘要**：DeepSeek / OpenAI 兼容中转 / 本地 Ollama，附思维导图（markmap）。
7. **音量增益**：`auto`（峰值归一化 0.9）/`2x`/`3x`/`5x`/`off`。
8. **Ogg Opus 打包**：40 B 裸包 → 合法 Ogg/Opus；`opus-fix` 可修复历史文件。
9. **调试**：`smoke` 只读巡检、`raw`/`rawframe` 任意封包、机身按键事件监听。
10. **Web API**：19 个 REST 端点 + `/ws` WebSocket（下载进度、按键事件实时推送）。

小程序版（`README.zh.md:96-110, 340-376`）：扫描连接页 / 文件管理页 / 实时转写页；BLE 用微信 API，ASR 走**阿里云百炼 Paraformer**，摘要走 DeepSeek。

## 4. 实现方法

### 4.1 BLE 协议层

与 open-protocol 文档完全对齐，且在 `desktop/recorder/protocol.py` 里给出可读实现：

- `MAGIC = 0x5A`、`MAX_DATA_LEN = 8192`（超出视为假帧头）（`protocol.py:15-17`）。
- `SeqGenerator`、`build_frame()`、`build_command()`、`encode_filename_24()`、`build_import_request()`、`build_segment_request()`、`FrameParser`、`CrcError`（`:83-182`）。
- `decode_file_list()`：`count:4B BE + N×28B`（`:211`）；`decode_capacity()`、`decode_battery()`、`decode_record_time()`（`:229-236`）。
- `inspect_wav()` / `is_wav()`：WAV 头与声明长度校验（`:248-259`）。
- `is_epoch_timestamp()`：个别固件 time 字段是 Unix 时间戳，用启发式区分（`:265`）。
- **GATT**：AE21 写（无应答）、AE22 主通知（先订阅）、AE23 按键通知；**各自独立流式解析缓存**，支持半帧/多帧/噪声重同步（`README.zh.md:383`）。
- **超时策略表**：普通命令 5 s；列表无 `2-18` 收尾帧时空闲 1.2 s；下载空闲 12 s；删除应答 3 s（旧固件可能不回）（`README.zh.md:160-167`）。

### 4.2 传输

- 桌面：bleak。Windows 上额外用 `winsdk` 的 `_pair_via_winrt` 做原生配对——`requirements.txt` 注释明说「缺失会导致连接失败」。
- 小程序：`wx.createBLEConnection` → 发现 AE20 → **`wx.setBLEMTU(247)` 协商 MTU（失败降级 23）** → `wx.notifyBLECharacteristicValueChange` 订阅 → `wx.writeBLECharacteristicValue`（`miniprogram/utils/ble.js:116-324`）。

### 4.3 ASR 引擎（桌面 = 本地 ONNX；小程序 = 云端）

桌面 `desktop/recorder/asr.py`（28.6 KB）是本项目最有价值的部分：

- 两模型：`danieldong/sensevoice-small-onnx-quant`（242 MB ONNX）、`iic/speech_paraformer-large_…-onnx`（889 MB）（`asr.py:51-65`）。
- **不依赖 modelscope 库**：`_download_model()` 先用 `modelscope.hub.snapshot_download`，失败则**逐文件直链下载**，ModelScope 失败再回退 HF 镜像（`asr.py:218-295`）。→ 对国内网络环境鲁棒性设计。
- 推理：`funasr_onnx.SenseVoiceSmall / Paraformer / Fsmn_vad`（`:303-355`）。
- **音频预处理链**（`:552-625`）：raw Opus（无 `OggS` 头）先包 Ogg → pydub/soundfile 解码 → 重采样 16 kHz 单声道 → **音量增益**（`auto` 峰值归一化到 0.9；近乎静音则跳过，`:511-548`）。
- **结果清洗**：
  - SenseVoice：去 `<|zh|><|NEUTRAL|>` 特殊 token（`:420-431`）；
  - 长 VAD 段（10–20 s）**按标点拆子段**并分配时间（`_split_segment_by_punctuation`，`:432`）；
  - Paraformer：去 `[preds:...]` 标记（`:490-510`）。
- **说话人**：campplus 完整分离；失败时**退化方案**——「按段序号交替分配 0/1」（`:728-778`）。这是一个诚实的降级设计（虽然粗糙）。
- **模型一致性**：配置变更自动重载（`:369-380`）。

小程序 `pages/transcribe/transcribe.js`：POST `https://dashscope.aliyuncs.com/compatible-mode/v1/audio/transcriptions`，默认 `paraformer-1`（`:205-212`）；摘要 POST `https://api.deepseek.com/v1/chat/completions`（`:267-268`）。**API Key 存小程序本地**。

### 4.4 LLM

`desktop/recorder/llm.py`（13.9 KB）：

- 三 provider：`deepseek`（默认 `https://api.deepseek.com`、`deepseek-chat`）、`relay`（任意 OpenAI 兼容）、`ollama`（`http://127.0.0.1:11434/v1`，完全离线）（`llm.py:28-42`）。
- 配置持久化在 `downloads/.llm_config.json`（`:62-88`），`as_safe_dict()` 用于对外暴露时脱敏。
- `SUMMARY_SYSTEM_PROMPT`（`:149`）——**与 kardo 的 prompt 结构几乎相同**（title/summary/key_points/todos/decisions/mindmap），说明这是社区里流传的纪要模板。
- `_extract_json_block()` 容错解析（`:178`）；**过长文本截断**（`:216`，注释："DeepSeek 支持 128k，但为了省 token + 速度，3 万字符约等于 2 万字够用"）。
- Ollama 连接失败给出可操作提示「请确认已安装并启动：ollama serve」（`:123-125`）。

### 4.5 存储与同步

- 下载文件落 `./downloads`（`-o` 可改）；同名文件自动加 `_时长s_大小` 后缀，**不覆盖已有文件**（`README.zh.md:386`）。
- LLM 配置 / 密钥存在 `downloads/.llm_config.json`。
- **无云同步**；小程序与桌面之间不共享数据（`README.zh.md:94-110` 对比表无同步项）。

## 5. 设计亮点

1. **双端覆盖一对矛盾**：桌面版「本地 ONNX、0 元、功能全」+ 小程序「扫码即用、~10 元/月、随身」。并且明确列出**费用估算表**（`README.zh.md:367-374`），把成本讲清楚，这在社区里少见。
2. **裸 Opus → Ogg/Opus 容器修复**：`Qs668OggOpusWriter` 按 RFC 7845 用 **48 kHz granule**（每包 960 sample = 20 ms）、每 50 包（≈1 s）刷一页、带 Ogg CRC，关闭时写 EOS（`protocol.py:278-448`）。还有 `opus-fix` CLI/API 修复历史文件——**解决了"实时录音文件不能播放"这个普遍问题**。
3. **音量增益**：`auto` 峰值归一化到 0.9（不削波的最大音量），直接提升低音量录音的识别率（`README.zh.md:301-309`、`asr.py:511-548`）。
4. **下载鲁棒性**：模型下载三级回退（modelscope 库 → ModelScope 直链 → HF 镜像），不把用户卡在"装不上 modelscope"。
5. **超时策略显式化**：5 s / 1.2 s / 12 s / 3 s 四档写进文档，且与 `lomehong/record` 一致——说明这些数字是踩坑后的共识值。
6. **小程序 MTU 协商 + 降级**：`setBLEMTU(247)` 失败降级 23，避免部分机型直接连不上（`ble.js:190-196`）。

## 6. 不足与限制（均有证据）

1. **小程序把 API Key 放在客户端**：`transcribe.js` 直接在小程序里 POST 云 API，Key 存小程序本地配置。→ 有泄露风险，**不适合作为我方隐私方案的参考**。
2. **小程序必需联网 + 有月费**：README 明确「月费 ~10 元」（`README.zh.md:108, 367-374`），与本项目"本地化转写"目标相反。
3. **说话人分离有退化路径**：campplus 失败时按段序号交替分配 0/1（`asr.py:739,771-775`）。→ 失败时结果是**假标签**，但代码只 `logger.warning`，UI 层是否提示未能确认。
4. **桌面端仅 Windows/macOS 验证**：`winsdk` 依赖限 Windows（`requirements.txt`），Linux 未在文档承诺。
5. **无去重/无增量**：重复 `transcribe` 会重复识别（与 record 同源，两者都没做）。
6. **依赖较重**：桌面装 `funasr-onnx` + `fastapi`；ASR 首次下载 242 MB / 889 MB 模型（`asr.py:51-65`）。
7. **AI 摘要只有"摘要"，无证据追溯**：`SUMMARY_SYSTEM_PROMPT` 输出的是纯结论（title/summary/key_points/todos/decisions/mindmap），**不含原文时间戳锚点**。→ 这正是 EchoTrail 要做差异化的地方。
8. **协议以 `lomehong/record` 为参考，非独立源头**：若 record 有误，本仓库会继承（`README.zh.md:416`）。

## 7. 对我方两套应用的借鉴点（可落地）

### → CB08 安卓端

| 借鉴点 | 落到哪个 Tab | 具体做法 |
|---|---|---|
| **裸 Opus → 合法 Ogg/Opus 容器** | 控制 Tab（实时录音）/ 文件 Tab | CB08 若做实时推流落盘，必须按 RFC 7845 用 48 kHz granule（960/包）、每 50 包刷页、写 EOS。否则录出来的文件只能在自家 App 播。可照 `protocol.py:278-448` 实现 Kotlin 版 `OggOpusWriter`。 |
| **音量增益（峰值归一化 0.9）** | 转写 Tab（发送前预处理） | 上传前先做 `auto` 增益，能显著改善低音量录音的云端识别率；Android 端用 `MediaExtractor`+PCM 处理即可，无需 ffmpeg。 |
| **MTU 协商 + 降级** | 状态 Tab（连接流程） | 连接后先 `requestMtu(247)`，失败静默降级 23；CB08 现仅在"下载失败"时提示"确认 MTU 正常（重新连接一次）"（`使用说明.md:140`），可改为自动重协商。 |
| **模型/资源下载三级回退** | 转写 Tab（若加本地模型下载） | modelscope 库 → 直链 → 镜像，逐文件校验；对国内网络比单一源可靠。 |
| **超时四档** | 文件 Tab / 状态 Tab | 普通命令 5 s、列表 1.2 s 空闲、下载 12 s 空闲、删除 3 s——可直接作为 CB08 协议层默认值。 |

### → EchoTrail

| 借鉴点 | 落到哪个能力 | 具体做法 |
|---|---|---|
| **「summary 无证据锚点」的反面教材 + 双端成本意识** | 「原文证据可追溯」+ 产品定价 | uui77 的纪要只有结论没有时间戳锚点，这正是 EchoTrail"可追溯"要补的缺口；同时其费用估算表的写法值得抄进 EchoTrail 的"本机优先"成本论证（0 元 vs 云 ~10 元/月）。 |
| **Ogg/Opus 容器规范** | 录音同步 | 若 EchoTrail 接收 CB08/QS668 的实时流，必须正确封装容器，否则浏览器 `<audio>` 播不了。 |
| **三 provider LLM 抽象** | AI 引擎可插拔 | deepseek/relay/ollama 三档 + 配置脱敏 + 可操作错误提示，是 EchoTrail "本机优先但允许自配云端"的现成接口形状。 |
| **按标点拆长 VAD 段** | 证据粒度 | EchoTrail 的"原文证据"需要细粒度句子。VAD 段常 10–20 s，按标点拆子段并分配时间（`asr.py:432-489`）可让证据锚点落到句级而非段级。 |

## 8. 证据清单

| 结论 | 证据 |
|---|---|
| 协议实现/超时表 | `desktop/recorder/protocol.py:15-265`；`README.zh.md:124-167` |
| Ogg Opus 容器（48k granule/50 包） | `desktop/recorder/protocol.py:278-448`；`README.zh.md:311-325` |
| 本地 ONNX 双模型 + 三级下载回退 | `desktop/recorder/asr.py:51-65,218-295` |
| 音量增益 | `desktop/recorder/asr.py:511-548`；`README.zh.md:301-309` |
| 标点拆子段 | `desktop/recorder/asr.py:432-489` |
| 说话人退化方案 | `desktop/recorder/asr.py:739,771-775` |
| LLM 三 provider + prompt | `desktop/recorder/llm.py:28-42,149-178,216` |
| 小程序云 ASR/MTU/Key 在端侧 | `miniprogram/pages/transcribe/transcribe.js:205-268`；`miniprogram/utils/ble.js:190-324` |
| 月费估算 | `README.zh.md:108,367-374` |
| MIT | `LICENSE`（1062 bytes）；GitHub API `MIT` |
| 本地克隆一致性 | `_cmp.py` 输出四文件 SHA-256 相同 |

## 9. 未验证 / 推测

- **未验证**：小程序在 iOS/Android 微信上的实际 MTU 与连接成功率（无真机）。
- **未验证**：`winsdk` WinRT 配对是否为必需（仅 requirements 注释声称；未在无 winsdk 环境实测）。
- **推测**：`desktop/recorder/*` 源自 `lomehong/record`（依据：README 自述"协议源项目"、目录结构同名同构），两者差异主要在多出 `asr.py`/`llm.py`/`web` 前端与 Ogg 写入器。
