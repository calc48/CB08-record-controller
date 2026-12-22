# USB 录音卡自动导入 —— 测试与验收报告

> 功能：桌面应用插入 USB 录音卡后，**自动发现 → 复制校验 → 删卡（可关/安全模式）→ 本地 ASR 转写 → 同名 txt**。
> 本文记录单元测试、集成自检、真实录音卡验收、故障注入与恢复演练，以及已知限制。
>
> 最后更新：2026-11-13（Windows 11 / Python 3.11 / venv `nextproto`）

---

## 1. 结论摘要

| 项目 | 结果 |
| --- | --- |
| 单元/接口测试 `tests/test_usb_import.py` | **38/38 通过**（约 19s） |
| 端到端自检 `tools/usb_selftest.py`（假卡 + mock ASR） | **18/18 通过** |
| 真实录音卡 A 阶段（`E:\record`，只导入不删） | **12/12 通过** |
| 真实录音卡 B 阶段（真 FAT32 独立目录，含删除） | **8/8 通过** |
| 自动启动 + WebSocket 冒烟（安全模式） | 通过（配置回读 `auto_delete=False, dry_run=True`，`deleted=0`） |
| 全量回归 `python -m unittest discover tests` | 新增 38 项全过；另有 4 项**预存失败**与本次无关（见 §12.2） |

---

## 2. 功能与架构

### 2.1 新增/修改文件

| 文件 | 说明 |
| --- | --- |
| `recorder/usb_import.py`（新增，约 1850 行） | USB 流水线核心：磁盘枚举、录音卡识别、分组、复制校验、删卡、ASR 客户端、转写队列、历史/去重、后台线程 |
| `recorder/web.py` | 新增 6 个 `/api/usb/*` 接口 + WS 事件转发 + 生命周期（仅 `run_server` 启动轮询）+ 删除/重命名联动 `.meta.json` |
| `web/index.html` | 概览页新增「USB 自动导入」卡片（状态、开关、安全模式、ASR 地址、历史、扫描/重试） |
| `web/app.js` | USB 状态刷新、配置读写、开启自动删卡二次确认、WebSocket 事件处理 |
| `web/style.css` | USB 卡片样式（沿用现有 CSS 变量与 `.card`/`.btn`/`.toggle-compat` 体系） |
| `tests/test_usb_import.py`（新增） | 38 项测试（含 Web API、插拔状态迁移） |
| `tools/usb_selftest.py`（新增） | 假卡 + mock ASR 端到端自检脚本（18 项断言，退出码 0/1） |
| `tools/usb_realcard_check.py`（新增） | 真实录音卡安全验收脚本（A/B 两阶段） |
| `README.md` | 功能、目录、测试、FAQ 更新 |
| `docs/usb-import-test.md` | 本文 |

### 2.2 数据流

```
可移动磁盘轮询（ctypes GetLogicalDrives/GetDriveTypeW，3s 默认）
  └─ 识别录音卡：盘根有 record/ 目录，或盘根直接有 .wav/.opus
       └─ 枚举 record/ 下录音，按 basename 分组（同 stem 的 wav+opus 为一条）
            └─ 流式复制 → <output_dir>/YYYY-MM-DD/<name>
                 ① 边读边算源 SHA-256 → 写 <name>.part
                 ② 校验大小 = 源大小
                 ③ 回读 .part 计算 SHA-256 = 源 SHA-256
                 ④ os.replace(.part → 正式名) 原子改名
                 └─ 校验全部通过 且 can_delete → 逐文件二次校验后再删除卡上源文件
                      └─ 入转写队列 → 本地 ASR HTTP（指数退避重试）
                           └─ 写同名 .txt + .meta.json + 兼容前端的 .transcript.json
```

### 2.3 产物

| 产物 | 说明 |
| --- | --- |
| `<stem>.wav/.opus/...` | 本地音频（默认按日期子目录归档） |
| `<stem>.txt` | 完整转写文本，UTF-8 无 BOM，末尾一个换行（与现有导出习惯一致） |
| `<stem>.meta.json` | 原始文件名、sha256、大小、时长、模型、耗时、重试次数、状态、转写时间 |
| `<stem>.transcript.json` | 现有前端转写面板/摘要/导出链路直接可用 |
| `output_dir/.usb_config.json` | USB 配置（无 BOM） |
| `output_dir/.usb_history.json` | 最近 200 条导入/转写记录 + 去重索引（SHA-256） |

