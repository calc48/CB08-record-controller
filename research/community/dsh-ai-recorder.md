# dsh-ai-recorder（Cherryleave23/dsh-ai-recorder）

![社区封面](img/06-dsh-ai-recorder.png)

- 仓库：<https://github.com/Cherryleave23/dsh-ai-recorder>
- 作者：Cherryleave23
- 数据：TypeScript（DSH 插件）+ Python（BLE 守护进程）；84 个文件（含 `dsh-v0.1.1-rc.1/` 归档版与 `dsh-v0.1.5-rc.2/` 当前版）；1 star；**BSD-3-Clause**；最近推送 2026-09-16
- 定位：*把录音卡变成 DSH 会话 Agent 的耳朵*——BLE 直连收端 → 自动转写 → 按模式投递给会话 Agent

## 1. 定位与目标用户

README 第一段给出完整链路图：

```
[录音卡设备] --BLE(AE20)--> [本插件内置收端(bleak 子进程)] --agent.followup--> [DSH 会话 AGENT]
                                                                    ├─ ASR: mock / faster-whisper / whisper.cpp / OpenAI 兼容
                                                                    ├─ 模式: work / summary
                                                                    └─ 输出: 会话消息 / MD 笔记 / 历史
```

（`README.md:5-12`）

**目标用户**：已经用 DSH 工作、希望"录完音直接让 Agent 接着干活"的用户。它不是独立 App，而是**寄生在宿主 Agent 平台里的插件**——这一点决定了它的架构（宿主提供 UI 壳、HTTP 服务、会话系统，插件只做录音卡→文本→投递）。

**与其他项目的根本差异**：其余 6 个都在造"工具/App/服务"，只有这个在造**"输入法"**——把物理世界的语音变成 Agent 的一条消息。

## 2. 技术栈

| 层 | 技术 | 证据 |
|---|---|---|
| 插件宿主 | DSH 插件（TypeScript，`src/` → `lib/`） | `package.json`；`MANIFEST.md`；README「依赖闭包、装卸命令、API 契约见 MANIFEST」 |
| 构建 | `npm run build`（host）+ `npm run build:client`（client） | `build.mjs` |
| UI | React（`src/client/*.tsx`，如 `RecorderLibrary.tsx` 45 KB、`RecorderSettings.tsx` 57 KB） | 文件树 |
| BLE 收端 | Python + bleak，作为**子进程守护**被 TS 调用（JSON 行协议） | `src/layers/01-capture/ble.ts:1-18,278`；`scripts/ble_central.py`（69 KB） |
| ASR | FunASR（本地）/ Qwen3-ASR（本地 venv）/ faster-whisper / whisper.cpp / OpenAI 兼容 / mock | `src/layers/03-recognition/*`；`src/presets.ts` |
| 音频处理 | 裸 Opus 40B 包 → Ogg 容器（TS 实现）+ Python 侧解码 | `src/layers/02-preprocess/opus.ts`、`decode.ts` |
| 存储 | 文件系统三件套 + JSONL 历史 | `src/layers/04-output/session-store.ts`；`README.md:87-100` |
| 测试 | `typecheck-tmp/` 下 e2e/smoke/py 测试脚本 | 文件树 |

## 3. 功能清单

1. **蓝牙直连（无需外部中转）**：扫描/连接、电量、时间同步、文件列表、录音下载、实时转写流（`README.md:15`）。
2. **ASR 可插拔**：mock / faster-whisper / whisper.cpp / OpenAI 兼容；**无模型时自动回退 mock**，其余功能不受影响（`:16`）。
3. **两种处理模式**：`work`（转写+指令→Agent 执行）/ `summary`（生成结构化会议纪要）/ `none`（只转写不投递）（`:17-22`）。
4. **投递到 DSH 会话**：`agent.followup` 唤醒指定会话的 Agent（`:21`）。
5. **配置双层**：全局（设置页）+ 每会话覆盖（会话内面板），优先级「会话 > 全局」（`:53`）。
6. **BLE 韧性**：自动重连（每 5 s）、设备重启后随机地址变化自动重扫、**每 10 s 空载 ping 链路探活**、手动断开则不重连（`:73`）。
7. **完整本地 HTTP API**：约 30 个端点，含 `POST /api/recorder/audio|stream`、`/session/<id>/process`、`/session/<id>/revise`、`/api/recorder/ble/*`，以及兼容官方测试页的 `/api/qs668/transcribe`（`:120-159`）。
8. **SSE 事件流**：`/session/<id>/events` 推送 segment/revised/note/close（`:147`）。
9. **产品级 UI**：录音库、设置、音频播放器、工作台契约（`src/client/`）。

