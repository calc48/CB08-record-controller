# Recorder Transcribe — 录音卡转飞书妙记 Skill（lzkdev/recorder-transcribe）

![图片：社区未提供封面](img/07-lomehong-record.png)

> **注意**：社区页面该作品**未上传封面图**（`_community.html:154-158` 的 `community-cover` 只有分类标签）。此处不放图，避免张冠李戴。

- 仓库：<https://github.com/lzkdev/recorder-transcribe>
- 作者：lzkdev
- 数据：Python（Agent Skill 形态）；18 个文件；**0 star / 0 fork**（社区最新、最冷）；**MIT**；最近推送 2026-09-14
- 定位：*不做 ASR，只做交付管道*——录音/USB→飞书妙记→逐字稿+总结+待办

## 1. 定位与目标用户

README 一句话：「让 Agent 把录音卡或本地音频转成飞书妙记，获取逐字稿、总结和待办」（`README.md:3`）。

它**明确划清边界**（这点非常专业）：

> 「此 skill 不实现蓝牙同步，不内置 ASR，不承诺免费额度或每次都有总结。」
> 「本项目不实现蓝牙同步、不运行自己的 ASR、不保证飞书免费额度。实际上传会把音频交给登录用户的飞书云空间/妙记，并可能消耗账号额度。」

（`skills/recorder-transcribe/SKILL.md:8`；`docs/manual.md:21`）

**目标用户**：飞书重度用户 + 装了 Codex/豆包等能执行本地命令的 Agent 的人。README 写明「支持 macOS / Linux 上可执行本地命令的 Agent」（`README.md:23`）。**不支持 Windows**（`docs/manual.md:34`）。

**它的真正价值不在 ASR**，而在"如何把一个不可靠的云服务包装成可靠工作流"——这正是我方最缺的一块工程经验。

## 2. 技术栈

| 组件 | 技术 | 证据 |
|---|---|---|
| 形态 | Agent Skill（`SKILL.md` + `scripts/` + `references/`） | 文件树；`INSTALL.md:8-12` |
| 运行时 | Python 3.9+ | `SKILL.md:18`；`docs/manual.md:34` |
| 媒体处理 | ffmpeg / ffprobe（子进程） | `scripts/recorder.py:23-60` |
| 本地 VAD | **Silero VAD ONNX**（onnxruntime，独立 venv） | `scripts/vad.py:2,11-15` |
| 飞书对接 | 官方 `lark-cli`（固定版本装入用户目录，无 sudo） | `INSTALL.md:40-48`；`references/setup.md` |
| 状态 | 原子 JSON 状态文件 + 进程锁 + SHA-256 去重 | `scripts/recorder.py:69-100` |
| 测试 | `tests/test_workflow.py`（8.4 KB） + GitHub Actions | `.github/workflows/test.yml` |

## 3. 功能清单

（`SKILL.md:3`、`docs/manual.md:10-19`）

1. **初始化诊断** `--doctor`：Python 3.9+、ffmpeg/ffprobe、lark-cli 命令兼容性、应用配置、登录、权限 scope 分别检查；**不安装、不登录、不上传**。
2. **单文件 / 目录批量**预检与转写（`--check-only`、`--batch`）。
3. **上传前人声筛查**：本地 Silero VAD；总人声 <1 s 或占比 <1% → 返回 `needs_confirm` 并**停止上传**；用户确认后才可加 `--allow-low-speech`。
4. **内容去重**：基于最终源文件 SHA-256。
5. **任务恢复**：原子状态文件 + 进程锁；`pending`/`empty_result` 不当作成功。
6. **格式兜底**：标准 Opus/Ogg/FLAC/大文件在私有临时目录转 MP3（16 kHz 单声道 64 kbps）。
7. **原文件不变**：只读源文件，临时目录退出时清理。
8. **交付**：妙记链接 + 逐字稿路径 + 摘要是否可用 + 未验证事项。

## 4. 实现方法

### 4.1 BLE 协议层 / 传输

**没有**。它假设录音卡已通过 USB 挂载为文件（`SKILL.md:28`「USB 文件应已正常挂载」），**不做设备通信**。这是 8 个项目里唯一完全放弃 BLE 的——也因此最容易被 Agent 复用。

### 4.2 ASR 引擎

**不自建 ASR**，转写全部由飞书妙记完成（消耗用户飞书额度）。本地只跑 VAD。