### 2.4 状态语义（历史/`meta.json`）

| status | 含义 |
| --- | --- |
| `ok` | 成功（复制校验通过 + 转写成功） |
| `ok_fallback` | 外部 ASR 重试失败后，回退进程内 ASR 成功 |
| `duplicate` | 已导入过（目标文件 SHA-256 一致），本次跳过 |
| `pending` | 转写失败，指数退避等待重试（不丢任务） |
| `empty_result` | ASR 返回空文本：**不生成空 txt 冒充成功**，只写 `.meta.json` 标记 |
| `failed` | 重试用尽/致命错误（音频已安全落盘） |
| `delete_failed` | 复制成功但删卡失败（明确记录，不静默） |

---

## 3. 配置项（`.usb_config.json` / `GET/POST /api/usb/config`）

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | 插卡后自动导入 |
| `dry_run` | `false` | **安全模式**：只导入/转写，永不删卡（优先级高于 `auto_delete`） |
| `auto_delete` | `true` | 校验通过后自动删除卡上源文件（UI 开启时二次确认） |
| `auto_transcribe` | `true` | 导入成功后自动本地转写 |
| `asr_base_url` | `http://127.0.0.1:18080` | 本地 ASR 服务地址 |
| `asr_timeout` | `120` | ASR 请求超时（秒） |
| `poll_interval` | `3.0` | 可移动盘轮询间隔（秒，最小 0.5） |
| `archive_by_date` | `true` | 是否按日期归档子目录 |
| `archive_dir_format` | `%Y-%m-%d` | 归档子目录格式（沿用现有应用 `YYYY-MM-DD` 约定） |
| `fallback_local_asr` | `false` | 外部 ASR 重试用尽后是否回退进程内 `recorder.asr`（首次会加载模型，较慢） |
| `max_retries` / `retry_base_delay` / `retry_max_delay` | `6 / 2 / 300` | 转写指数退避参数 |
| `history_limit` | `200` | 历史记录条数上限 |

> 非 Windows 平台 `is_supported()=false`，`list_removable_drives()` 返回空列表（不会因 import/call 崩溃）；
> 测试通过注入 `drive_provider` 使用普通目录模拟“卡”。

---

## 4. Web API（沿用 `web.py` 现有风格）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/usb/status` | 监听状态、当前盘符、卡上录音数、待转写队列、上次导入、最近错误、统计、配置 |
| POST | `/api/usb/scan` | 立即扫描一次（线程池执行，返回导入/删除/失败摘要） |
| GET | `/api/usb/config` | 读取配置 |
| POST | `/api/usb/config` | 保存配置（宽松校验 + 数值钳制，永不 500） |
| GET | `/api/usb/history?limit=50&kind=import\|transcribe` | 最近导入/转写记录 |
| POST | `/api/usb/retry` | 清空导入失败退避 + 失败/待转写音频重新入队 |
| POST | `/api/usb/test_asr` | ASR 探活（`GET /health`），可临时覆盖地址 |

WebSocket `/ws` 额外推送 `{"type":"usb","event":...}`：`drive_insert`/`drive_remove`/`card_detected`/`card_absent`/`scan_done`/`import_start`/`import_done`/`import_duplicate`/`import_failed`/`transcribe_*`/`delete_failed`/`delete_refused`/`delete_skipped_dry_run`。

### 4.1 后台轮询隔离

`create_app()` 只创建服务，**不启动线程**；只有 `run_server()` 设置 `app.state.usb_autostart=True` 后由 lifespan startup 启动。因此单元测试/嵌入方构造 app 时绝不扫描真实磁盘。另支持环境变量 `RECORDER_USB_DISABLE=1` 强制禁用自动启动。

---

## 5. 发布级安全设计

