# QS668 AI 录音卡开放协议（nextproto1024/ai-recorder-card-open-protocol）

![社区封面](img/01-open-protocol.png)

- 仓库：<https://github.com/nextproto1024/ai-recorder-card-open-protocol>
- 作者：nextproto1024（仓库首页与 README 均指向厂商站点 <https://nextproto.top/qs668/>、销售邮箱 `sales@icbbuy.com`，**推断**为厂商/官方账号运营）
- 数据：Python 为主，43 个文件；13 star / 3 fork；**MIT**；最近推送 2026-10-19（8 个项目中最新）
- 定位：*协议即产品*——不卖 SDK，卖「可自行实现的底层协议文档」

## 1. 定位与目标用户

README 自述「主打开放底层蓝牙协议，不只是开放 SDK」。目标用户明确列了 6 类：做录音卡 App 的开发者、要把录音卡接进自有系统的团队、研究 BLE 录音硬件协议的人、需要实时音频/文件导入/转写的行业项目、搜 "recording card SDK" 的开发者、以及要买样机做海外测试的客户。

**证据**：`README.zh-CN.md:21-34`（"项目定位"/"适合谁"两节）。

判断：这是**整个社区的事实标准源头**——其余 6 个仓库的协议实现都能与本仓库的协议文档逐条对齐（后文验证）。

## 2. 技术栈

| 层 | 技术 | 证据 |
|---|---|---|
| 协议文档 | Markdown 中英双语（README、`docs/protocol*.md`、`docs/data-relationship*.md`、`docs/skill*.md`、`docs/roadmap*.md`） | 文件树 |
| Web 调试台 | 原生 JS + Web Bluetooth API（无框架、无构建） | `website/index.html`、`website/app.js`（64 KB）、`website/styles.css` |
| JS SDK 雏形 | ES module，`node --test` 单测 | `sdk/javascript/qs668-protocol.js`（5.3 KB）、`package.json:scripts.test` |
| CLI 工具 | Python + bleak + requests | `tools/qs668-bringup.py`（24 KB）、`tools/qs668-transcribe.py`（32 KB）、`tools/requirements.txt` |
| Agent 技能 | `.agents/skills/qs668-bringup/SKILL.md` | 文件树 |

## 3. 功能清单

1. **BLE 协议公开**：UUID、帧格式、CRC-16/XMODEM、4 个 TYPE 的命令表（设备控制 / 实时音频 / 文件 / 录音控制）、接收兼容性规则。
2. **Web Bluetooth 在线调试台**（<https://nextproto.top/qs668/>，源码在本仓库）：连接、读写、帧日志、文件列表/下载、实时音频、分段提交后端 ASR。
3. **JS 协议 SDK**：`sdk/javascript/qs668-protocol.js` 提供组帧/解析/校验。
4. **Python bring-up 工具** `tools/qs668-bringup.py`：`--scan`、`--import-first --out`，把设备录音导入本地 `archive/audio/`。
5. **转写工具** `tools/qs668-transcribe.py`：云转写（见下），产出带 YAML front-matter 的语料 markdown 到 `archive/corpus/`。
6. **数据关系文档** `docs/data-relationship.zh-CN.md`：电脑/手机/录音卡三者的数据归属与流向。
7. **Agent 接入技能**：让 Codex/Cursor 通过 CLI 把录音导入语料库。

## 4. 实现方法

### 4.1 BLE 协议层（本仓库的核心资产）

