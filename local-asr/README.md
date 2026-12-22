# local-asr · 本地离线语音转文字服务

基于 **SenseVoiceSmall（量化 ONNX）+ FSMN-VAD + funasr_onnx + onnxruntime** 的本地 ASR 服务，
提供 OpenAI 兼容的 `POST /v1/audio/transcriptions`，桌面端（录音笔控制台）与安卓端共用。

- **完全离线**：模型下载一次后不再联网，音频不出本机。
- **CPU 推理**：不需要 torch / CUDA，实测 RTF 0.008–0.048（见 `SELFTEST.md`）。
- **默认安全**：只监听 `127.0.0.1`；要对局域网开放必须显式 `--host 0.0.0.0` 并建议配 `--token`。
- **稳定**：任何坏请求都返回结构化 JSON 错误（4xx/5xx），进程不倒；推理串行 + 线程池排队，支持并发。

端口默认 **18080**。

---

## 1. 快速开始

```bat
:: 方式一：双击 run.bat（自动探测 Python：ASR_PYTHON → 项目根 .venv → 本目录 .venv → py -3.11 → python，
:: 并在依赖缺失时给出准确的 pip 安装命令）
run.bat

:: 方式二：命令行
cd /d D:\project\dsh\local-asr
C:\Users\calc48\.workbuddy\binaries\python\envs\nextproto\Scripts\python.exe server.py
```

启动后打印：

```
local-asr 1.0.0 · SenseVoiceSmall（cpu）· 端口 18080
模型缓存目录：D:\project\dsh\local-asr\models
加载 SenseVoiceSmall … 加载 FSMN-VAD …
模型加载完成：6.35s
服务就绪：http://127.0.0.1:18080  健康检查 /health
```

健康检查：

```bat
curl http://127.0.0.1:18080/health
{"ok":true,"engine":"sensevoice","model":"SenseVoiceSmall","device":"cpu","loaded":true,"version":"1.0.0","queue":0}
```

> 冷启动约 **7 秒**（模型常驻内存约 385MB）。首次运行且本地没有模型时，会先下载
> 约 **231MB** 模型（本机千兆带宽实测 19 秒），控制台会打印进度；也可先手动执行
> `python model_store.py` 预下载并生成 SHA-256 清单。

**依赖**：见 `requirements.txt`。如果目标 Python 环境没有 `python-multipart`
（FastAPI 解析 multipart 必需），把包装到 `local-asr/vendor/` 即可，`server.py` 会自动加载：
`pip install --target ./vendor python-multipart`。

---

## 2. 转写一次

```bat
curl.exe -X POST "http://127.0.0.1:18080/v1/audio/transcriptions" ^
  -F "file=@D:\record\note.wav" -F "language=auto"
```

返回（`json` 默认格式；`text` 在前保持 OpenAI 兼容，其余字段供两端展示与追溯）：

```json
{"text":"倒计时开始，准备起飞，总有好撤离完毕。",
 "model":"SenseVoiceSmall","engine":"sensevoice","device":"cpu",
 "duration":9.2,"duration_ms":9200,"elapsed":0.42,"elapsed_ms":420,
 "rtf":0.046,"language":"auto"}
```

> 桌面端把它们写进录音同名 `.meta.json`（`model` 形如 `local-asr:SenseVoiceSmall`），
> 安卓端显示在转写结果卡片（耗时/模型/引擎）；老客户端只读 `text` 不受影响。

`X-ASR-Token` 开启后加头：`-H "X-ASR-Token: <token>"`。

---

## 3. API

### 3.1 `GET /health`

```json
{"ok":true,"engine":"sensevoice","model":"SenseVoiceSmall","device":"cpu",
 "loaded":true,"version":"1.0.0","queue":0}
```

`loaded:false` 时 `ok` 也为 `false`，并额外带 `error` 字段说明原因（例如模型加载失败）。
`queue` 是当前正在处理/排队的请求数。

### 3.2 `POST /v1/audio/transcriptions`（OpenAI 兼容，multipart/form-data）

