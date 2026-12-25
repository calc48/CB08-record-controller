# QS668 / CB08 录音笔处理程序
基于《CB08 通讯协议 V1.0》（`docs/协议.md`）实现的录音笔 BLE 桌面处理程序：
Python + [bleak](https://github.com/hbldh/bleak)，提供**命令行 REPL** 和 **Web 控制台**两套界面，
覆盖协议全部 4 个命令类型，并集成本地离线语音转文字（FunASR SenseVoiceSmall）。
已在真机（QS668，广播名 CB08）上完整验证：扫描 → 连接 → 巡检 → 列表 → 下载 → 转文字。
版本变更记录见 [更新日志.md](更新日志.md)。
## 功能一览
| 分类 | 功能 |
| --- | --- |
| 设备信息 | 电量 / 存储容量 / 固件版本 / 授权码 / 时间同步（连接后自动） |
| 文件操作 | 文件列表、WAV/OPUS 下载（候选名自动回退）、断点续传、2-12 分段下载、单个/全部删除（二次确认） |
| 实时转写 | 实时音频推流（OPUS 码流落盘）、暂停 / 继续 / 停止 |
| 录音控制 | 远程开始 / 保存 / 暂停 / 继续，状态 / 时长 / 文件名查询，增益查询与设置 |
| 语音转文字 | 本地离线识别（SenseVoiceSmall + VAD），结果存同名 `.txt` |
| USB 自动导入 | 插入录音卡自动发现 → 复制校验（大小+SHA-256）→ 删卡（可关/安全模式）→ 本地 ASR 转写 → 同名 `.txt` |
| 调试 | 只读安全巡检（smoke）、任意命令封包直发（raw / rawframe）、机身按键事件监听 |
| Web 界面 | 以上全部功能的浏览器版，附下载进度条、WAV 在线试听、实时事件推送 |
## 目录结构
```
record/
├── main.py                  # 程序入口（REPL / --web）
├── requirements.txt         # 核心依赖（仅 bleak）
├── requirements-asr.txt     # 转文字可选依赖（funasr/torch 等）
├── requirements-web.txt     # Web 界面可选依赖（fastapi/uvicorn）
├── recorder/
│   ├── protocol.py          # 协议层：帧构造/流式解析/CRC/文件列表解码/WAV 检查
│   ├── crc16.py             # CRC-16/XMODEM
│   ├── ble.py               # BLE 传输层（bleak 封装，MTU 分片/整帧单写）
│   ├── device.py            # 设备高层逻辑（请求应答匹配、下载/实时/录音会话）
│   ├── asr.py               # 本地离线语音转文字（可选功能）
│   ├── transcripts.py        # 转写产物的统一落盘、元数据同步与按文件互斥
│   ├── usb_import.py        # USB 录音卡自动导入流水线（纯标准库，Windows 可移动盘）
│   ├── web.py               # Web 后端（FastAPI + WebSocket，可选功能）
│   └── cli.py               # 命令行 REPL
├── web/                     # Web 前端静态页面（无构建工具链）
├── tests/                   # 单元测试（协议 + 设备层模拟 + asr + web + usb 导入）
├── tools/
│   ├── usb_selftest.py      # 假卡 + mock ASR 端到端自检（18 项断言）
│   └── usb_realcard_check.py# 真录音卡安全验收（A 只导入 / B 真盘删除）
└── docs/
    ├── 协议.md              # 通讯协议文档（本项目实现依据）
    ├── usb-import-test.md   # USB 自动导入测试与验收报告（含故障演练）
    └── vendor_page/         # 厂家测试页 https://nextproto.top/qs668/ 源码存档
```
## 安装
需要 Python 3.10+，Windows / macOS / Linux 均可（依赖系统蓝牙适配器支持 BLE）。
```bash
# 核心功能（连接/下载/录音控制等）
pip install -r requirements.txt
# 可选：语音转文字功能
pip install -r requirements-asr.txt
# 可选：Web 界面
pip install -r requirements-web.txt
```
> 转文字依赖注意：torchaudio 大版本必须与已安装的 torch 配对
> （如 torch 2.9.x ↔ torchaudio 2.9.x），否则导入时报 WinError 127。
> 首次执行 `transcribe` 会从 ModelScope 自动下载 SenseVoiceSmall 模型
> （约 900MB，缓存于 `~/.cache/modelscope`），之后完全离线。
## 快速开始
```bash
python main.py            # 启动 REPL（下载保存到 ./downloads）
python main.py -o out     # 指定下载目录
python main.py -v         # 输出调试日志（含收发帧 hex）
python main.py --web      # 启动 Web 界面（默认 http://127.0.0.1:8000）
python main.py --web --port 9000   # 指定端口
```
Windows 用户也可直接双击 `start_web.bat`：脚本会自动探测 Python（`DESKTOP_PYTHON` 环境变量 →
项目根 `.venv` → 本目录 `.venv` → `py -3.11` → `python`），并在依赖缺失时给出准确的安装命令。
模型缓存目录不可写时（企业策略/只读配置），可设 `RECORDER_ASR_CACHE` 指向可写目录。
Web 界面在浏览器中提供与 REPL 等价的全部功能：扫描连接、巡检、文件
列表/下载（带进度条）/删除、转写、WAV 在线试听、实时推流、录音控制、
增益、raw 调试；下载进度与机身按键事件通过 WebSocket 实时推送。
真机典型流程（REPL）：
```
record> scan              # 扫描（找不到时试 scan compat）
record> connect 0
record> smoke             # 只读巡检，安全无写入
record> list
record> download 0        # 下载为 WAV，自动校验 RIFF 声明长度
record> transcribe 0      # 语音转文字（未下载会先自动下载）
```
## USB 录音卡自动导入
录音卡通过磁吸 USB 连接电脑后（Windows 识别为可移动磁盘，盘内有 `record/`），
应用会自动完成：**发现 → 复制 → 大小 + SHA-256 校验 → 删卡（可关）→ 本地 ASR 转写 → 同名 `.txt`**。
- 录音文件按 basename 分组：同名的 `wav` + `opus` 视为一条录音；默认归档到 `downloads/YYYY-MM-DD/`；
- **只有校验通过才会删除卡上文件**，删前还会再次核对大小 + SHA-256；失败保留源文件并指数退避重试；
- 转写优先调本地 ASR 服务（默认 `http://127.0.0.1:18080`，契约 `POST /v1/audio/transcriptions`），
  服务不可用时任务落 `pending` 队列重试，可选回退进程内 ASR；
- **状态语义**：`pending / transcribing / done / empty_result / failed`。服务对纯静音返回
  `HTTP 422 + no_speech` 时按 `empty_result` 处理（不写空 txt、不计失败、`.meta.json` 记 `no_speech:true`），
  只有真正出错才记 `failed`；统计里 `empty` 单独计数，不污染"错误数"；
- **产物**：音频 + 同名 `.txt` + `.meta.json`（sha256/时长/模型/耗时/状态/`no_speech`）；
  本地服务返回 `model/engine/duration/elapsed/rtf` 时，meta 的 `model` 会是 `local-asr:SenseVoiceSmall` 这类可追溯值；
- **测试用监视目录**：配置项 `usb.watch_dir` 可把一个普通目录当作"录音卡根目录"（空 = 用真实可移动盘），
  便于无卡环境端到端演练；`GET/POST /api/usb/config` 即可读写；
- 运行中可在 Web 概览页「USB 自动导入」卡片查看状态、盘符、队列、历史，并配置开关与 ASR 地址；
- ASR 服务若启用了访问令牌，可在同一张卡片填写 `ASR Token`（密码框）；配置接口不会回显明文，留空保存会保留已存令牌，也可勾选“清除已保存令牌”；
- **安全模式（`dry_run`，UI 有开关）**：只导入/转写、永不删卡；首次使用建议先开安全模式验证。
  打开“校验后自动删卡”会弹二次确认；
- 配置存 `downloads/.usb_config.json`，历史存 `downloads/.usb_history.json`（含去重 SHA-256 索引）；
- 平台支持：真实自动检测仅 Windows（ctypes `GetLogicalDrives`/`GetDriveTypeW`，不依赖 WMI）；
  其他平台导入本模块不会崩溃，测试可注入目录模拟录音卡。
- 详细测试与验收记录见 [`docs/usb-import-test.md`](docs/usb-import-test.md)。

## 命令参考
```
连接管理
  scan [秒] [compat]      扫描录音笔（compat 列出全部有名设备，
                          兼容广播不带服务 UUID 的固件）
  connect <序号|地址>      连接扫描结果中的设备
  disconnect / status     断开 / 查看连接状态与 MTU
设备信息
  smoke                   只读项巡检（电量/容量/固件/授权码/录音状态/
                          时长/文件名/增益/文件列表，对应验收清单）
  info | battery | capacity | version | auth | synctime
文件操作
  list                    拉取文件列表
  download <序号|all> [offset] [文件名]
                          下载（WAV 优先自动候选名；offset 续传时
                          不换候选名；下载中 Ctrl+C 发送 2-7 终止）
  seg <序号> <start> <end>  2-12 分段下载指定字节范围
  transcribe <序号|all|本地文件> [auto|zh|en|yue|ja|ko]
                          语音转文字，结果存同名 .txt
  delete <序号> / deleteall  删除（输入 yes 确认，不可恢复）
实时转写
  rt start|stop|pause|resume   实时音频推流（OPUS 码流保存到本地）
录音控制
  rec start|save|pause|resume|state|time|name
  gain [1|2|3]            查询或设置增益（1低 2中 3高）
调试
  raw <type> <cmd> [参数hex]    按协议封包发送任意命令
  rawframe <完整帧hex>          直接发送完整帧（抓包复现）
```
## 协议实现要点
- **帧格式**：`[0x5A][SEQ][CRC:2B LE][LEN:2B LE][DATA=TYPE+CMD+PARAMS]`；
  CRC-16/XMODEM，计算范围 = LEN 原始 2 字节 + DATA
- **GATT**：Service `0xAE20`；AE21 写（无应答）、AE22 主通知（先订阅）、AE23 按键通知；
  AE22/AE23 各自独立的流式解析缓存，支持半帧/多帧/噪声重同步，LEN>8192 视为假帧头
- **下载（2-2）**：`offset:4B LE + filename:24B NUL 填充`，共 36B **必须一次 GATT 写入**（拆包设备返回 code=1）；
  候选名顺序 `base.wav → base.opus → 原始截断名`，仅 code=1 且未收到数据时换名
- **文件列表**：`count:4B BE + N×28B(time:4B BE + size:4B BE + name:20B)`；
  个别固件 time 字段为 Unix 时间戳，按启发式区分显示
- **超时策略**：普通命令 5s；列表无 CMD=18 收尾帧时空闲 1.2s 返回；下载空闲 12s；
  删除应答 3s（旧固件可能不回，按已发送处理）
- **录音控制（TYPE=3，2026-11-25 修正）**：动作请求码是 `2/4/6/8`（开始/保存/暂停/继续），
  设备若回包用**同一 CMD** 带 1B 结果（1 成功、2 失败）；查询 `19/21/23/25 → 20/22/24/26`，
  增益设置 `27 → 28`。实测 V1.0.0 动作命令常不回包（按"已下发"处理，以 3-19 状态为准）；
  暂停后 3-20 仍报"录音中"但 3-22 时长冻结（界面按本地暂停态显示）；
  3-24 文件名仅录音/暂停中有应答。旧版误用 1/3/5/7 请求，设备完全不理，才被误判为"固件不支持"。
- **落盘安全**：同名文件自动加 `_时长s_大小` 后缀，不覆盖已有文件
实现与厂家官方测试页（<https://nextproto.top/qs668/>，源码存档于 `docs/vendor_page/`）
逐段比对过，核心协议逻辑互相印证。
## 测试
```bash
python -m unittest discover tests -v
```
128 项测试，无需真机；安装完整依赖后全部通过（Web 测试在缺少 fastapi/httpx 时自动跳过）：
- `test_protocol.py` — 帧构造/解析、CRC 校验向量、协议 7.3 节真机 36B 帧逐字节复现、
  文件列表大端解码、WAV 检查、时间戳启发式
- `test_device.py` — FakeTransport 模拟设备端到端：请求应答匹配、多帧列表组装、
  下载会话与候选名回退、续传不换名、分段下载、删除兼容
- `test_asr.py` — 转文字模块的依赖缺失兜底
- `test_web.py` — Web 层 REST 接口（状态/参数校验/目录穿越防护/静态文件）
  与模拟设备调用链、统一转写落盘、Markdown 导出范围、协议自检
- `test_transcripts.py` — 转写 `.txt/.transcript.json/.meta.json` 一致性、编辑同步、
  失败元数据、按文件互斥锁与 Markdown 生成器
- `test_usb_import.py` — USB 自动导入：磁盘识别/分组/去重/复制校验/中断续传/删除前二次校验/
  ASR 降级/失败退避/安全模式/配置损坏安全默认值/插拔状态迁移/Web API（38 项）
## 常见问题
- **扫不到设备**：确认录音笔未被手机 App 占用；试 `scan compat` 列出全部设备手动选择
- **点「🔗 配对」提示"设备已配对"**：这是正常结果，说明该录音卡早就和这台电脑配对过，
  无需重复配对——直接点左侧的设备名/地址连接即可。旧版本在"已配对"时仍会调用系统配对 API，
  返回 `status=12` 后误走 `control bthprops.cpl` 兜底，弹出
  「rundll32.exe: Windows 无法访问指定设备、路径或文件」的错误框（该框与真实原因无关）；
  现已修复：已配对直接成功，绝不调用 `control`，也不会弹出任何系统错误框。
- **连接超时**：按提示依次排查——① 录音卡是否被手机 App 连接（先在手机端断开并关蓝牙）；
  ② Windows 蓝牙列表里设备状态正常即可（无需重复配对）；③ 刚点过配对的话，系统弹窗可能仍在后台；
  ④ 仍失败就在 Windows 里删除设备后重新配对。也可以点「重置连接」或重启服务后重试。
- **日志出现 `ConnectionResetError: [WinError 10054]`**：这是 Windows 蓝牙套接字被对端
  （设备/蓝牙栈）关闭时的正常现象，旧版会以 ERROR 级别打印，现已在服务启动时降噪为 DEBUG，
  不影响连接与下载；真正的失败会有可读的 BLE 错误提示。
- **`transcribe` 报未安装 funasr**：执行 `pip install -r requirements-asr.txt`
- **torchaudio 导入报 WinError 127**：torch 与 torchaudio 版本不配对，
  安装与 torch 同号的 torchaudio（如 `pip install torchaudio==2.9.1`）
- **REPL 中输入 Windows 路径**：反斜杠、正斜杠均可；含空格的路径用引号包住
- **USB 录音卡没被自动识别**：确认磁盘在“此电脑”中显示为**可移动磁盘**且盘内有 `record/`
  目录；插拔后最多等一个轮询间隔（默认 30s，可在卡片中调整）；也可在「USB 自动导入」卡片点“立即扫描”手动触发。
  若历史访问被拒（`E:\record` 无权限），请检查盘是否被其他程序占用。
- **担心自动删卡误删**：先开启「安全模式（只导入不删卡）」；任何情况下都可用
  `downloads/.usb_config.json` 把 `auto_delete` 设为 `false`。配置损坏时应用会自动进入
  “不导入/不删卡/不转写”的安全状态并写 ERROR 日志，不会静默删卡。
- **本地 ASR 服务未启动**：导入仍会完成（音频安全落盘），转写任务进入 `pending` 队列指数退避重试；
  可在卡片上“测试 ASR”探活，或设置 `fallback_local_asr=true` 回退进程内识别。