- **UUID**：服务 `0000ae20-…`、写 `ae21`、通知 `ae22`、按键事件通知 `ae23`（`docs/protocol.zh-CN.md:7-12`）。
- **帧**：`HEADER(0x5A) SEQ(1B) CRC(2B LE) LEN(2B LE) PAYLOAD(TYPE CMD PARAMS)`（`docs/protocol.zh-CN.md:17-23`）。
- **CRC**：CRC-16/XMODEM，polynomial `0x1021`、init `0x0000`，计算范围 = `LEN_LO LEN_HI TYPE CMD PARAMS`，标准向量 `"123456789" → 0x31C3`（`docs/protocol.zh-CN.md:31-43`）。
- **TYPE 分组**：0 设备控制 / 1 实时音频 / 2 文件 / 3 录音控制（`:47-52`）。
- **实时音频**：`1-0` 开始 → `1-0` 回文件名 → `1-1` 回**原始 OPUS 负载，每包 40 字节、20ms 一帧** → `1-4` 状态（0 继续/1 暂停/2 停止）（`:66-83`）。文档明确标注「**转写不是本协议的一部分**」。
- **文件**：列表 `2-0`；整数**大端**，条目 28 字节 = `time_BE32 + size_BE32 + filename_fixed_20B`；导入 `2-2` 参数 = `offset_LE32 + filename_fixed_24B`（`:96-131`）。
- **三个硬约束**（对本项目最有用）：
  1. `2-2` 完整帧 36 字节，**必须一次 GATT 写入**；拆成 20+16 字节会被设备解析错，回 `2-5/1`（`:133`）。
  2. 列表文件名固定 20 字节，**超长会截断扩展名**（`note20260710-162938.opus` → `note20260710-162938.`），导入前需按 `先试 .wav → 再试 .opus → 最后原名` 回退（`:131`）。
  3. 旧固件不发 `2-18` 收尾帧，**空闲约 1.2 秒**即可认定列表结束（`:129`）。
- **接收兼容**：CRC 相符即接受；个别手表固件把列表帧 CRC 固定 `0x0000` 但 LEN/负载仍有效——可解析但记警告；CRC 既非计算值也非 0 则丢弃；LEN > 8192 视为无效帧（`:162-164`）。这条"宽进严出"策略值得照抄。

### 4.2 传输

Web Bluetooth（Chrome/Edge，必须 HTTPS 或 localhost，`README.zh-CN.md:93-105`）；Python 侧 bleak。

### 4.3 ASR 引擎

**协议仓库自身不带本地 ASR**。`tools/qs668-transcribe.py` 只支持两种**云** provider：

- `doubao`：火山引擎 `openspeech.bytedance.com/api/v3/auc/bigmodel/{submit,query}`（`:45-46`, `:398`）
- `openai`：任意 OpenAI 兼容 `/audio/transcriptions`，默认 `whisper-1`（`:173-174`, `:475-494`）
- 长音频用 ffmpeg 切块（`:300-343`），`QS668_ASR_PROVIDER` 环境变量切换。

### 4.4 LLM

无 LLM 环节。转写结果只写语料文件，不做摘要/纪要。

### 4.5 存储与同步

很有价值的一套「**语料库 with front-matter**」约定（`tools/qs668-transcribe.py:569-704`）：

- 音频放 `archive/audio/`，转写产物放 `archive/corpus/`，一一对应。
- 语料 markdown 带 YAML front-matter，含音频 **SHA-256**；`should_skip_transcribe()` 用 front-matter + sha256 判断「已转写过则跳过」（`:573-635`）。
- 这是社区里**第一个把"转写产物去重"做成文件协议**的实现。

## 5. 设计亮点

1. **「协议公开 + SDK 薄封装」的定位**：文档里反复强调「SDK 只是协议之上的薄封装，开发者可以直接用协议接入浏览器、App、桌面软件、网关或行业系统」（`README.zh-CN.md:25`）。对硬件厂，这是降低接入门槛的正确姿势。
2. **文档工程化**：中英双语对齐、每条命令都有请求/应答/取值表、给出**真实示例帧 hex**（`docs/protocol.zh-CN.md:166-173`），并把「文档没写的字段不要另编」写进正文（`:3`）——一份可执行的契约。
3. **兼容而非洁癖的解析策略**：CRC=0 的固件怪帧"解析 + 记警告"，LEN>8192 判假帧头（`:162-164`）。比严格校验更能救现场。
4. **语料库去重协议**：front-matter + sha256 决定是否跳过，天然幂等。
5. **Agent 时代的分发方式**：`.agents/skills/qs668-bringup/SKILL.md` + `docs/skill.zh-CN.md`，让 Cursor/Codex 直接照着操作，是 2026 年新出现的「文档即技能」形态。

## 6. 不足与限制（均有证据）