## 4. 实现方法

### 4.1 架构：五层管线（本项目最强借鉴点）

`src/index.ts:6-10` 的注释把分层写得清清楚楚：

```
L1 采集层   layers/01-capture     BLE 直连收端（Python/bleak 守护进程），离线下载优先 .opus
L2 预处理层 layers/02-preprocess  裸 40B Opus 包 → Ogg 容器 → 解码为 16k/mono/16bit 统一格式
L3 识别层   layers/03-recognition FunASR：离线(VAD+ASR+标点+说话人) / 实时(增量 chunk 逐字)
L4 输出层   layers/04-output      以 session_id 为主键落三件套：音频 + Markdown + 实时文本流
L5 对应关系 layers/05-session-link session_id ↔ 三件套的唯一解析入口
```

这是一个**教科书式的媒体处理管线分层**：每层只依赖上一层的数据形状（`ArchiveAudio`、`UnifiedAudio`、`RecognizedSegment`、`SessionRecord`），不跨层调用。

### 4.2 BLE 协议层

- **TS 侧不重复维护帧解析**：协议实现全部在 `scripts/ble_central.py`（69 KB Python），TS 通过 `BleCentral` 类以**JSON 行协议**驱动子进程（`ble.ts:278` `proc.stdin.write(JSON.stringify({id, cmd, ...params}) + '\n')`）。
- README 附录 B 明说：「设备侧 BLE 协议（AE20）分析见项目文档 `nextproto-ble-protocol-analysis.md`（协议实现位于 `scripts/ble_central.py`，TS 侧不重复维护帧解析）」（`README.md:193`）。
- 设备识别：广播名 `CB08` + `AE20✔` 标记（`README.md:70`）。
- 已知固件怪癖：「下载返回 code=1 → 设备文件表可能含已删除文件的过期条目（设备侧固件行为），换候选名或重新列表」（`README.md:108`）。

### 4.3 传输

- BLE 走 Python 子进程守护（宿主只管启动/重启/发命令）；TS 侧有 `known-devices.ts`（4 KB）记忆已配对设备。
- 同时提供 HTTP 入口（`POST /api/recorder/audio` 以 Base64 JSON 传音频），使**非 BLE 来源**（网页上传、其他系统）也能进同一管线（`README.md:136-139`）。

### 4.4 ASR 引擎

- **五档引擎抽象**，按"本地/外部 API"分类展示（`README.md:61`）。
- `src/presets.ts` 的 `ASR_PRESETS` 描述各预设（`presets.ts:154-197`），其中一条直接写「多语种·快速·CPU 可跑 —— **与参考项目 NextProto 同款**」（`:170`）——说明它明确参考了 uui77/NextProto 的 ASR 选型。
- 模型目录四文件约定：`model.bin`、`config.json`、`tokenizer.json`、`vocabulary.txt`（faster-whisper 格式），来源 ModelScope `pengzhendong/faster-whisper-base`（`README.md:80-85`）。
- **mock 兜底**：没有 Python/模型时回退 mock 转写，不阻塞其余功能（`README.md:106`）。
- **环境引用计数卸载**：v0.1.5 引入 `ENV_COMPONENTS` 与 `planUninstall()` / `orphanComponents()`，按预设引用计数决定是否卸载 Python 环境（`presets.ts:62-333`）。→ 插件化场景下的依赖治理，社区里独一份。

### 4.5 LLM / 投递

- **不自己做摘要，而是把"摘要"变成给 Agent 的指令**：
  - `work` 模式：`【录音转写内容】` + `【处理指令】`（用户自定义 `params.instruction`）；
  - `summary` 模式：指令固定为「请将以上录音转写内容作为会议记录处理，生成结构化会议纪要（Markdown）」；
  - 关键语义写进 README：「投递消息是结构化文本，明确分两段」「会话绑定 `meta.dshSessionId`，投递即 `agent.followup` 唤醒该会话 AGENT」（`README.md:179-187`）。
- `src/post-process.ts` 有 `BUILTIN_TEMPLATES`（Markdown 纪要 / 当作指令执行两种）与 `PromptTemplate` 结构（`post-process.ts:53-113`）。

### 4.6 存储与同步

`<DSH 数据目录>/recorder-backend/`（`README.md:87-100`）：

