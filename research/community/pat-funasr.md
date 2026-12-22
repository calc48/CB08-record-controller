# pat-funasr（patdelphi/pat-funasr）

![社区封面](img/03-pat-funasr.png)

- 仓库：<https://github.com/patdelphi/pat-funasr>
- 作者：patdelphi
- 数据：Python；611 个文件（其中 `app/funasr/` 为**内联的 FunASR 上游源码**，作者自有代码集中在 `app/openai_api/` 与 `app/pat_funasr_webui/`）；4 star / 0 fork；**无 LICENSE 文件**；最近推送 2026-09-17
- 定位：*自托管离线转写后端*——不是 App，是「把录音丢进去，吐出专业级转录产物」的服务

## 1. 定位与目标用户

README 开篇：「基于 FunASR，进行了大幅度实用化改造，覆盖 ASR、说话人分离、LLM 校对/纪要/脑图、跨语种翻译、情感识别的**完整流水线**」。核心定位两条：**隐私优先**（ASR/翻译/情感模型全部本地）+ **专业级转录产物**（SRT/VTT、说话人、纪要、脑图、多语言翻译）。

与录音卡的关系：README 专门有一节「配套硬件：AI 录音卡」，说明录音卡通过磁吸 USB/蓝牙导出 WAV/Opus，拖进本项目的离线识别 API 或 Gradio WebUI 即可（`README.md:9-20`）。

**目标用户**：有本地 GPU、要求录音不出内网的访谈/会议重度用户；以及想给硬件配一个自托管后端的开发者。**不是**普通消费者——启动脚本是 `.bat`，要求 Windows 10/11 + NVIDIA GPU + CUDA 11.8+（`README.md:121-127`）。

## 2. 技术栈

| 层 | 技术 | 证据 |
|---|---|---|
| ASR 框架 | FunASR（源码内联于 `app/funasr/`，非 pip） | `requirements.txt:6`（"核心 ASR 框架 funasr 为本地源码"） |
| 推理 | PyTorch 2.5.1+cu121、torchaudio、transformers 4.57.6、modelscope、huggingface_hub | `requirements.txt:9-13` |
| 翻译 | NLLB-200（600M/1.3B，fp16）、TranslateGemma-4B-IT/GGUF（llama.cpp） | `requirements.txt:24`；`README.md:56-64` |
| API | FastAPI 0.136.3 + uvicorn + pydantic | `requirements.txt:end` |
| WebUI | Gradio 6.15.2 | 同上 |
| 存储 | SQLite（`journal_mode=WAL`）+ 文件产物 | `README.md:102`；`app/pat_funasr_webui/fine_transcription/store.py` |
| 测试 | pytest，40 个 test 文件、README 称约 300+ 用例 | `tests/`、`README.md:202` |

## 3. 功能清单

1. **长音频 ASR 分块**：>5 min 自动 ffmpeg 切片，默认 4 min/块、10 s 重叠；「文本指纹 + 2×重叠窗口」去重合并；2 小时录音字数从 4000 → 50000+（`README.md:26`）。
2. **12 个本地模型**：7 个 ASR（SenseVoice、Paraformer-中文/EN/流式、Fun-ASR-Nano、Qwen3-ASR 1.7B/0.6B）+ 1 情感（emotion2vec-plus-large）+ 4 翻译（`README.md:28`）。
3. **双模型对照**：主模型 + 校对模型并行/串行，`primary_first` / `weighted_consensus` 对齐（`README.md:30`）。
4. **说话人分离**：cam++ 嵌入 + SpectralCluster / UMAP+HDBSCAN 聚类（`README.md:38-42`）。
5. **LLM 后处理**：文本校对（`scope=refined` 全文拼接，6000 字/块流式，速度提 5-6×）、会议纪要（结构化 JSON：summary/decisions/action_items/notes/topics）、思维导图（`title/children` 嵌套 JSON，markmap 渲染）（`README.md:44-54`）。
6. **翻译**：NLLB 200+ 语言、TranslateGemma（`README.md:56-64`）。
7. **产物**：JSON/TXT/SRT/VTT/TSV；精细转录 ZIP 含 8 个文件（transcript.* + summary.md + mindmap.json）（`README.md:72-76`）。
8. **接口**：OpenAI 兼容 `/v1/audio/transcriptions`（可替代 Whisper）、`/v1/models`、`/v1/funasr/workflows`、`/v1/funasr/translate`（`README.md:80-92, 237-264`）。
9. **4 个顶层 UI 栏目 + 6 业务子栏目**（转录工作台 / 实时识别 / 媒体与文本工具 / 模型与服务）。
10. **Windows 便携包**（内置 Python + CUDA PyTorch）。