1. **转写不本地**：唯一的转写通道是云端（豆包/OpenAI），与本项目"隐私优先"目标相反。证据：`tools/qs668-transcribe.py:45-46,173-174` 只有云端点，无任何本地模型引用。
2. **强绑定 Web Bluetooth 的可用性**：调试台必须 Chrome/Edge + HTTPS/localhost；iOS Safari、微信内置浏览器不可用。证据：`README.zh-CN.md:94-95`。
3. **协议本身不含转写与下行业务语义**：文档明说「转写不是本协议的一部分」（`docs/protocol.zh-CN.md:83`），所以它只能是"底座"，不能直接当方案。
4. **商业属性**：README 内含购买链接、团购二维码、销售邮箱，`website/` 里还有 809 KB 的微信二维码图（`website/support-tech-1786236404240.png`），仓库同时承担营销职能，不是纯技术仓库。
5. **Web 调试台无移动端**：`website/app.js` 依赖 `navigator.bluetooth`，Android Chrome 可用但微信/小程序不行；对"随身使用"场景无解。

## 7. 对我方两套应用的借鉴点（可落地）

### → CB08 安卓端

| 借鉴点 | 落到哪个 Tab | 具体做法 |
|---|---|---|
| **协议文档作为回归基准** | 状态 Tab（通讯日志） | 把 `docs/protocol.zh-CN.md` 的四类命令表、CRC 向量 `0x31C3`、示例帧 hex 直接做成 CB08 `quality/ProtocolEdgeTest.java` 的对照表；CB08 现有 20 项协议回归可扩到覆盖每个 CMD 的请求/应答对。 |
| **CRC 宽松接收策略** | 状态 Tab | 现 CB08 对异常帧应"能解析就解析+记警告"，而非直接丢弃：`0x0000` CRC 的固件怪帧按有效处理（open-protocol `:162-164` 已给出判据）。 |
| **`2-18` 缺失时 1.2s 空闲兜底** | 文件 Tab（刷新列表） | CB08 若遇旧固件列表末尾不齐，用 1.2s 空闲判定结束，避免"列表少一条"。 |
| **语料 front-matter + sha256 去重** | 转写 Tab（结果列表） | 转写 Tab 的结果可落一个 `xxx.asr.md`（YAML 头含音频 sha256、模型、语言、耗时），重进页面时按 sha256 跳过已转写，避免重复上传付费接口。 |
| **20 字节截断名的候选回退** | 文件 Tab（下载） | 这是 CB08 已实现的点，可对齐 open-protocol 的 `wav → opus → 原名` 顺序与"仅在 code=1 且未收到数据时才换名"的严格条件（`:135`）。 |

### → EchoTrail

| 借鉴点 | 落到哪个能力 | 具体做法 |
|---|---|---|
| **front-matter 化的证据文件** | 「原文证据可追溯」 | 每条结论（观点/立场/待办）指向的原文证据，可引用「录音 sha256 + 段起止时间 + ASR 模型版本」，与 open-protocol 的语料 front-matter 同构；这正好把 EchoTrail 的"可追溯"从界面承诺变成文件级可校验契约。 |
| **协议契约意识** | 录音同步通道 | EchoTrail 若接 CB08/QS668，直接采用本仓库的 UUID/帧/CRC/命令表，避免自造协议后与固件打架。 |

## 8. 证据清单

| 结论 | 证据 |
|---|---|
| 帧格式/CRC/命令表 | `_raw/src/ai-recorder-card-open-protocol/ai-recorder-card-open-protocol-main/docs/protocol.zh-CN.md:17-164`；GitHub 同路径 |
| 36B 单写 / 20B 截断 / 1.2s 兜底 | 同上 `:129-135` |
| 转写仅云端 | `tools/qs668-transcribe.py:45-46,163-174,398,475-494` |
| 语料去重 | `tools/qs668-transcribe.py:569-704` |
| 协议不含转写 | `docs/protocol.zh-CN.md:83` |
| MIT | `LICENSE`（1067 bytes），GitHub API `license.spdx_id = MIT` |
| 厂商属性 | `README.zh-CN.md:9,13,19`；`website/purchase-qr-*.jpg` |

## 9. 未验证 / 推测

- **推测**：nextproto1024 是厂商官方账号（依据：README 商业信息、homepage 指向 nextproto.top、代码与厂商测试页一致）。未验证其仓库管理权限归属。
- **未验证**：文档声称的"接收兼容性"是否覆盖所有固件版本——只在文档中声明，仓库内无对应固件样本测试。