| 字段 | 必填 | 说明 |
|---|---|---|
| `file` | 是 | 音频文件。支持 wav / mp3 / m4a / flac / ogg / **录音卡裸 Opus（自动包 Ogg）** 等，内部统一转 16k 单声道 |
| `model` | 否 | 忽略（固定 SenseVoiceSmall）；传 OpenAI 的 `whisper-1` 也不报错，方便复用现成客户端 |
| `language` | 否 | `auto`（默认）/ `zh` / `en` / `yue` / `ja` / `ko` |
| `response_format` | 否 | `json`（默认）/ `text`（纯文本）/ `verbose_json`（含 duration/rtf/strategy 等诊断字段） |
| `prompt`、`temperature` | 否 | 忽略（后端不支持） |

成功：默认 `json` 返回 `{"text":…, "model":…, "engine":…, "device":…, "duration":…,
"duration_ms":…, "elapsed":…, "elapsed_ms":…, "rtf":…, "language":…}`；
`text` 只返回纯文本；`verbose_json` 额外返回 `strategy`、`chunks` 等诊断字段。

失败统一返回结构化 JSON（**不会 500 崩进程**）：

```json
{"error":{"message":"音频太短（0.30s），至少需要 0.5s","code":"audio_too_short","type":"invalid_request_error"}}
```

| HTTP | code | 触发条件 |
|---|---|---|
| 400 | `missing_file` | 没有 `file` 字段 |
| 400 | `empty_file` / `empty_audio` | 0 字节 / 解码后为空 |
| 400 | `audio_too_short` | 音频 < 0.5s |
| 400 | `bad_language` / `bad_response_format` | 参数非法 |
| 401 | `unauthorized` | 已配置 token 但请求没带/带错 `X-ASR-Token` |
| 413 | `file_too_large` / `audio_too_long` | 超过 300MB / 超过 1800s |
| 415 | `decode_failed` | 不是音频 / 文件损坏 |
| 422 | `no_speech` | 静音、纯噪声、未识别到人声 |
| 503 | `model_unavailable` / `model_loading` | 模型没加载成功 / 尚未就绪 |
| 504 | `timeout` | 超过单请求超时（默认 900s） |

### 3.3 `GET /metrics`

```json
{"requests":25,"failed":6,"last_rtf":0.0315,"last_duration_sec":9.2,
 "last_elapsed_sec":0.29,"peak_mem_mb":454.6,"uptime_sec":13.9,"rss_mb":397.6,"queue":0}
```

`peak_mem_mb` / `rss_mb` 是本进程工作集（Windows psapi，无 psutil 依赖）；`requests` 含失败请求。

### 3.4 `GET /` 与 `/docs`

`/` 返回服务信息（含实际模型缓存目录）；`/docs` 是自动生成的 Swagger UI。

---

## 4. 模型与缓存

### 4.1 默认搜索顺序（重要，避免重复下载 231MB）

服务启动时按下列顺序找模型，**第一个命中即用**：

1. 环境变量 `ASR_MODEL_CACHE`
2. `config.json` 的 `model_cache_dir`（可为空）
3. **`~/.cache/modelscope/hub`** ← 与桌面应用共用的标准目录
4. `local-asr/models/` ← 本目录自带的模型副本（本机交付时已放好）

判定规则：先在所有候选里找「模型已完整（文件齐全且非空）」的目录，**只读也直接用**；
都不完整时，选第一个可写目录去下载；都不行则报错退出并提示手动放置。

因此：
- 桌面应用若已把模型下载到 `~/.cache/modelscope/hub`，本服务**直接复用、不再下载**；
- 若两者都没有，服务会下载到 `~/.cache/modelscope/hub`（可写时）；写不了才落 `local-asr/models`；
- 想强制用某个目录：`set ASR_MODEL_CACHE=D:\models & run.bat` 或 `--cache-dir D:\models`。

> 本机交付说明：当前会话的沙箱不允许写 `~/.cache`，所以模型被下载到了
> `local-asr/models/`（230.9MB）。两者内容/清单一致；把该目录整体拷到
> `%USERPROFILE%\.cache\modelscope\hub` 后即可与桌面应用完全共用同一份文件。

### 4.2 模型清单

