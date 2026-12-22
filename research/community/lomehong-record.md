# record — QS668 / CB08 录音笔处理程序（lomehong/record）

![社区封面](img/07-lomehong-record.png)

- 仓库：<https://github.com/lomehong/record>
- 作者：lomehong
- 数据：Python；25 个文件；**36 star / 16 fork（社区最高，占 8 个项目总 star 的一半以上）**；**无 LICENSE 文件**；仓库创建 2026-07-28，最近推送 **同日 2026-07-28**（建库 5 分钟后即定型，此后未再更新）
- 定位：*协议研究的参考实现*——REPL + Web 双界面，覆盖协议全部 4 个命令类型

## 1. 定位与目标用户

README：「基于《CB08 通讯协议 V1.0》（`docs/协议.md`）实现的录音笔 BLE 桌面处理程序：Python + bleak，提供**命令行 REPL** 和 **Web 控制台**两套界面，覆盖协议全部 4 个命令类型，并集成本地离线语音转文字（FunASR SenseVoiceSmall）。已在真机（QS668，广播名 CB08）上完整验证」（`README.md:3-7`）。

**目标用户**：想"把录音笔当外设来研究/调试"的开发者。它的 `raw`/`rawframe`/`smoke` 三个命令明确服务于协议逆向与排障。

**社区地位**：它是这份协议的**最早公开 Python 实现之一**，`uui77/NextProto` 的 README「参考」一节直接写「协议源项目：lomehong/record」（`uui77/README.zh.md:416`）。star/fork 比（36/16）说明它被大量当作起点 fork 出去。

## 2. 技术栈

| 层 | 技术 | 证据 |
|---|---|---|
| BLE | `bleak>=0.22`（**核心依赖只有这一个**） | `requirements.txt` |
| ASR（可选） | `funasr>=1.1.0` + `modelscope` + `torch>=2.0` + `torchaudio` | `requirements-asr.txt` |
| Web（可选） | `fastapi>=0.110` + `uvicorn>=0.29` | `requirements-web.txt` |
| 前端 | 原生 HTML/JS/CSS，**无构建工具链** | `web/`（3 个文件） |
| 测试 | `unittest`，40 项，**无需真机、无需蓝牙**（FakeTransport） | `tests/`（4 个文件）；`README.md:143-157` |

依赖分层是它最漂亮的设计之一：核心只需 bleak，转写和 Web 各自独立可选，**不装也不会崩**。

## 3. 功能清单

（`README.md:9-19` 功能表 + `:90-124` 命令参考）

1. **设备信息**：电量 / 容量 / 固件 / 授权码 / 时间同步（连接后自动）。
2. **文件操作**：列表、WAV/OPUS 下载（候选名回退）、**断点续传**、`2-12` 分段下载、单个/全部删除（二次确认）。
3. **实时转写**：实时音频推流（OPUS 码流落盘）、暂停/继续/停止。
4. **录音控制**：远程开始/保存/暂停/继续，状态/时长/文件名查询，增益查询与设置。
5. **本地离线转文字**：SenseVoiceSmall + VAD，结果存同名 `.txt`。
6. **调试**：`smoke` 只读安全巡检、`raw`/`rawframe` 任意封包直发、机身按键事件监听。
7. **Web 界面**：以上全部功能的浏览器版 + 下载进度条 + WAV 在线试听 + WebSocket 实时事件推送。

## 4. 实现方法

### 4.1 BLE 协议层

`recorder/protocol.py`（13.2 KB）：帧构造、流式解析、CRC、文件列表解码、WAV 检查。