## 4. 实现方法

### 4.1 BLE 协议层 / 传输

**没有**。这是服务端项目，不碰 BLE；录音文件由外部（录音卡 USB/蓝牙导出、拖拽、API 上传）进入。这是它与其余 6 个项目最根本的差别。

### 4.2 ASR 引擎

- `AutoModel` 加载，device 默认 `cuda`，可 `FunASR_pat.bat cpu` 切 CPU（`README.md:192-195`）。
- **长音频分块**（`app/pat_funasr_webui/fine_transcription/transcription_pipeline.py`）：
  - `_split_audio_ffmpeg(audio, chunk_seconds=240, overlap_seconds=10)`（`:74-118`）；
  - `_merge_chunk_segments()` 去重规则：*文本前缀 + 近似时间戳* 指纹相同，且两者 `start` 间隔 < `2 × overlap` 则视为重复丢弃（`:121-183`）。这条"2×overlap 窗口内才去重"的限定很关键——避免误删远距离真实重复句。
- **模型缓存策略**：ModelScope 全局缓存优先 → HF 全局缓存 → 项目 `workspace/models` 兜底；已下载模型 `check_latest=False` 不联网校验（`README.md:166-190`）。闲置 1800 s 自动释放（`FUNASR_MODEL_IDLE_TTL_S`）。

### 4.3 LLM

- **外部 LLM 可选**（如 DashScope 兼容 `qwen3.7-plus`），配置在 `.env`（`README.md:151-164`）；**音频永不上传**，只把转写文本发给 LLM（`README.md:44` 标题）。
- **校对回填**是核心工程点：`_redistribute_refined_to_segments()` 把全文校对结果**按原 segments 长度比例回填**，保证 SRT 时间轴与校对文本一致（`README.md:50`；`app/openai_api/workflow_runner.py:387`）。
- **纪要/脑图输入构造**：`_build_stage_input()` 对 summary/mindmap 拼入 speaker + 时间戳 + 说话人统计，「否则 LLM 瞎编 participants」；mindmap 还会并入 summary 的 `meeting_title` 保证标题一致（`workflow_runner.py:63-118, 478-490`）。这是社区里少见的"给 LLM 喂结构化上下文"的自觉设计。
- **稳定性**：LLM 超时拆 `connect(10s)` / `read(300s)`；连续 2 次失败激活 5 分钟熔断，后续阶段短路并在 UI 告警（`README.md:98-104`）。

### 4.4 存储与同步

SQLite（WAL + synchronous=NORMAL）+ 文件产物 ZIP；无同步概念（单机后端）。**注意：不做增量/去重**——同一音频重复提交会重新跑一遍。

## 5. 设计亮点

1. **"能下沉就下沉"的复用原则**（`README.md:106-118`）：长音频分块下沉到 `server.py transcribe()`、翻译分块下沉到 `NLLBTranslationModel.translate()`、LLM 熔断/超时下沉到 `summary_processor.call_llm()`、校对回填下沉为 `workflow_runner` 的纯函数。作者自己总结的原则：「能下沉到底层类/方法的不分层调用，能自动触发的不加额外参数」。**这是全社区最有迁移价值的架构经验。**
2. **双模型互校降低系统性错误**：不是"换个更大的模型"，而是两个模型对齐取共识。
3. **校对按比例回填**：解决"LLM 输出与时间轴脱节"这个通病，且是纯函数，任何入口都能用。
4. **熔断而非重试**：连续 2 次失败就短路 5 分钟，防止整条流水线被一个坏 LLM 端点拖死。
5. **产物完备**：ZIP 里 8 个文件、UTF-8 BOM + Windows 换行（考虑中文 Windows 用户双击打开）。
6. **真实端到端量化**：70 分钟会议录音全流程 29.6 分钟完成（含双模型+校对+纪要+脑图+翻译+说话人），802 segments / 28531 字（`README.md:213-217`）——有实测数字而非空谈。

## 6. 不足与限制（均有证据）