| 内容 | 说明 |
|---|---|
| `sessions/` | 录音会话 JSON 持久化 |
| `notes/` | 笔记 Markdown，**按月份归档** |
| `session-configs/` | 会话级配置覆盖 |
| `history.jsonl` | 转写历史 |
| `runtime-config.json` / `deliver-target.json` | 全局配置 / 默认投递目标 |
| `whisper/` | ASR 模型目录 |
| `plugin.log` | 日志 |

**三件套产物**（`layers/05-session-link/manifest.ts:19-115`）：每个 session 目录固定 `audio*` + `transcript.md` + `session.json`；`resolveArtifacts()` 负责"记录里写的文件名 vs 实际存在的文件"的解析与 fallback，`completenessOf()` 给出**齐备度标记**供列表展示。→ 「文件名为准 vs 记录为准」这个经典问题被显式建模了。

## 5. 设计亮点

1. **五层管线 + 单一数据形状**：L1→L5 分层且 TS 侧不重复实现协议，是社区里架构最清晰的项目。
2. **下载件前导字节自检（最硬核的一条）**：`decode.ts:10` 注释——「真机实测设备的 .opus 下载件**前若干字节是非确定性数据**」，于是 `probeOpusPackets()` 用 Python 侧 `opus_probe` 解出 `skipBytes`，再 `applySkip()` 丢掉前导垃圾；验收条件是 `decodedMs/expectedMs >= minRatio`（`decode.ts:94-149`）。→ 这是**只有真机踩过才写得出的代码**，对 CB08 直接可用。
3. **结构化投递协议**：「录音内容 + 处理指令」两段式，让 Agent 有稳定的解析契约，而不是塞一段自由文本。
4. **依赖引用计数**：`ENV_COMPONENTS` + `planUninstall` + `orphanComponents`，按"还有哪些预设在用"决定组件去留（`presets.ts:62-333`）。
5. **mock 兜底思想**：缺模型/缺 Python 时降级而不是报错，功能面不塌。
6. **HTTP API 齐全且含官方兼容端点**：`/api/qs668/transcribe` 直接兼容官方测试页协议（`README.md:145`），降低迁移成本。
7. **齐备度（completeness）概念**：用 `artifactsComplete()` / `completenessOf()` 把"这次录音的三件套是否齐"做成列表可见状态。

## 6. 不足与限制（均有证据）

1. **强绑定 DSH 宿主**：是 DSH 插件（`dsh plugin add file:...`，`README.md:31`），脱离 DSH 无法运行；`dsh-v0.1.1-rc.1` 与 `dsh-v0.1.5-rc.2` 两个版本目录分别适配不同 DSH 内核（`:113-116`）→ **宿主升级会打破插件**，维护成本高。
2. **依赖 Python 环境**：BLE 与 ASR 都靠本机 Python + 自动 `pip install bleak`（`README.md:69`），Windows 上还需处理解释器探测（`index.ts:206-212` 的 `pythonCandidates`）。→ 对普通用户有隐性门槛。
3. **默认走 faster-whisper-base，不是中文最优**：默认模型目录就叫 `whisper/faster-whisper-base`（`README.md:80`），而 QS668 中文场景 SenseVoice 更强；好在可切 FunASR/Qwen3-ASR。
4. **硬件广播窗口问题**：README 承认「该卡低功耗间歇广播（可能 10-30s 无广播）」「信号弱时 RSSI < -85 请贴近电脑」（`:74`）——**硬件层缺陷无法靠软件根治**。
5. **单 star、单人维护**：无 CI/issue 沉淀；两套版本目录并存说明重构仍在进行（`dsh-v0.1.1-rc.1` 与 `rc.2` 并存，且 `rc.2` 里含 `__pycache__/*.pyc` 被误提交，见文件树 `scripts/__pycache__/*.pyc` 共 3 个文件、约 160 KB）。→ 工程卫生有瑕疵。
6. **转写质量无评测**：未见 WER/准确率测试或中文样本回归；`typecheck-tmp/` 只有 smoke/e2e 脚本。
7. **投递依赖宿主 Agent 能力**：`work` 模式效果完全取决于用户配的 Agent，插件本身不保证产物质量。

## 7. 对我方两套应用的借鉴点（可落地）

### → CB08 安卓端（借鉴价值仅次于 kardo）