| 模型 | ModelScope 仓库 | 文件 | 大小 |
|---|---|---|---|
| ASR | `danieldong/sensevoice-small-onnx-quant` | `model_quant.onnx`、`config.yaml`、`am.mvn`、`chn_jpn_yue_eng_ko_spectok.bpe.model` | 241,549,620 B |
| VAD | `iic/speech_fsmn_vad_zh-cn-16k-common-onnx` | `model_quant.onnx`、`config.yaml`、`am.mvn` | 515,999 B |
| **合计** | | 7 个文件 | **242,065,619 B（230.9 MB）** |

逐文件的字节数 / SHA-256 / 下载耗时见 `SELFTEST.md` 与 `models_manifest.json`。

### 4.3 换模型

本服务只实现了 SenseVoiceSmall + FSMN-VAD 这一套（0.4.3 版 `funasr_onnx` 的其它模型如
Paraformer 也能加，但未做自检）。换模型 = 改 `model_store.py` 里的 `MODELS` 规格
（仓库 ID + 必需文件列表）+ 改 `AsrEngine.ensure_loaded()` 里构造的类，然后删掉旧缓存目录重跑。
**不建议**在没跑过 `selftest.py` 的情况下直接换，量化 ONNX 的输入契约差异会导致静默出错。

---

## 5. 性能（详见 `SELFTEST.md`）

| 场景 | 音频时长 | 服务端耗时 | RTF |
|---|---|---|---|
| 录音卡 9.2s WAV | 9.20s | 0.30s | 0.033 |
| 同内容裸 Opus | 9.25s | 0.27s | 0.030 |
| 现场 41s WAV（VAD 3 段） | 40.96s | 0.33s | 0.008 |
| TTS 27.2s 会议纪要 | 27.22s | 1.26s | 0.046 |

冷启动 7.0s；常驻 RSS ≈ 385MB，峰值 ≈ 455MB；10 次连续转写 RSS +1.9MB（无泄漏趋势）。

---

## 6. 安全：默认只给本机，局域网开放需显式操作

### 6.1 本机使用（默认）

`host = 127.0.0.1`，只有本机能访问，无需 token。

### 6.2 让安卓手机/局域网设备访问

```bat
run.bat --host 0.0.0.0 --token my-secret-token
```

- 仅当 `--host 0.0.0.0` 时才会监听所有网卡；此时**建议必须配 token**（不配会在日志里告警）。
- 客户端请求带 `X-ASR-Token: my-secret-token`（也接受 `Authorization: Bearer my-secret-token`）。
- 安卓端示例（Retrofit/OkHttp 或直接 URL）：`http://<电脑局域网IP>:18080/v1/audio/transcriptions`，
  multipart 字段名 `file`，头部加 token。
- 查本机局域网 IP：`ipconfig`，取 WLAN 适配器的 IPv4。
- 放行防火墙：首次监听时 Windows 会弹窗，选「允许专用网络访问」。

### 6.3 ⚠ 局域网暴露风险（务必读）

- 服务**没有**用户体系、限流和审计，只靠一个共享 token；token 泄露 = 任何同网设备都能调用。
- 转写内容（音频与文本）不进日志正文，但错误信息会回显部分上下文。
- 不要把 18080 端口映射到公网 / 路由器端口转发；公共 Wi-Fi 下不要 `--host 0.0.0.0`。
- 需要跨网络使用时，用 WireGuard/Tailscale 等组网，而不是直接暴露端口。

---

## 7. 配置项（`config.json`，均可被命令行覆盖）

| 键 | 默认 | 说明 |
|---|---|---|
| `host` | `127.0.0.1` | 监听地址 |
| `port` | `18080` | 端口 |
| `token` | `""` | 非空则强制校验 `X-ASR-Token` |
| `model_cache_dir` | `""` | 空 = 自动搜索（见 4.1） |
| `ffmpeg_dir` | `D:\ffmpeg\bin` | ffmpeg 所在目录（解码 opus/mp3 等必需） |
| `max_upload_mb` | `300` | 单请求上传上限 |
| `max_duration_sec` | `1800` | 单请求音频时长上限（30 分钟） |
| `request_timeout_sec` | `900` | 单请求处理超时 |
| `max_concurrency` | `2` | 并发处理数（推理仍串行，排队执行） |
| `intra_op_num_threads` | `8` | onnxruntime 线程数 |
| `textnorm` | `withitn` | `withitn` 带标点并把「百分之十八」写成「18%」；`woitn` 纯文本（自检里 CER 更低） |
| `auto_gain` | `true` | 峰值归一化到 0.9，轻录音也能识别 |
| `log_level` | `INFO` | DEBUG/INFO/WARNING/ERROR |