1. **无 LICENSE 文件**：仓库根目录只有 `README.md`、`requirements.txt`、`FunASR_pat.bat` 等，无 LICENSE/COPYING。README 只说「本项目基于 FunASR 封装，请遵守 FunASR 的许可协议」（`README.md:328-330`）。→ **不能直接复用其代码**，只能借鉴设计。
2. **部署门槛极高**：Windows 10/11 + NVIDIA GPU + CUDA 11.8+，requirements 锁 `torch==2.5.1+cu121`（`requirements.txt:9`）；12 个本地模型的磁盘与显存开销未给出总量。
3. **单平台**：启动依赖 `.bat` 与内置便携运行时，macOS/Linux 只能自行拼环境（`README.md:121-127` 只写 Windows）。
4. **无 BLE/设备侧**：完全不含录音卡接入，必须人工搬运文件；「拖入」是唯一自然入口。
5. **无增量去重/无同步**：重复文件重复计费（GPU 时间）。
6. **代码规模与可维护性风险**：`app/funasr/` 把 FunASR 上游整包内联（611 个文件中的绝大多数），上游升级要手工 diff（`Docs/upstream-sync.md` 的存在本身说明这是痛点）。
7. **强依赖外部 LLM 才有"专业产物"**：校对/纪要/脑图都要配 API Key，纯离线时只剩 ASR + 说话人（`README.md:151-164`）。

## 7. 对我方两套应用的借鉴点（可落地）

### → CB08 安卓端

| 借鉴点 | 落到哪个 Tab | 具体做法 |
|---|---|---|
| **长音频分块 + 2×重叠去重** | 转写 Tab | 手机端上传大文件常被 413/超时（CB08 已知问题：报 413/400 换更短录音，`使用说明.md:143`）。可先 ffmpeg/MediaCodec 切 4 min 块、10 s 重叠上传，再按"文本前缀+时间戳指纹、间隔 <20 s 才去重"合并，一次解决大文件失败与边界丢字。 |
| **校对回填（按 segments 长度比例）** | 转写 Tab（结果视图） | 若后续加"AI 润色"，必须把润色文本按原段长度比例映射回时间轴，否则对不上音频位置。 |
| **双模型互校** | 转写 Tab（可选高级项） | 低成本版：主模型 + 一个校对模型，仅在用户勾选"高精度"时启用；手机上可只做"两次解码取一致片段"。 |
| **熔断/超时拆分** | 转写 Tab（网络层） | CB08 的 OpenAI 兼容请求应按 connect 10s / read 300s 分离超时；连续 2 次失败进入冷却，避免用户狂点重试。 |

### → EchoTrail

| 借鉴点 | 落到哪个能力 | 具体做法 |
|---|---|---|
| **纪要输出结构化 JSON 字段设计** | 「AI 纪要 / 待办」 | 直接采用 `summary / decisions / action_items / notes / topics` 的字段划分，映射到 EchoTrail 的「观点 / 立场 / 待办」——尤其 `action_items` 带 owner/due 的结构可作待办抽取模板。 |
| **给 LLM 喂 speaker + 时间戳 + 说话人统计** | 「观点/立场」抽取 | EchoTrail 做客户拜访分析时，输入若只有纯文本，LLM 会瞎编"参与者"。按 `_build_stage_input()` 的做法，把说话人、时间戳、每人发言占比一起传入，可显著降低角色错配。 |
| **「能下沉就下沉」的分层原则** | 后端架构 | EchoTrail 的转写/校对/纪要/待办各阶段共用同一套超时、熔断、回填逻辑，不做成各 Tab 各写一遍。 |
| **产物 ZIP 化 + 多格式** | 导出能力 | 一次导出 transcript.md/srt/json + summary.md + mindmap.json，比只给一段文本更"可交付"。 |

## 8. 证据清单

| 结论 | 证据 |
|---|---|
| 长音频分块 4min/10s 重叠、2×窗口去重 | `app/pat_funasr_webui/fine_transcription/transcription_pipeline.py:74-183`；`README.md:26` |
| 校对按比例回填 | `README.md:50`；`app/openai_api/workflow_runner.py:387` |
| summary/mindmap 输入带 speaker+时间戳 | `app/openai_api/workflow_runner.py:63-118, 478-490` |
| 熔断/超时拆分 | `README.md:98-104` |
| 12 模型矩阵 | `README.md:221-234`；`Docs/model-capability-matrix.md` |
| 依赖清单（torch cu121 等） | `requirements.txt:9-13,24` |
| 无 LICENSE | 仓库根目录文件树；`README.md:328-330` 仅声明遵循 FunASR 许可 |
| FunASR 源码内联 | `requirements.txt:6`；`app/funasr/` 目录 |
| 实测性能数字 | `README.md:213-217` |

## 9. 未验证 / 推测

- **未验证**：README 声称的 "2 小时录音 4000→50000 字（+1200%）"、"70 分钟录音 29.6 分钟跑完"均为作者自述，仓库内无对应测试脚本/基准数据可复算。
- **未验证**：`Docs/` 下多份 code-review/audit 文档为作者自评，未独立复核其结论。
- **推测**：`app/funasr/` 是 FunASR 上游快照（依据目录结构与 FunASR 官方一致），未逐文件比对上游 commit。