- 帧 `[0x5A][SEQ][CRC:2B LE][LEN:2B LE][DATA=TYPE+CMD+PARAMS]`；CRC 范围 = LEN 原始 2 字节 + DATA（`README.md:128-129`）。
- **AE22/AE23 各自独立的流式解析缓存**，支持半帧/多帧/**噪声重同步**，`LEN>8192` 视为假帧头（`README.md:131`）。→ 独立缓存这条与 open-protocol 的"Ae22 与 AE23 必须各自组帧，不能共用一个字节缓存"完全一致（`open-protocol docs/protocol.zh-CN.md:160`），是踩过坑的共识。
- 文件列表：`count:4B BE + N×28B(time:4B BE + size:4B BE + name:20B)`（`README.md:134`）。
- **超时策略（本项目把常量写进代码，最可抄）**：

| 常量 | 值 | 位置 |
|---|---|---|
| `CMD_TIMEOUT` | 5.0 s | `recorder/device.py:26` |
| `LIST_IDLE_TIMEOUT` | 1.2 s | `device.py:27` |
| `DOWNLOAD_IDLE_TIMEOUT` | 12.0 s | `device.py:28` |
| `DELETE_RESP_TIMEOUT` | 3.0 s（旧固件可能不回） | `device.py:29` |

### 4.2 传输

`recorder/ble.py`（5.9 KB）：bleak 封装，**MTU 分片 / 整帧单写**双模式；`scan compat` 可列出"广播不带服务 UUID"的固件（`README.md:94-95`）——这是对非标准固件的实用妥协。

### 4.3 ASR 引擎

`recorder/asr.py` 仅 78 行，是"最小可用本地 ASR"的范本：

```python
_model = AutoModel(
    model="iic/SenseVoiceSmall",
    vad_model="fsmn-vad",
    vad_kwargs={"max_single_segment_time": 30000},   # VAD 单段最长 30s
    device="cpu",
    disable_update=True,
)
```

（`asr.py:45-51`）

- `use_itn=True`（数字/标点正规化）、`batch_size_s=60`、`merge_vad=True`、`merge_length_s=15`（`:58-66`）。
- 输出用 `rich_transcription_postprocess()` 去掉 `<|zh|><|NEUTRAL|>` 等情绪/事件标记（`:69-71`）。
- 模型单例 + 线程池执行，**不阻塞 BLE 事件循环**（`:74-78`）。
- 关键前提：下载得到的 WAV 为 16000 Hz/16bit/单声道，**正好是 SenseVoice 标准输入，无需重采样**（`:7-8`）——这是 CB08 现有的下载格式，直接可用。

### 4.4 LLM

**没有 LLM**。这是它与 uui77/NextProto（在它基础上加了 `llm.py` 摘要）的主要差距。

### 4.5 存储与同步

- 下载落 `./downloads`（`-o` 可改）；同名文件自动加 `_时长s_大小` 后缀，**不覆盖**（`README.md:138`）。
- 转写结果存同目录同名 `.txt`。
- 无云同步、无数据库、无索引——纯文件。

## 5. 设计亮点

1. **「可调试性」被当成一等公民**：
   - `smoke` **只读巡检**（电量/容量/固件/授权码/录音状态/时长/文件名/增益/文件列表），一次跑完且不写入任何东西（`README.md:101-102`、`cli.py:223`）；
   - `raw <type> <cmd> [hex]` 按协议封包发任意命令；
   - `rawframe <完整帧hex>` 直接发完整帧，用于**抓包复现**（`cli.py:70`）。
   → 这三个命令是逆向新固件时的黄金组合。
2. **依赖三层分离**：核心只有 bleak；`requirements-asr.txt`、`requirements-web.txt` 各自可选，且 `test_asr.py` 专门测"依赖缺失时的兜底"（`README.md:155`）。→ **降级路径有测试**，非常少见。
3. **无设备单测 40 项**：`FakeTransport` 模拟设备端到端，能测"请求应答匹配、多帧列表组装、下载会话与候选名回退、续传不换名、分段下载、删除兼容"（`README.md:150-157`）。→ **协议层测试可以完全离线**，这是最难做好的一点。
4. **超时常量集中声明**：`device.py:26-29` 四个常量加注释，任何人读代码就知道边界值。
5. **与厂家测试页逐段比对**：`docs/vendor_page/` 存档了 `https://nextproto.top/qs668/` 的源码（`app.js` 35.6 KB），README 称"核心协议逻辑互相印证"（`README.md:140-141`）。→ 交叉验证方法论值得学习。
6. **真机 36B 帧逐字节复现测试**：`test_protocol.py` 里有"协议 7.3 节真机 36B 帧逐字节复现"（`README.md:151`），把抓包固化成回归用例。

## 6. 不足与限制（均有证据）

1. **无 LICENSE 文件**：仓库根目录无 LICENSE/COPYING。→ **不能直接复制代码**，即便它是全社区最被 fork 的参考实现。这是最大的法务风险。
2. **一次性投递、无维护**：创建 `2026-07-28T15:05:09Z`，最近推送 `2026-07-28T15:10:38Z`（GitHub API），相隔 5 分钟。→ 之后 3 个多月无任何更新，issue/PR 无人处理。
3. **依赖重量级**：转写依赖 `funasr + torch + torchaudio`，首次下载模型约 900 MB（`README.md:62-63`）；README 还专门记录 `torchaudio` 与 `torch` 版本必须配对否则 `WinError 127`（`:60-61`）——典型的依赖地狱。
4. **无 LLM/无结构化产物**：转写只输出纯文本 `.txt`，没有纪要/待办/说话人（`asr.py` 全文无相关调用）。
5. **无去重/无增量**：重复 `transcribe` 会重复跑模型。
6. **桌面端定位**：bleak 依赖系统蓝牙适配器；`smoke`/`raw` 面向开发者，普通用户无法使用。
7. **无 Web 安全加固之外的运维能力**：无鉴权、无端口保护（`--web` 默认 `127.0.0.1:8000`，仅本机可见——这是合理默认，但若改绑 0.0.0.0 则无任何认证）。

## 7. 对我方两套应用的借鉴点（可落地）

### → CB08 安卓端（"最小改动、最大收益"的借鉴来源）

| 借鉴点 | 落到哪个 Tab | 具体做法 |
|---|---|---|
| **四个超时常量** | 状态/文件/控制 Tab | 直接把 5.0 / 1.2 / 12.0 / 3.0 写进 CB08 协议层常量类并加注释（CB08 现在散落各处）。这几个值与 open-protocol、uui77、kardo 三处独立实现一致，可作为**行业共识值**直接采用。 |
| **`smoke` 只读巡检** | 状态 Tab | 现在 CB08 必须逐项点"电量/容量/固件/授权码"才看到。可加一个"一键体检"按钮：串行跑完所有只读命令 + 文件列表，输出一份可复制的报告。**对客户支持价值极高**（配合现有"复制日志"）。 |
| **`scan compat` 兼容模式** | 状态 Tab（扫描） | CB08 现在只扫带 0xAE20 广播的设备（`使用说明.md:37`）。加"显示全部有名设备"兜底，可救"固件 UUID 与标准不符"的场景（CB08 FAQ 里已有此问题，`使用说明.md:139`）。 |
| **`raw` / `rawframe` 调试命令** | 状态 Tab（开发者选项） | 隐藏入口里加"发送任意帧"，用户/开发者可复现抓包。CB08 已有通讯日志，但只能看不能发。 |
| **WAV 头 + 声明长度校验** | 文件 Tab | CB08 已做"校验 WAV 文件头"，可对齐 record 的 `inspect_wav()`：**声明长度必须等于实际长度**才算完整（open-protocol `:135` 同款要求）。 |
| **sensevoice 最小接入** | 转写 Tab（本地模式） | CB08 下载的就是 16 kHz/16bit/单声道 WAV，**无需重采样**即可喂 SenseVoice。若在服务端/局域网做本地转写，这段 78 行代码是最短路径。 |
| **依赖分层 + 降级测试** | 转写 Tab | 本地 ASR 依赖装不上时，明确降级到"仅联网转写"或"仅保存"，并为降级路径写测试。 |

### → EchoTrail

| 借鉴点 | 落到哪个能力 | 具体做法 |
|---|---|---|
| **FakeTransport 无设备测试法** | 录音同步/协议层 | EchoTrail 若接设备，用同一手法：造一个假设备端到端跑通"列表→下载→转写→落库"，不依赖真机，进 CI。 |
| **`smoke` 巡检 → 诊断报告** | 设备连接诊断 | 客户拜访现场出问题时，"一键体检 + 可复制报告"比"请描述现象"高效得多。 |
| **依赖可选 + 兜底测试** | 本机优先架构 | EchoTrail 的"本机优先"必然面临"本机缺模型/缺依赖"，照 record 的三层 requirements + 兜底测试组织。 |
| **超时共识值** | 设备同步 | 5/1.2/12/3 秒四档可直接复用。 |

## 8. 证据清单

| 结论 | 证据 |
|---|---|
| 覆盖协议全部 4 类命令 | `README.md:3-19` |
| 超时常量 | `recorder/device.py:26-29` |
| 独立解析缓存/噪声重同步/8192 | `README.md:131`；`recorder/protocol.py` |
| `scan compat` | `recorder/cli.py:149-156`；`README.md:94-95` |
| `smoke` 只读巡检 | `recorder/cli.py:223`；`README.md:101-102` |
| `raw`/`rawframe` | `recorder/cli.py:70`；`README.md:121-124` |
| SenseVoice 最小接入 | `recorder/asr.py:45-78` |
| 依赖三层 + 兜底测试 | `requirements*.txt`；`tests/test_asr.py`；`README.md:50-63,155` |
| 40 项无设备单测 | `README.md:143-157`；`tests/` |
| 厂家测试页存档 | `docs/vendor_page/`（`app.js` 35.6 KB） |
| 无 LICENSE | 仓库根目录文件树无 LICENSE |
| 一次性投递 | GitHub API `created_at=2026-07-28T15:05:09Z`、`pushed_at=2026-07-28T15:10:38Z` |
| 36 star / 16 fork | GitHub API `_meta.json` |

## 9. 未验证 / 推测

- **未验证**：40 项单测未实际执行（仅读代码与 README）。
- **未验证**：`docs/vendor_page/` 存档与线上 <https://nextproto.top/qs668/> 当前版本是否一致（可能已迭代）。
- **推测**：`uui77/NextProto` 的 `desktop/recorder/` 派生自本仓库（依据：uui77 README 自述"协议源项目"、两仓库 `recorder/` 文件名与职责一一对应）。