1. **校验通过才删卡**：复制完成先比较大小，再回读 `.part` 比较 SHA-256，最后原子改名；任何失败都不删除源文件，保留 `.part` 并进入失败退避队列。
2. **删除前二次校验**：删除卡上文件前重新核对大小 + SHA-256，文件在复制后被改动则 **拒绝删除**（`delete_refused`）。
3. **安全模式 `dry_run`**：开启后 `can_delete=false`，导入/转写照常，永不删除卡上文件；UI 提供开关与说明。
4. **开启自动删卡二次确认**：UI 勾选“校验后自动删卡”时弹确认框（建议先跑安全模式），取消则不保存。
5. **配置损坏 → 安全默认值**：配置文件存在但解析失败（含 BOM 问题）时，返回 `enabled=false, auto_delete=false, auto_transcribe=false, dry_run=true` 并记 ERROR，**绝不回落删卡默认值**。
6. **BOM 容忍**：配置用 `utf-8-sig` 读取，兼容记事本/PowerShell 写出的 UTF-8 BOM。
7. **测试隔离**：假卡用注入的 `drive_provider`；Web API 测试注入假卡与 mock ASR；测试进程不启动真实轮询。
8. **线程安全退出**：`stop()` 置停止事件并 join 两个 daemon 线程；`run_server` 在 `finally` 中 `stop()`；单测断言无 `usb-import` 残留线程。
9. **失败可观测**：`recent_errors`、历史记录、WS 事件、结构化日志四路可见；异常不吞。

---

## 6. 测试环境