| 借鉴点 | 落到哪个 Tab | 具体做法 |
|---|---|---|
| **`opus_probe` 前导字节自检** | 文件 Tab（下载） | CB08 现有"下载后校验 WAV 文件头，头部损坏就丢弃"（`使用说明.md:80`）。对 Opus 下载件应升级为：先用解码器探针解出"可解码时长/期望时长"，比值 ≥ 阈值才算成功，并丢弃确定的 `skipBytes` 前导垃圾。**注意：CB08 的"重复下载同名文件加 (1)(2)"应改为先探测、能修就修。** |
| **五层管线（L1–L5）职责切分** | 全局架构 | 把 CB08 的代码按 采集/预处理/识别/输出/会话对应 分层：协议与 BLE 在 L1、WAV/Opus 归一到 L2、ASR 在 L3、`下载/RecordCard` 产物与记录在 L4、文件名↔记录唯一解析在 L5。CB08 现状是"页面直接调协议"，分层后本地 ASR 才插得进去。 |
| **三件套 + 齐备度标记** | 文件 Tab / 转写 Tab | 每条录音一条记录：音频 + `transcript.md` + `record.json`；列表上用标记显示"缺音频/缺转写"，替代现在的"下载了但转写列表看不到"的割裂（CB08 已知问题：重装后列表为空，`使用说明.md:151`）。 |
| **结构化投递两段式** | 转写 Tab（若接 Agent/纪要） | 若 CB08 未来接纪要 Agent，消息体固定为 `【录音转写内容】` + `【处理指令】`，比自由 prompt 更可测。 |
| **自动重连 + 链路探活** | 状态 Tab | 现 CB08 是"连接失败自动重试 3 次"（`使用说明.md:43`）。可加：断连后 5 s 重连 + 10 s 空载 ping（解决 Windows/Android 上"信号丢了但不回调断连"的问题）。 |
| **mock 兜底** | 转写 Tab | 本地模型不可用时明确降级到"仅上传/仅保存音频"，而不是整页报错。 |

### → EchoTrail

| 借鉴点 | 落到哪个能力 | 具体做法 |
|---|---|---|
| **session_id 为唯一主键 + 三件套齐备度** | 存储与同步 | EchoTrail 的"本机优先"需要一个稳定的本地会话主键与产物完整性状态；照搬 L4/L5 的 `session_id ↔ 三件套` 解析与 `completenessOf()`。 |
| **两段式投递协议** | Agent/纪要管道 | EchoTrail 若要调 Agent，用「原文证据段」+「处理指令」两段式，天然支持"结论必须能指回原文"。 |
| **按月份归档的 Markdown 笔记库** | 记忆库 | `notes/` 按月份归档的朴素做法，正好匹配"客户拜访记忆库"的时间轴浏览。 |
| **依赖引用计数卸载** | 桌面端安装器 | 若 EchoTrail 有桌面端装本地模型，可照 `planUninstall/orphanComponents` 设计"按预设引用计数保留/清理组件"。 |

## 8. 证据清单

| 结论 | 证据 |
|---|---|
| 五层管线定义 | `dsh-v0.1.5-rc.2/src/index.ts:6-10` |
| BLE 子进程 JSON 行协议 | `src/layers/01-capture/ble.ts:1-18,278,289-360` |
| 前导字节自检 + skipBytes | `src/layers/02-preprocess/decode.ts:10,94-149` |
| 裸 Opus 40B/960 granule/50 包 | `src/layers/02-preprocess/opus.ts:20-24,105` |
| 三件套 + 齐备度 | `src/layers/05-session-link/manifest.ts:19-115` |
| ASR 预设与引用计数 | `src/presets.ts:62-333` |
| 两段式投递语义 | `README.md:179-187` |
| HTTP API 约 30 端点 | `README.md:120-159` |
| 数据目录结构 | `README.md:87-100` |
| BSD-3-Clause | `LICENSE`（1521 bytes）；GitHub API `BSD-3-Clause` |
| 版本并存/误提交 pyc | 文件树 `dsh-v0.1.1-rc.1/`、`dsh-v0.1.5-rc.2/`、`scripts/__pycache__/*.pyc` |

## 9. 未验证 / 推测

- **未验证**：`opus_probe` 对 CB08（而非 QS668）下载件是否同样需要 skip（CB08 固件版本不同）。
- **未验证**：五档 ASR 在本机的实际准确率/速度；仓库无基准数据。
- **推测**：`dsh-v0.1.1-rc.1` 为归档版、`dsh-v0.1.5-rc.2` 为当前版（依据 README「版本与维护」表 `:113-116`）。