- `scripts/vad.py`：Silero ONNX，**模型 URL 钉死到具体 commit**：`snakers4/silero-vad@867c2aa6…/silero_vad.onnx`（`vad.py:11`），并做**校验和比对**（`:18` `raise ValueError('VAD model checksum mismatch')`）。
- 判定：逐帧推理（阈值 0.5），累计连续 ≥4000 samples 才算有效人声（`:54-56`）；输出 `speech_seconds / speech_ratio / analyzed_seconds / method / threshold / min_run_seconds`（`:58-61`）。
- 门禁：`needs_confirm = speech_seconds < 1 or speech_ratio < 0.01`（`recorder.py:142`）。**校验器故障也不允许绕过**（`SKILL.md:39`）。

### 4.3 LLM

**没有直接调用 LLM**。摘要是飞书妙记自带的 AI 产物；skill 只负责"取回并判断是否真的有内容"：

- `transcript_has_content(text)`（`recorder.py:120`）；
- `fetch_detail()` 用 `minutes +detail --minute-tokens` 取回（`:148-155`）；
- **`empty_result` 判定**：正文为空（包括只有时间、时长、Keywords 标题）不算成功（`SKILL.md:41`）。

### 4.4 存储与同步

- 默认状态目录 `~/.recorder-transcribe-v2`，含私人产物与资源 ID，**不纳入开源仓库**；换飞书账户要用不同 `--state-dir`（`SKILL.md:49`）。
- 状态机（从 `recorder.py:181-251` 反推）：`preflight → uploading → uploaded(file_token) → creating → created(minute_token)`；重启时按 `state['status'] in ('uploading','creating')` 判断**结果不确定则不重复提交**（`:205`）。
- 每步都有断言：复制源文件后**重新校验 sha256**，不一致就中止（`:213`）——防止"复制过程中文件被改"。
- 转码后校验时长差 ≤1 s（`:220`）；上传上限 6 GB（`:222`）。

## 5. 设计亮点（本篇是"可靠性设计"的最佳样本）

1. **上传前人声门禁**：把"疑似空录音"在上传前拦住，避免浪费额度与产生垃圾妙记。且**检测器故障不允许绕过**——宁可失败不降级，这是对"fail-closed"的正确理解。
2. **`pending` / `empty_result` 严格区分"已提交"与"已完成"**（`SKILL.md:41`、`manual.md:19`）。→ 大多数项目会把"接口 200"当成功，这里是反例。
3. **不确定时不重复提交**：「创建/上传结果不确定时不重复提交，按恢复文档核对」（`SKILL.md:41`）。→ 分布式系统里最难的"恰好一次"语义，用一个状态文件解决了。
4. **原文件不可变 + 临时目录私有 + 复制后校验 sha256**：三道防线保证"音频不会被破坏"。
5. **模型 URL 钉 commit + checksum 校验**（`vad.py:11,18`）——供应链安全意识在社区项目里极罕见。
6. **Agent-native 的交付形态**：`INSTALL.md` 写成"给 Agent 的指令"，「不要把下载、复制、执行命令的工作交回用户；仅在需要用户登录/管理员批准时请用户操作」（`INSTALL.md:3`）。这是 2026 年软件分发的新范式，比 README 更有效。
7. **`--doctor` 只诊断不修改**：诊断与修复分离，用户可安全自查。
8. **不越权**：「不读取其他应用的 token、不自动扩大到全部业务域」（`SKILL.md:20`）。

## 6. 不足与限制（均有证据，且作者自己如实标注）

1. **平台限制 macOS/Linux，不含 Windows**（`docs/manual.md:34`）——而我方 CB08 是 Android + Windows 工作流，需重写。
2. **无 ASR、强依赖飞书云**：音频必须上传飞书，「转写使用飞书账号额度」（`README.md:23`）。→ **与"本地化转写"目标正面冲突**，只能借鉴其可靠性设计，不能借鉴其架构。
3. **作者自述未完成验收**：「状态：初始开源版。本地音频处理、故障恢复测试和官方 CLI 1.0.95 命令检查已验证；飞书连接及上传已验证，**有效人声样本的完整转写验收仍待完成**」（`docs/manual.md:5`）。→ 端到端未验收。
4. **依赖外部企业 CLI 生态**：需要 Node.js/npm + `lark-cli` + 飞书应用配置 + 用户授权 + 5 个 scope（`recorder.py:251-254`）。→ 部署门槛高，任一环节缺失即不可用。
5. **VAD 是概率筛查**：「VAD 是概率筛查，不能保证零误判」（`manual.md:24`）——可能误拦有效录音。
6. **0 star / 0 fork**，无社区验证；单人项目。
7. **社区封面缺失**：NextProto 社区页面里该作者没上传图，说明提交流程较随意。

## 7. 对我方两套应用的借鉴点（可落地）