| 项 | 值 |
| --- | --- |
| OS | Windows 11（本机 `E:\` 为 FAT32 可移动盘） |
| Python | 3.11.0，venv `C:\Users\calc48\.workbuddy\binaries\python\envs\nextproto` |
| Web | FastAPI + uvicorn（现有依赖，未新增） |
| 本地 ASR | `http://127.0.0.1:18080`（dev-asr 服务，SenseVoiceSmall CPU，`loaded=true`） |
| 测试卡 | 真实 `E:\record`（224003 用户数据 + 191500/191501 测试文件） |
| 假卡 | `D:\project\dsh\_fakecard\record\`（脚本自动创建/清空） |

---

## 7. 单元 / 接口测试（38/38）

命令：

```powershell
cd "D:\project\dsh\record cards web\desktop"
& 'C:\Users\calc48\.workbuddy\binaries\python\envs\nextproto\Scripts\python.exe' -m unittest tests.test_usb_import -v
```

结果：`Ran 38 tests in 18.730s — OK`

覆盖清单：

| 类别 | 用例 |
| --- | --- |
| 工具 | 文件名清洗（中文/空格/非法字符/保留名/超长）、WAV 时长、配置钳制与持久化、BOM 配置读取、**任何异常配置都不得让删除开关为 true**、可移动盘枚举不崩溃 |
| 发现/分组 | `record/` 与盘根两种卡、`System Volume Information`/隐藏/`.part`/`.tmp` 忽略、同名 wav+opus 合并、多子目录不误合并 |
| 复制校验 | 正常复制+SHA、同名同内容去重、同名不同内容 `(1)`、校验失败保留源与 `.part`、中断保留 `.part`、断点续传、删除前二次校验拒绝改动文件 |
| 历史 | 持久化、更新、查询、limit、去重索引重载 |
| ASR 客户端 | 成功（含中文/空格文件名 multipart）、空文本、非 JSON、HTTP 500、服务不可达 |
| 端到端 | 假卡→导入→删卡→转写→同名 txt/.meta.json/.transcript.json、二次扫描不重复、跨进程去重、失败退避+手动重试、转写指数退避后成功、空文本不生成 txt、ASR 不可用不丢任务、线程启停无僵尸、插拔状态迁移与重插去重 |
| Web API | status/config(含非法值钳制)/scan/history/retry、禁用时扫描不删卡、**dry_run 扫描不删卡**、`test_asr` |

---

## 8. 集成自检（假卡 + mock ASR，18/18）

```powershell
& '...\python.exe' tools\usb_selftest.py
```

关键输出（原文）：

```
假录音卡：D:\project\dsh\_fakecard（4 个文件）
mock ASR：http://127.0.0.1:5850（契约 POST /v1/audio/transcriptions）
PASS  识别到录音卡  —— cards=[{'drive': 'D:\\project\\dsh\\_fakecard', 'label': None, 'recordings': 2}]
PASS  发现 2 条录音（同名 wav+opus 合并）  —— recordings=2
PASS  导入 2 条录音  —— imported=[...]
PASS  校验通过后删除 4 个卡上文件  —— deleted=4
PASS  卡上文件已清空  —— 残留=[]
PASS  本地副本 SHA-256 与源一致
PASS  无残留 .part 临时文件
PASS  生成 2 个同名 .txt / .meta.json（status=ok，含 sha256/时长）/ .transcript.json
PASS  txt 内容 = mock ASR 返回文本
PASS  mock ASR 每个音频收到 1 次请求  —— requests=['note20261023-224003.wav', '会议 记录 第二段.wav']
PASS  二次扫描不重复导入  —— imported=[]
PASS  状态统计正确（imported=2, transcribed=2）
PASS  历史含 2 条成功导入记录
PASS  事件流含 card_detected/import_done/transcribe_done
自检结果：18/18 通过，全部通过
```

---

## 9. 真实录音卡验收 A：只导入不删（12/12）

```powershell
& '...\python.exe' tools\usb_realcard_check.py --phase import
```

关键输出：

```
检测到的可移动磁盘：['E:\\']
PASS  发现插着的录音卡  —— E:\（用户文件 2 个）
扫描摘要：{"drives": ["E:\\"], "imported": [...3 条...], "deleted": 0, "recordings": 3, "card_present": true}
PASS  识别到录音卡且盘符正确  —— cards=[{'drive': 'E:\\', 'label': None, 'recordings': 3}]
PASS  按 basename 分组出 3 条录音  —— recordings=3      # 224003/191500 各 wav+opus，191501 单 wav
PASS  auto_delete=False：未删除任何卡上文件  —— deleted=0
PASS  本地落盘 5 个音频文件 / 本地副本 SHA-256 与卡上源一致
PASS  转写队列清空 / 生成 3 个同名 .txt
PASS  TTS 录音转写含关键内容  —— 文本='收到明天上午10点，在三楼会议室开会。'
PASS  用户原始录音未被删除/改动  —— 2 个文件 SHA-256 未变
PASS  E:\record 下所有文件仍在（含测试文件）
验收结果：12/12 通过，全部通过
```

真实 ASR 转写产物（全部 `status=ok`）：

| 文件 | 文本 |
| --- | --- |
| `note20261023-224003.txt` | 倒计时开始，准备起飞，总有好证撤离完毕。 |
| `note20261113-191500.txt` | 倒计时开始，准备起飞，总有好证离完毕。 |
| `note20261113-191501.txt` | **收到明天上午10点，在三楼会议室开会。**（TTS 校验通过） |

## 10. 真实录音卡验收 B：真 FAT32 上删除（8/8）

为保护用户数据，**不**对卡根 `E:\record` 开启自动删除；在同一块真实可移动盘上建独立测试目录
`E:\_usbtest\record\`，把 191500/191501 共 3 个测试文件复制进去，让服务以该目录为“卡根”跑
真实 FAT32 上的复制 + 校验 + 删除，跑完自动清理该目录：

```powershell
& '...\python.exe' tools\usb_realcard_check.py --phase delete
# 等价安全背景：--src E:\record --stage E:\_usbtest
```

关键输出：

```
PASS  删除前用户原始录音存在  —— 2 个文件
PASS  测试文件已复制到真盘阶段目录  —— files=[191500.wav, 191500.opus, 191501.wav]
扫描摘要：{"imported": [...2 条...], "deleted": 3, "recordings": 2}
PASS  阶段卡识别 + 导入 2 条录音（3 个文件）
PASS  真实 FAT32 上删除 3 个测试文件  —— deleted=3
PASS  阶段卡 record/ 已清空  —— 残留=[]
PASS  用户原始录音未被删除/改动  —— 2 个文件 SHA-256 未变
PASS  受保护录音仍在 E:\record
已清理阶段目录：E:\_usbtest
验收结果：8/8 通过，全部通过
```

---

## 11. 自动启动 + WebSocket 冒烟

命令（安全模式；启动前用 Python `save_config` 写配置，避免 BOM；**触发前先回读配置**）：

```
CONFIG_READBACK auto_delete=False dry_run=True enabled=True
STATUS running=True listening=True card=True drive=E:\ recordings=3 dry_run=True
STATS imported=3 deleted=0
E:\record 5 个文件全部完好
PORT_8014_LISTEN_AFTER_KILL=False
```

WebSocket 事件（扫描一次真实卡）：

```
{"ws_messages": 7, "ws_types": ["usb"],
 "usb_events": ["card_detected", "scan_done", "transcribe_done"]}