命令行参数：`--host --port --token --cache-dir --threads --textnorm --no-gain --max-upload-mb --max-duration-sec --log-level --config`。

### 分块策略（长音频）

- **≤30s：整段识别**（模型在 30s 窗口内最准；本机录音卡样本上 VAD 反而会漏掉轻语音）。
- **>30s：按 VAD 语音段切块**（两端各补 200ms，单段超 25s 再切），避免固定窗口把词切断；
  VAD 一段都没检出、或覆盖率 <2% 时退回固定 25s 窗口；VAD 分块全空时再兜底重试一次固定窗口。

---

## 8. 已知限制

1. **中文/多语种混合文本偶尔有 1–2 字不稳定**：onnxruntime 多线程浮点累加顺序不同，
   同一段音频连续转写可能出现「撤离」/「证撤离」这类差异（10 次里出现 4 种文本）。
   要完全可复现可把 `intra_op_num_threads` 设为 1（会慢 2–3 倍）。
2. **录音卡的 FSMN-VAD 漏检偏多**（9.2s 样本只覆盖 1.5s / 16%），所以短音频不做 VAD；
   极轻语音的超长录音仍可能被 VAD 漏掉，可临时用 `--textnorm`/`--max-duration-sec` 之外的
   方式不好解决，建议先切段上传（见 SELFTEST.md 的说明）。
3. 推理 **CPU only**：RTX 4060 未使用（onnxruntime-gpu 需要 CUDA/cuDNN，会增加发布复杂度）。
4. 只支持 SenseVoiceSmall；标点、时间戳、说话人分离都不在本服务范围内（`verbose_json` 只给整段）。
5. 单进程单模型；多进程需要各自加载约 385MB 内存。

---

## 9. 排查

| 现象 | 处理 |
|---|---|
| `/health` 里 `ok:false` + `error` | 看启动日志；多为模型缺失或 onnxruntime 装错版本 |
| 启动报 `模型下载失败` | 先 `python model_store.py` 手工下载，或按 4.1 把模型放到缓存目录 |
| 上传 mp3/opus 报 415 | 缺 ffmpeg：确认 `D:\ffmpeg\bin\ffmpeg.exe` 存在，或改 `ffmpeg_dir` |
| 报 `python-multipart` / form 解析错误 | `pip install --target ./vendor python-multipart`（server.py 自动加载） |
| 端口占用 | `--port 18081` 换端口；查占用 `netstat -ano | findstr 18080` |
| 局域网连不上 | 确认用了 `--host 0.0.0.0`、防火墙放行、手机和电脑同一网段、URL 用电脑 IP |

---

## 10. 文件说明

| 文件 | 作用 |
|---|---|
| `server.py` | FastAPI 服务（含音频解码、VAD 分块、错误处理） |
| `model_store.py` | 模型缓存目录选择、下载、SHA-256 清单（可单独运行：`python model_store.py`） |
| `selftest.py` | 自检脚本（冷启动/RTF/CER/边界/并发/稳定性），产出 `selftest_report.json` |
| `config.json` | 默认配置 |
| `run.bat` | 双击启动 |
| `requirements.txt` | 依赖 |
| `SELFTEST.md` | 自检记录（数据表，交付文档引用） |
| `models_manifest.json` | 模型文件字节数 / SHA-256 / 下载耗时清单 |
| `selftest_report.json` | 最近一次自检的原始数据 |
| `models/` | 本机交付的模型副本（沙箱不能写 `~/.cache` 时的落点） |
| `vendor/` | 可选依赖（python-multipart）兜底目录 |
| `fixtures/` | 自检用边界音频（空文件/静音/0.3s/非音频），可随时重生成 |