### → CB08 安卓端

| 借鉴点 | 落到哪个 Tab | 具体做法 |
|---|---|---|
| **上传前人声门禁** | 转写 Tab（开始转写前） | 现在 CB08 点"开始转写"就直接上传（`使用说明.md:125`）。可先在本地做轻量 VAD（Android 可用 Silero ONNX 或 WebRTC VAD），**人声 <1 s 或占比 <1% 时弹二次确认**「疑似空录音，仍要上传吗？」。→ 直接省钱 + 少产生垃圾结果。 |
| **"已提交≠已完成"的结果判定** | 转写 Tab（结果态） | 现在只要 HTTP 200 就展示文本。可增加：返回文本为空/只有标点时判 `empty_result`，明确提示"服务返回成功但无有效文本"，而不是显示空白。 |
| **不重复提交 + 状态文件** | 转写 Tab（断网重试） | 上传中途断网，重试前先查本地状态文件里是否已有 `file_token`/任务号，避免重复计费。 |
| **`--doctor` 式自检** | 状态 Tab | CB08 的"测试连接"已很好（用 0.5 s 静音试打，`使用说明.md:111`）。可再扩展成"一键自检"：权限、蓝牙、下载目录可写、转写端点连通、密钥可解密。 |
| **临时目录 + 原文件不变** | 文件 Tab | 转码/裁剪只写缓存目录，`下载/RecordCard` 里的原件永不修改。 |

### → EchoTrail（本篇借鉴价值最高）

| 借鉴点 | 落到哪个能力 | 具体做法 |
|---|---|---|
| **上传前人声门禁** | 「自动同步录音」管道 | EchoTrail 自动同步客户拜访录音，若某条是空录音/误触，直接进 AI 管线既浪费又污染记忆库。用 `speech_seconds<1s 或 ratio<1%` 直接拦截并标记"疑似空录音"，是**最便宜的质量提升**。 |
| **`pending`/`empty_result`/`needs_confirm` 三态语义** | 「AI 纪要」状态机 | EchoTrail 的每条纪要应有明确状态：待处理/无有效内容/需确认/已完成。**不能把"接口成功"当"结论生成成功"**。 |
| **不确定不重复提交** | 自动同步 | 崩溃/断网恢复后，用状态文件判定"是否已提交"，保证一次录音只产生一条记录。 |
| **原文件不可变 + sha256 全程校验** | 「原文证据可追溯」 | 这是"可追溯"的技术底座：源音频 sha256 存档、复制后复核、证据引用该哈希。**与 open-protocol 的语料 front-matter 可组合成完整证据链。** |
| **模型钉 commit + checksum** | 本机模型分发 | EchoTrail 若让用户下载本地 ASR 模型，必须钉版本 + 校验和，否则模型被替换会静默产生错误转写。 |
| **Agent-native 安装文档** | 交付方式 | 把 EchoTrail 的安装/接入写成"给 Agent 的指令"，比让人读 README 更符合 2026 年的使用习惯。 |

## 8. 证据清单

| 结论 | 证据 |
|---|---|
| 边界声明（不做 BLE/ASR） | `skills/recorder-transcribe/SKILL.md:8`；`docs/manual.md:21` |
| 上传前人声门禁 | `scripts/vad.py:11-61`；`scripts/recorder.py:131-145`；`SKILL.md:38-39` |
| Sha-256 去重/复制后复核 | `scripts/recorder.py:69-77,183,213` |
| 状态机/不重复提交 | `scripts/recorder.py:181-251`；`SKILL.md:41` |
| empty_result 判定 | `scripts/recorder.py:120-131,175`；`SKILL.md:41` |
| MP3 转码参数 | `scripts/recorder.py:217-222` |
| 模型 URL 钉 commit + checksum | `scripts/vad.py:11,18` |
| Agent-native 安装 | `INSTALL.md:3-12` |
| 平台限制 macOS/Linux | `docs/manual.md:34` |
| 未完成端到端验收 | `docs/manual.md:5` |
| 5 个飞书 scope | `scripts/recorder.py:251-254`；`docs/manual.md` |
| MIT | `LICENSE`（1063 bytes）；GitHub API `MIT` |
| 0 star / 0 fork | GitHub API `_meta.json` |

## 9. 未验证 / 推测

- **未验证**：`tests/test_workflow.py` 与 CI 未实际运行。
- **未验证**：飞书妙记实际转写质量与"总结是否每次都有"——作者自己也没验收（`manual.md:5`）。
- **推测**：`--state-dir` 按账户隔离的动机是防止 token 串用（依据 `SKILL.md:49` 的表述）。