```

UI 冒烟：`GET /` 返回页面包含「USB 自动导入」卡片；`POST /api/usb/config`、`GET /api/usb/history`、
`POST /api/usb/retry`、`POST /api/usb/test_asr`（真实服务返回 `{"ok":true}`）均 200。

---

## 12. 故障注入与恢复演练（重要）

> 本节记录一次真实事故：它暴露了“配置解析失败静默回落破坏性默认值”这个发布级风险，
> 修复后已补回归测试与安全默认值策略。**保留完整记录，作为反面教材与防复发依据。**

### 12.1 时间线（2026-11-13，Asia/Shanghai）

| 时间 | 事件 |
| --- | --- |
| 19:16 | 真卡验收 A 阶段通过：对 `E:\record` 5 个文件只导入不删，逐个 SHA-256 与源一致；用户文件快照 `8D4C308C…` / `36B6E3E4…` |
| 19:18:05 | 为验证“自动启动 + WS”冒烟，预置 `auto_delete=false` 配置后启动服务 |
| 19:18:05–09 | 服务启动时 `load_config` 读取配置失败（`Unexpected UTF-8 BOM`），**静默回落默认值 `auto_delete=true`**；自动轮询扫描 `E:\`，复制 3 条录音后删除 5 个卡上文件（含用户 224003） |
| 19:18:09 | 服务 stderr 留下警告：`读取 USB 配置失败，使用默认值：Unexpected UTF-8 BOM (decode using utf-8-sig)` |
| 19:19 | 发现 `E:\record` 为空，立即从 19:16 已校验副本恢复 |
| 19:20 | 恢复完成并逐个核对 SHA-256；224003 与 `research/fixtures` 独立来源一致 |
| 19:21 | 根因修复：`utf-8-sig` + 解析失败安全默认值 + 回归测试 |
| 19:24 | 安全模式自动启动复测通过（`imported=3, deleted=0`，`E:\record` 完好） |
| 19:26 | Lead 用自有备份独立核验恢复成功 |

### 12.2 根因

1. 配置文件由 `pwsh Set-Content -Encoding UTF8` 写出，带 **UTF-8 BOM**（`EF BB BF`）；
2. `load_config` 用 `encoding="utf-8"` 读取 → `json.loads` 抛 `JSONDecodeError: Unexpected UTF-8 BOM`；
3. 旧实现只 `logger.warning` 然后 `return UsbConfig()` —— **默认值里 `auto_delete=True`**；
4. 服务自动启动后照常轮询，于是“配置写错”变成了“删光录音卡”。

影响面：仅 `output_dir` 对应的导入服务；当时被删除的是 `E:\record` 全部 5 个文件（3 条录音）。

### 12.3 影响与恢复

**恢复来源**：19:16 A 阶段输出目录中、当时已逐个 SHA-256 与卡上源比对通过、之后未被改动的副本。

恢复后 `E:\record` SHA-256（已与 Lead 的 fixtures 独立交叉核验）：

| 文件 | 大小 | SHA-256 |
| --- | --- | --- |
| `note20261023-224003.wav` | 294444 | `8D4C308CBA4A2A812579294065107F2E0CB8FDEFA75BA6A6C21B95D6F393F9FD` |
| `note20261023-224003.opus` | 18520 | `36B6E3E481032C4501AD5B1A5E22CAC9953FBA52A64CBCB4907EF782A00E8624` |
| `note20261113-191500.wav` | 294444 | `8D4C308C…`（与 224003.wav 相同，同一真实文件副本，符合预期） |
| `note20261113-191500.opus` | 18520 | `36B6E3E4…` |
| `note20261113-191501.wav` | 224202 | `51ADF3BF098C97C84C56245EABA7B9340C7BCFF6AD1935E98ACB2D39F228AAB6` |

用户原文件 mtime 已还原：`2026-10-23 22:40:26`。

### 12.4 修复内容

1. **BOM 容忍**：`load_config` 改用 `utf-8-sig`；
2. **解析失败安全默认值**：返回 `enabled=false, auto_delete=false, auto_transcribe=false, dry_run=true` 并 `logger.error`，要求用户重新保存配置；**绝不回落删卡默认值**；
3. **新增回归测试**：
   - BOM 配置能正确读到 `auto_delete=false`（不会被 BOM 打回默认）；
   - 9 种异常配置（空串、`[]`、`null`、截断 JSON、NUL 字节、`true`、类型错误、尾逗号等）断言 `enabled=false / auto_delete=false / can_delete=false / dry_run=true`。

### 12.5 防复发措施（已落地）

- `usb.dry_run` 安全模式（默认关）：开启后即使 `auto_delete=true` 也永不删卡；UI 有“安全模式（只导入不删卡）”开关与说明；
- UI 打开“校验后自动删卡”时**二次确认**，文案建议先跑安全模式；
- 自动化测试覆盖“任何异常配置都不得让删除类开关为 true”；
- 真卡验证流程硬规则：不对 `E:\record` 开启 `auto_delete=true`；真盘自动启动只用 `auto_delete=false`（+`dry_run=true`），且启动前 `GET /api/usb/config` 回读确认；
- 删除能力只在 `E:\_usbtest` 与假卡目录验证。

### 12.6 教训

- “配置损坏”属于可预期输入，**降级默认值必须是安全值**，尤其是不可逆操作开关；
- 危险能力的默认值 + 静默降级 = 事故放大器；必须 ERROR + 安全模式 + UI 二次确认三重防护；
- 验收脚本中所有“改配置”操作都要走产品自身写入路径（`save_config`/API），并回读确认，不要用外部工具手写配置。

---

## 13. 已知限制与遗留风险

| 项 | 说明 |
| --- | --- |
| 转写增益 | 本地 ASR 服务是否做增益由服务端决定；回退进程内 ASR 使用现有 `_prepare_audio_16k(gain="auto")` 自动峰值归一化 |
| 裸 Opus | 卡上 `.opus` 为裸码流，仅做**原样备份**；转写优先 wav，若只有裸 opus 会交给 ASR 服务（服务端需支持；失败则 pending/明确报错，不静默） |
| 归档目录格式 | 采用现有应用约定 `YYYY-MM-DD`（可通过 `archive_dir_format` 改为 `%Y%m%d`），与任务书示例略有差异 |
| 单卡处理 | 一次只处理一张录音卡（避免同名冲突）；多卡同时插入时按枚举顺序取第一张 |
| 真卡“删除验收” | 按 Lead 安排由 Lead 在收尾时用测试文件单独执行；本报告 B 阶段在真盘独立目录完成等价验证 |
| 拔卡中断续传 | 支持按 `.part` 前缀校验后续传；若源文件内容变化会重新复制 |
| 非 Windows | 仅提供注入式 `drive_provider`（测试用）；真实 Windows 可移动盘检测为唯一实现 |
| 预存测试失败 | `test_asr` 1 项（沙箱拒绝写 `~/.cache/modelscope`）、`test_device` 3 项（下载候选返回 `.opus` 而非 `.wav`）为环境/既有行为问题，与本次改动无关 |

---

## 14. 复现命令清单

```powershell
$py = 'C:\Users\calc48\.workbuddy\binaries\python\envs\nextproto\Scripts\python.exe'
cd "D:\project\dsh\record cards web\desktop"

