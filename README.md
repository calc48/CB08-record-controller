# CB08 / QS668 AI 录音卡 · 本地优先全栈套件

这是一套面向 **QS668 AI 录音卡（BLE 广播名 CB08）** 的独立配套软件，覆盖录音卡控制、录音文件导出、语音转写、USB 自动归档和会议纪要生成。项目提供桌面控制台、Android 原生客户端、微信小程序以及可复用的本地 ASR 服务。

项目围绕“**音频先落盘、能力尽量留在本地、处理结果可追溯**”设计：没有独立显卡也能在 CPU 上完成本地转写；手机可以通过局域网复用电脑上的本地 ASR，也可以按需选择兼容 OpenAI 接口的云端服务。

> **硬件资料边界**
>
> 本仓库是录音卡的**配套软件**，不包含录音卡本身的主控、射频、音频、电池、结构设计、原理图、PCB、固件或量产测试资料。因此第 2 节提供的是**使用现有成品硬件所需的清单与连接步骤**，不是“采购电子元器件后自行制造录音卡”的生产 BOM 或焊接教程。

## 目录

- [一、项目介绍与功能特性](#一项目介绍与功能特性)
- [二、硬件 BOM 清单与组装教程](#二硬件-bom-清单与组装教程)
- [三、软件部署指南（按硬件条件分档）](#三软件部署指南按硬件条件分档)
- [四、使用示例与效果展示](#四使用示例与效果展示)
- [五、已知限制与排障提示](#五已知限制与排障提示)
- [六、更多文档](#六更多文档)

---

## 一、项目介绍与功能特性

### 1.1 系统组成

| 组件 | 技术栈 | 定位 |
| --- | --- | --- |
| **桌面端** `record cards web/desktop` | Python、bleak、FastAPI、原生 HTML/CSS/JS | 录音卡控制台，提供 CLI REPL 和浏览器 Web UI；支持本地转写、USB 自动导入及 AI 摘要 |
| **Android 原生端** `record cards apk/CB08RecordCard` | Java、Android 平台 API（无 Gradle / 第三方 UI 框架依赖） | 面向手机的 BLE 录音卡客户端，当前版本 **v1.3.1（versionCode 8）** |
| **微信小程序** `record cards web/miniprogram` | 微信小程序原生 JavaScript / WXML / WXSS | 轻量的手机端入口，使用 BLE 与云端 ASR、摘要服务 |
| **本地 ASR 服务** `local-asr` | Python、FastAPI、funasr-onnx、ONNX Runtime | 提供 OpenAI 兼容转写接口，模型为 SenseVoiceSmall（量化 ONNX）+ FSMN-VAD，**仅 CPU 推理** |

```mermaid
flowchart LR
    card["QS668 / CB08 录音卡<br/>BLE + 磁吸 USB"]
    desktop["桌面端<br/>CLI REPL / Web 控制台"]
    localasr["local-asr<br/>SenseVoiceSmall ONNX · CPU"]
    android["Android 原生端<br/>CB08RecordCard v1.3.1"]
    mini["微信小程序"]
    cloud["云端 API<br/>ASR / LLM"]

    card <-->|BLE| desktop
    card -->|"USB 可移动盘 record/"| desktop
    desktop -->|"USB 自动导入 HTTP :18080"| localasr
    card <-->|BLE| android
    card <-->|BLE| mini
    android -->|"局域网 HTTP（可选）"| localasr
    android -.->|"HTTPS（可选云端 ASR）"| cloud
    mini -.->|"HTTPS（云端 ASR / LLM）"| cloud
```

### 1.2 功能特性

**桌面端（CLI + Web 控制台）**

- BLE 扫描与连接、电量/容量/固件版本/授权码查询、时间同步。
- 文件列表、WAV/Opus 下载、断点续传、分段下载、删除；实时音频推流、录音开始/暂停/继续/保存和增益设置。
- 本地离线语音转写，支持同名 `.txt` 输出；Web 界面支持下载进度、WAV 在线试听与实时事件推送。
- **USB 自动导入**（Windows）：检测可移动盘 `record/` → 按文件名分组 → 复制并做大小与 SHA-256 校验 → 可选删卡 → 调用本地 ASR → 生成音频、同名 `.txt` 和 `.meta.json`。
- 安全模式 `dry_run` 只导入、不删卡；校验失败会保留源文件并重试，适合首次使用。
- **AI 摘要**：在 Web 端调用 DeepSeek、OpenAI 兼容中转站或本地 Ollama，生成主题、摘要、关键观点、待办、决定、风险等结构化内容，并渲染可交互思维导图，支持导出 Markdown 等格式。
- macOS / Linux 的核心 BLE 代码路径与 Windows 共用，但本项目的完整真机验收、USB 自动检测在 Windows 上完成；USB 自动导入目前仅 Windows 支持。

**Android 原生端（v1.3.1）**

- 四个页面：**状态 / 控制 / 文件 / 转写**。
- BLE 扫描、连接、设备信息读取、一键体检（权限、蓝牙、存储、转写服务、异常日志等）。
- 录音开始/暂停/继续/结束并保存、录音增益、时间同步；实时显示设备状态与录音时长。
- 文件列表、单个/批量下载到手机 `下载/RecordCard`；WAV/Opus 完整性检查，批量任务由前台服务承载，可取消并只重试失败项。
- 转写支持任意 OpenAI 兼容的 `/v1/audio/transcriptions` 服务，也可一键发现并调用同一 Wi-Fi 下的 `local-asr`。
- 转写前做人声门禁与重复转写提示；保存 `.txt` 时同时生成同名 `.json` 元数据（模型、引擎、耗时、字数等）。
- API Key 通过 AndroidKeyStore AES/GCM 加密后保存在本机；公网地址强制 HTTPS，局域网 HTTP 会明确提示明文风险。


**本地 ASR 服务**

- 提供 `POST /v1/audio/transcriptions`（OpenAI 兼容）、`GET /health` 和 `GET /metrics`。
- 默认只监听 `127.0.0.1:18080`；使用 `--host 0.0.0.0` 可让同一局域网内的 Android 手机调用。
- 模型首次使用自动下载；之后可断网转写。当前只支持 **SenseVoiceSmall**，不提供说话人分离或时间戳级输出。

### 1.3 仓库结构

```text
.
├── local-asr/                         # 独立本地语音转文字 HTTP 服务
├── record cards web/
│   ├── desktop/                       # 桌面端：CLI、Web、ASR、USB 自动导入
│   └── miniprogram/                   # 微信小程序
├── record cards apk/CB08RecordCard/   # Android 原生端源码、资源与离线构建脚本
├── 应用完善/                          # 方案、模型自检与 v1.3 验收报告
├── research/                          # 竞品与协议调研笔记
├── docs/images/                       # README 使用的界面截图
├── report-build/                      # 调研报告生成素材
└── .gitignore                         # 排除环境、模型、录音、构建物和密钥
```

模型权重、预编译 APK、虚拟环境、真实录音、真机原始日志和签名密钥均不进入 Git。Android APK 需从源码自行构建，或在项目正式发布后从维护者提供的 Release 获取。

---

## 二、硬件 BOM 清单与组装教程

### 2.1 当前的硬件前提

| 项目 | 已有证据 / 状态 |
| --- | --- |
| 配套整机 | QS668 AI 录音卡，BLE 广播名 **CB08** |
| 实测固件 | **V1.0.0**（其他固件版本未验证） |
| BLE 服务 | Service `0xAE20`；写特征 `0xAE21`；通知特征 `0xAE22`、`0xAE23` |
| 有线导入 | 通过磁吸 USB 连接电脑，Windows 识别为可移动磁盘，盘内有 `record/` 目录 |
| 真机验收 | Windows 电脑 + QS668/CB08；Android 真机为 Redmi 2407FRK8EC / Android 15 |
| **缺少的硬件资料** | 主控/蓝牙 SoC、音频器件、存储、电池、电源管理、按键/外壳、原理图、PCB、Gerber、结构图、固件源码、烧录与校准资料 |

由于缺少上述硬件设计资料，本仓库**无法提供可信的电子元器件 BOM、PCB 打样参数、焊接顺序、接线图或固件烧录教程**，也不应以推测代替这些资料。本节继续提供的是：使用现有成品录音卡完成整套软件部署所需的**整机与网络清单**。

### 2.2 使用侧硬件清单（部署用，不是生产 BOM）

| 物料 | 数量 | 何时需要 | 说明 |
| --- | --- | --- | --- |
| QS668 AI 录音卡（广播名 CB08） | 1 | 始终需要 | 仓库不附带硬件；应使用与实测固件 V1.0.0 相同或已验证兼容的设备 |
| 可运行 Python 的电脑 | 1 | 桌面端、本地 ASR、构建 Android APK | 真机验收在 Windows 上完成；需要可用的系统蓝牙适配器。CPU 即可运行本地 ASR，不要求独立显卡 / CUDA |
| Android 手机 | 1 | 使用原生 Android 客户端 | Android 8.0+；需支持 BLE。真机实测 Android 15；若调用电脑上的 `local-asr`，手机与电脑需在同一局域网 |
| Wi-Fi 局域网 / 路由器 | 1 套 | Android 调用电脑本地 ASR 时 | 手机与电脑需同一网段，电脑防火墙放行专用网络的 18080 端口 |
| 可用的磁吸 USB 连接 | — | Windows USB 自动导入或 USB 管理 | 连接后电脑应能识别可移动磁盘及 `record/` 目录 |

软件依赖（Python、FFmpeg/ffprobe、Android SDK/JDK）不列为硬件物料，部署方法见第 3 节。**只有云端转写需求时，运行时可以没有电脑、没有本地模型、没有独显；但构建 APK 或发布小程序仍需一台开发机。**

### 2.3 整机连接步骤（使用侧的“组装 / 接线”）

1. **准备成品录音卡**：按厂商说明充电并开机，确认设备可独立工作；本仓库不包含充电规格或拆机维修指引。
2. **选择连接方式**：同一时刻只让一个上位机占用录音卡的 BLE。电脑扫描前，先关闭手机 App 对录音卡的连接，必要时关闭手机蓝牙后重试。
3. **电脑 BLE 路径**：打开电脑蓝牙，启动桌面端，在 Web 页面点击扫描并选择广播名 **CB08** 的设备；如果系统显示已配对，直接连接即可，不必重复配对。
4. **电脑 USB 路径**：用磁吸 USB 将录音卡接到电脑，确认出现可移动盘且盘内有 `record/`。首次使用 USB 自动导入时先开启「安全模式（只导入不删卡）」，验证文件完整后再考虑开启校验后自动删卡。
5. **Android 路径**：构建并安装 APK（见 3.7 节），按首次启动引导授予附近设备、通知、音频读取等权限，打开蓝牙后选择广播带 `0xAE20` 服务的 **CB08 录音卡**。
6. **Android 本地转写路径**：电脑与手机连接同一 Wi-Fi，在电脑启动可被局域网访问的 `local-asr`（见 3.3 节）；在 Android 的「转写 → 使用本地服务」中填入电脑 IP 和端口 18080，再点「检测服务」和「测试连接」。
7. **首次验收**：桌面端可执行只读的 `smoke` 巡检；Android 端可使用「一键体检」查看权限、蓝牙、存储、转写服务与录音卡状态。

以上步骤完成的是**成品硬件的连接与软件部署**。仓库不包含自制录音卡的零件装配或电路调试流程。

---

## 三、软件部署指南（按硬件条件分档）

### 3.1 选择适合的梯度

| 档位 | 典型硬件条件 | 推荐软件组合 | 转写 / 摘要位置 | 数据与取舍 |
| --- | --- | --- | --- | --- |
| **T0 云端轻量** | 运行时只有 Android 手机或微信；有网络，愿意配置云 API Key | Android 原生端或微信小程序 | Android：OpenAI 兼容云端 ASR；小程序：云端 ASR + LLM | 不装本地模型、不要求电脑有独显；录音/文本会发送给所选服务商，可能产生费用 |
| **T1 仅 BLE 管理** | 配置较低、只需取文件的电脑 | 桌面端核心 CLI | 不提供转写与摘要 | 只装 BLE 依赖；适合把文件导出后再交给其他服务处理 |
| **T2 CPU 全本地（推荐）** | 普通 CPU 电脑，无需独显；可选一台同 Wi-Fi 的 Android 手机 | `local-asr` + 桌面端完整功能 + Android 可选 | SenseVoiceSmall 量化 ONNX，CPU；摘要可按需留在本地（见 T3） | 模型约 231 MiB，常驻内存约 385 MB；转写音频与文本留在本机 / 局域网；首次需联网下载依赖和模型 |
| **T3 离线增强** | 在 T2 基础上内存较充裕（桌面 UI 对本地 Ollama 的建议是 16 GB 以上） | T2 + 自行安装 Ollama 本地模型 | 本地转写 + 本地摘要与思维导图 | 可把摘要链路也留在本机；摘要速度与质量取决于本机内存及所选的 Ollama 模型 |

> **关于 GPU**：本项目的 `local-asr` 使用 `onnxruntime` 的 CPU 执行路径，不需要 CUDA、cuDNN 或 NVIDIA 显卡；验收机的 RTX 4060 并未参与 ASR 推理。若希望加速 LLM 摘要，是否使用显卡由外部 Ollama 配置决定，不属于本仓库承诺。

### 3.2 通用准备：Python、FFmpeg 与模型

以下命令以 **Windows PowerShell**、仓库根目录为起点；PowerShell 中带空格的路径需要加引号。macOS / Linux 请把虚拟环境解释器换成 `.venv/bin/python`，并把 `.bat` 启动脚本替换为对应的 `python main.py` / `python server.py` 命令。

1. **Python**：桌面端要求 Python 3.10+；`local-asr` 与启动脚本在 Windows 上以 **Python 3.11** 验收，建议统一使用 3.11。可执行 `py -3.11 -m venv .venv` 在仓库根目录创建虚拟环境；已有 `.venv` 可跳过。
2. **FFmpeg / ffprobe**：解码 Opus、MP3 等压缩音频需要两者可用。将 [local-asr 配置](local-asr/config.json) 中的 `ffmpeg_dir` 从示例值改成自己的安装目录，例如 `"C:\\ffmpeg\\bin"`，或确保可执行文件在 `PATH` 中。
3. **本地模型**：`local-asr` 首次启动会下载约 231 MiB 模型到缓存目录（优先 `~/.cache/modelscope/hub`，否则使用 `local-asr/models/`）；模型不入库。离线机器可先执行 `python model_store.py` 预下载，或把已校验的模型目录复用到目标机，并用 `--cache-dir` / 环境变量 `ASR_MODEL_CACHE` 指定位置。

### 3.3 T2：CPU 全本地（推荐）

在仓库根目录执行：

```powershell
py -3.11 -m venv .venv
.\.venv\Scripts\python.exe -m pip install --upgrade pip

# 1) 本地 ASR HTTP 服务（供 Android 局域网调用、桌面 USB 自动导入使用）
.\.venv\Scripts\python.exe -m pip install -r local-asr\requirements.txt

# 2) 桌面端：BLE 核心 + Web 后端 + 进程内本地转写
.\.venv\Scripts\python.exe -m pip install -r "record cards web\desktop\requirements.txt"
.\.venv\Scripts\python.exe -m pip install -r "record cards web\desktop\requirements-web.txt"
.\.venv\Scripts\python.exe -m pip install -r "record cards web\desktop\requirements-asr.txt"
```

**启动本地 ASR 服务（终端 1）**

```powershell
cd local-asr
.\run.bat
# 或者：..\.venv\Scripts\python.exe server.py
```

另开终端检查：`curl.exe -fsS http://127.0.0.1:18080/health`。返回 `"ok": true` 即模型已就绪；若首次启动仍需下载模型，请等待日志提示加载完成。

**启动桌面端 Web 控制台（终端 2，回到仓库根目录后）**

```powershell
cd "record cards web\desktop"
..\..\.venv\Scripts\python.exe main.py --web --host 127.0.0.1 --port 8000
# Windows 也可直接运行 .\start_web.bat
```

浏览器打开 <http://127.0.0.1:8000>。默认监听回环地址，不需要把 Web 控制台暴露到公网。

> **两条转写调用链的区别**
> - 桌面 Web/CLI 的「转写」使用桌面进程内的 `recorder.asr`（因此要安装 `requirements-asr.txt`），并会自动探测、复用 `local-asr/models/` 中已下载的模型，避免重复下载。
> - `local-asr` HTTP 服务主要供 **Android 局域网转写**与**桌面 USB 自动导入流水线**使用，默认地址 `http://127.0.0.1:18080`。
> - 如果只在桌面使用、内存较紧张，可以不常驻 `local-asr` 服务；若只给手机用，则不必启动桌面 Web。

**让 Android 手机访问本地 ASR**

Windows 防火墙需放行专用网络的 18080 端口，且 Android 与电脑处于同一 Wi-Fi。电脑端改用可被局域网访问的监听地址，并设置令牌：

```powershell
cd local-asr
.\run.bat --host 0.0.0.0 --token "请替换为自己的长随机令牌"
```

在 Android「转写 → 使用本地服务」中填电脑的局域网 IP，点「填入」，把上面的令牌填入 **API Key**，模型保留 `whisper-1` 即可，然后点「检测服务」→「测试连接」。服务只应在可信局域网使用，**不要做公网端口映射**；明文 HTTP 会传输音频与令牌。

> 注意：当前桌面 USB 自动导入的本地 ASR 客户端不携带 `X-ASR-Token`。若 `local-asr` 为局域网访问启用了 `--token`，桌面 USB 流水线的 HTTP 转写可能鉴权失败；可在 USB 配置中启用 `fallback_local_asr=true` 使用进程内回退，或只在可信回环 / 隔离环境使用无令牌的默认监听。不要在公网暴露无令牌的 `0.0.0.0:18080`。

### 3.4 T0：云端轻量路线

这条路线不需要本地模型或独显，只需手机和网络；代价是录音会上传到你选择的云服务。

- **Android 原生端**：安装 APK 后进入「转写」页，填完整的 OpenAI 兼容端点（或服务商 base URL）、API Key、模型和语言，先点「测试连接」。公网端点必须使用 HTTPS；本地局域网服务可用 HTTP，但应用会二次确认明文风险。Android 端当前只做转写，不提供 AI 摘要。
- **微信小程序**：按[小程序说明](<record cards web/miniprogram/README.md>)在微信开发者工具导入 `record cards web/miniprogram`、填写自己的 AppID，并在「API 配置」中设置 ASR（阿里云百炼 Paraformer）与 LLM（DeepSeek）的 Key。仅真机预览/使用时走微信蓝牙；正式发布还需按微信平台要求配置隐私声明与合法域名。

云端服务可能产生费用，具体额度、价格和数据留存政策以服务商当前条款为准。不要将真实 API Key 写入源码或提交到仓库。

### 3.5 T1：仅 BLE 管理的低配路线

只需要扫描、读取设备信息、下载录音或控制录音，不做转写/摘要/Web 时，仅安装桌面核心依赖：

```powershell
py -3.10 -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r "record cards web\desktop\requirements.txt"
cd "record cards web\desktop"
..\..\.venv\Scripts\python.exe main.py -o downloads
```

随后进入 CLI REPL，可执行 `scan`、`connect 0`、`list`、`download 0` 等命令。该路线不安装 FastAPI、ONNX Runtime 或 `funasr`，也不占用模型内存。

### 3.6 T3：离线摘要增强

本地转写本身已可完全离线；如需摘要和思维导图也不出本机，可另行安装 [Ollama](https://ollama.com/)，并拉取一个本机能够承载的模型（桌面设置界面示例为 `qwen2.5:7b`，建议 16 GB 以上内存）：

```powershell
ollama pull qwen2.5:7b
# 桌面版通常会自动运行 Ollama 服务；如未运行，再单独执行 ollama serve
```

在桌面 Web 控制台进入「AI 摘要设置」，选择 **本地 Ollama**、确认地址（默认 `http://127.0.0.1:11434/v1`）与模型名，启用后先「测试连接」。未配置 LLM 不影响录音管理、下载与本地转写；也可以改用 DeepSeek 或 OpenAI 兼容中转站。

### 3.7 从源码构建并安装 Android 客户端

仓库不提交预编译 APK 和签名库，按 Android 子目录的[使用说明](<record cards apk/使用说明.md>)与[更新日志](<record cards apk/更新日志_apk.md>)构建：

1. 安装 **JDK 25**（脚本默认查找 Windows 下的 Microsoft JDK 25）、Android SDK **Build-Tools 36.0.0** 和 **Platform `android-37.0` 的 `android.jar`**。当前 [build.py](<record cards apk/CB08RecordCard/build.py>) 顶部的 `SDK`、`BUILD_TOOLS`、`PLATFORM`、`JDK` 是原开发机路径，其他机器请先改成自己的安装路径。
2. 在 PowerShell 中设置自己的签名口令，再执行离线构建：

```powershell
$env:CB08_KS_PASS = "请替换为自己的强口令"
$env:CB08_KEY_ALIAS = "cb08key"
cd "record cards apk\CB08RecordCard"
..\..\.venv\Scripts\python.exe build.py
```

3. 构建成功后产物在 `output\CB08RecordCard.apk`（该目录和 `*.apk` 被 `.gitignore` 忽略）。安装到已开启 USB 调试的手机可执行：

```powershell
adb install -r "output\CB08RecordCard.apk"
```

也可以把 APK 复制到手机后直接点击安装。首次启动请按界面引导授予「附近的设备」、通知、读取音频等权限，再打开蓝牙并扫描连接 CB08。无设备时可运行 `python run_tests.py` 做协议回归。**不要提交 `keystore/`、签名口令或任何真实 API Key；正式发布前务必移除构建脚本中的开发用默认口令并妥善备份发布密钥。**

### 3.8 微信小程序部署摘要

1. 安装微信开发者工具，选择「导入项目」，目录指向 `record cards web/miniprogram`，填入自己的 AppID（[project.config.json](<record cards web/miniprogram/project.config.json>) 内是占位符）。
2. 在转写页的 API 配置中填写自己的云端 ASR 与 DeepSeek Key；不要将其硬编码进小程序源码。
3. 用开发者工具生成预览二维码，手机微信扫码并允许蓝牙权限，即可扫描连接 QS668/CB08 录音卡。它是独立的云端实现，不支持在本机运行 SenseVoice 或 Ollama。

---

## 四、使用示例与效果展示

以下示例均基于仓库内已经存在的程序和验收记录；截图来自 Android v1.3 迭代的验收目录，已复制到 `docs/images/` 供 README 稳定引用。

### 4.1 桌面端：从录音卡到本地文本

安装 3.3 节 T2 依赖并启动桌面端后：

1. 打开 <http://127.0.0.1:8000>，在设备区域点「扫描」；确认是广播名 **CB08**，选择设备并连接。
2. 进入文件页刷新列表，选择一条录音下载；或在概览页打开「USB 自动导入」卡片，插上磁吸 USB 后等待状态变为已导入。
3. 选择已下载的音频执行「转写」；若使用本地模型，需安装 `requirements-asr.txt` 并等待首次模型下载完成。转写结果可保存为同名 `.txt`，并产生 `.meta.json` 溯源信息。
4. 如需会议纪要，先在「AI 摘要设置」中选择 DeepSeek、兼容中转站或本地 Ollama，点「测试连接」，再对已转写的录音点「AI 摘要」，在结构化摘要与思维导图两个页签间查看或导出。

同等的 CLI 操作：

```text
record> scan
record> connect 0
record> smoke          # 只读安全巡检
record> list
record> download 0
record> transcribe 0   # 使用桌面进程内 ASR；需安装 requirements-asr.txt
```

Windows 插上磁吸 USB 后，自动导入的闭环是：**发现可移动盘 → 复制 → 大小 + SHA-256 校验 → 校验通过后才可按配置删卡 → 调用本地 ASR → 写入同名 `.txt` 与 `.meta.json`**。默认归档目录为 `downloads/YYYY-MM-DD/`，首次使用建议开启安全模式 `dry_run`，确认无误后再考虑自动删卡。

### 4.2 调用本地 ASR 的 HTTP 示例

先按 3.3 节启动 `local-asr`，再对任意本地音频（WAV、MP3、M4A、FLAC、OGG、裸 Opus 等）发起请求。以下用 Windows 自带 `curl.exe` 为例：

```powershell
curl.exe -X POST "http://127.0.0.1:18080/v1/audio/transcriptions" `
  -F "file=@C:\notes\meeting.wav" `
  -F "language=auto"
```

返回字段节选示例（文本内容因录音而异）：

```json
{
  "text": "转写后的文本……",
  "model": "SenseVoiceSmall",
  "engine": "sensevoice",
  "device": "cpu",
  "duration": 9.2,
  "elapsed": 0.36,
  "rtf": 0.040,
  "language": "auto"
}
```

如果服务用 `--token` 启动，请求需带 `-H "X-ASR-Token: <令牌>"`（或 `Authorization: Bearer <令牌>`）。纯静音会返回结构化 `422 / no_speech`，而不是崩溃；空文件、非音频、超限文件也都有对应的 JSON 错误码。

### 4.3 Android 端界面

下面三张是 Android 验收过程截图：状态页显示扫描入口与一键体检，控制页用于远程录音，转写页可选用电脑上的本地 ASR 服务。

<p align="center">
  <img src="docs/images/android-status.png" width="240" alt="Android 状态与设备连接页">
  <img src="docs/images/android-control.png" width="240" alt="Android 录音控制页">
  <img src="docs/images/android-local-asr.png" width="240" alt="Android 配置局域网 local-asr 服务">
</p>

Android 端典型流程：**授权 → 扫描连接 CB08 → 将录音下载到手机 → 在「转写」选择录音 → 使用本地服务或云端兼容服务 → 转写 → 保存 `.txt` + `.json`**。本地服务只需在电脑与手机同 Wi-Fi 时启动一次；手机端用「使用本地服务」发现电脑并检测健康状态，不要求手机有独显或运行模型。

### 4.4 微信小程序示例

导入小程序、填好 AppID 与云端 Key 后，真机预览 → 允许蓝牙 → 扫描并连接 QS668 → 在文件页下载/播放录音 → 在转写页发起云端识别与摘要。小程序 README 记录了相应界面和 ASR/LLM 配置步骤；该模块依赖第三方云服务，未包含在此仓库的本地 ASR 离线闭环中。

### 4.5 验收记录中的效果数据

下列数字摘自仓库内的验收与自检记录，用于说明当前实现的实测表现，不是对所有机器、录音内容和网络环境的性能承诺：

| 验证项 | 记录值（历史验收数据） |
| --- | --- |
| 本地 ASR 速度（CPU） | 验收机 i7-13650HX / 16 GB：13.4 s 音频 → 0.506 s（RTF 0.037）；69.2 s → 4.04 s（RTF 0.058）；9.2 s → 0.36 s（RTF 0.040）；未使用 RTX 4060 |
| 本地 ASR 资源 | 常驻内存约 385 MB、峰值约 455 MB；连续 10 次转写 RSS 增量约 1.9 MB，无明显泄漏趋势；从启动到 `/health` 就绪约 7 s |
| Android 真机转写 | 9.2 s 录音 → 0.36 s，RTF 0.040；保存同名 `.txt` + `.json`；一键体检在真机达到 8/8 全绿 |
| Android 测试 | v1.3 记录：离线断言 **730/730**；Android 17 模拟器端到端 **15 PASS / 3 SKIP / 0 FAIL**；Android 15 真机 **12 PASS / 1 SKIP / 0 FAIL**；APK 158,142 字节（约 154 KiB） |
| 桌面端 USB / API | USB 假卡端到端 **18/18**；真实录音卡零点击自动导入 1 条并生成同名 `.txt`；真实 Web API + 真实 ASR 的假卡 4 条中 3 条成功转写、1 条静音归为 `empty_result`、0 失败 |
| 桌面端测试与修复 | v1.3 验收记录桌面单测 105 项全绿；后续更新日志记录 ASR 缓存回退、配对、录音控制等回归后达 111 项全绿。两处是不同文档时间点的记录，测试数量随迭代增加 |
| 产物与来源可追溯 | 本地 ASR 响应含模型、引擎、耗时、RTF 等字段；桌面 `.meta.json` 与 Android `.json` 记录模型/耗时/字数等信息；具体字段以当前源码和产物为准 |

模型归一化 CER、不同模型的对比数据以及完整测试证据，见[本地模型自检记录](<应用完善/任务2-2_本地模型自检记录.md>)和 [v1.3 验收报告](<应用完善/任务3_v1.3版本迭代修复与验收报告.md>)。

---

## 五、已知限制与排障提示

- **固件相关性**：协议实现基于 CB08 固件 V1.0.0。实测该固件的单文件删除 `2-8` 恒返回失败，可改用「清空设备文件」、录音卡本机操作或磁吸 USB 由桌面端处理；录音控制动作常不回结果包，软件按“已下发 + 状态查询”处理。其他固件版本可能不同。
- **Android 兼容范围**：`minSdk 26`（Android 8.0），但真机仅验证 Android 15；Android 17 模拟器完成端到端验证。Android 8–11 的低版本存储/权限分支尚无真机覆盖。
- **Android 蓝牙占用**：扫描不到或连接超时时，确认录音卡未被另一台手机或 App 占用，靠近设备并重新上电后再试；单次扫描窗口约 25 秒，支持兼容扫描。
- **本地 ASR 能力边界**：仅 SenseVoiceSmall 量化 ONNX；CPU 推理，默认 8 线程，可在 `local-asr/config.json` 调整 `intra_op_num_threads` 或命令行指定 `--threads`；不支持说话人分离/时间戳级产品输出。多线程浮点计算可能令极少数词语不完全可复现。
- **模型或 ffmpeg 报错**：`/health` 为 `ok:false` 时查看启动日志；上传 MP3/Opus 报 415 时检查 `ffmpeg_dir` 是否指向含 `ffmpeg.exe`、`ffprobe.exe` 的目录；缓存不可写可设 `ASR_MODEL_CACHE`，桌面端可设 `RECORDER_ASR_CACHE`。常用故障见[桌面端 README](<record cards web/desktop/README.md>)与 [local-asr README](local-asr/README.md)。
- **Android 本地服务离线**：依次确认电脑上的 `local-asr` 已启动、手机与电脑同网段、Windows 防火墙允许专用网络的 18080、`--host 0.0.0.0` 已生效；若启用了 `--token`，在手机端 API Key 中填写同一令牌。`http://127.0.0.1:18080` 在手机浏览器里指向手机本身，不是电脑；请填电脑的局域网 IP。
- **安全**：`local-asr` 无用户体系和限流，令牌只是共享密钥；仅用于本机或可信局域网，切勿映射到公网。签名库 `keystore/`、`.env`、模型、录音、运行下载目录和历史/证书/P12 等敏感文件已由 [.gitignore](.gitignore) 排除。**当前 [build.py](<record cards apk/CB08RecordCard/build.py>) 仍保留开发用默认口令作为兜底，公开仓库或正式发布前应改为强制读取环境变量并更换签名密钥；不要把默认口令继续当作正式签名方案。**

---

## 六、更多文档

| 主题 | 文档 |
| --- | --- |
| 桌面端完整安装、CLI 命令、Web API、USB 自动导入 | [桌面端 README](<record cards web/desktop/README.md>) |
| Android 安装、权限、四页操作、转写配置与故障排查 | [CB08 录音卡使用说明](<record cards apk/使用说明.md>) |
| Android 版本变更与固件差异 | [APK 更新日志](<record cards apk/更新日志_apk.md>) |
| 本地 ASR API、模型缓存、自检与性能 | [local-asr README](local-asr/README.md)、[自检记录](local-asr/SELFTEST.md) |
| BLE 协议帧格式、命令表与固件注意事项 | [桌面端协议文档](<record cards web/desktop/docs/协议.md>) |
| v1.3 迭代、真机 / 模拟器 / 离线验收证据 | [v1.3 版本迭代修复与验收报告](<应用完善/任务3_v1.3版本迭代修复与验收报告.md>) |
| 本地模型选型与资源数据 | [任务 2-2：本地模型自检记录](<应用完善/任务2-2_本地模型自检记录.md>) |

第三方库、ASR 模型、云服务及参考资料遵循各自许可证和使用条款；使用或再分发前请核对对应项目的授权要求。