# 1) 单元/接口测试（38 项）
& $py -m unittest tests.test_usb_import -v

# 2) 全量回归
& $py -m unittest discover tests

# 3) 假卡端到端自检（18 项，自动建/删 D:\project\dsh\_fakecard）
& $py tools\usb_selftest.py

# 4) 真卡安全验收（A：只导入不删）
& $py tools\usb_realcard_check.py --phase import

# 5) 真盘删除验收（B：仅在 E:\_usbtest 阶段目录，跑完自动清理）
& $py tools\usb_realcard_check.py --phase delete

# 6) 启动 Web（安全模式配置由应用自身写入；首次使用建议先用 UI 安全模式）
& $py main.py --web --port 8000
# 临时禁用自动轮询（调试用）：
$env:RECORDER_USB_DISABLE = '1'
```

---

## 附录 A：事故后 `E:\record` 文件清单（SHA-256 核验）

见 §12.3。另：`note20261113-191500.wav/.opus` 与 `note20261023-224003.wav/.opus` 内容完全相同（同一真实设备文件副本）。

## 附录 B：安全模式配置示例（`.usb_config.json`，UTF-8 无 BOM）

```json
{
  "enabled": true,
  "dry_run": true,
  "auto_delete": false,
  "auto_transcribe": true,
  "asr_base_url": "http://127.0.0.1:18080",
  "asr_timeout": 180.0,
  "poll_interval": 3.0,
  "archive_by_date": true,
  "archive_dir_format": "%Y-%m-%d",
  "fallback_local_asr": false,
  "max_retries": 6,
  "retry_base_delay": 2.0,
  "retry_max_delay": 300.0,
  "history_limit": 200
}
```
