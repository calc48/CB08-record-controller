# 微信输入法 4.0.1「AI 录音笔」实现逆向分析（REA / Android 静态分析）

> 分析对象：`com.tencent.wetype` Android 4.0.1（versionCode 59201），2026-10-27 上线的「AI 录音笔」功能。
> 分析手段：APK 静态分析（aapt2 解析清单/资源、自写 DEX 解析器提取全部字符串与类名、jadx 1.5.6 反编译、REA `inspect_apk_signature`、native `.so` 字符串与导出符号分析）。
> 证据目录：`research/rea/evidence/`；本报告每条结论后标注证据来源（文件名 / 类名 / 方法 / 字符串）。
> **本报告不含任何运行时抓包或设备侧执行结论**；「未证实」项在文末集中列出。

---

## 0. 给报告用的三句话结论

1. **录音笔的实时转写与 AI 纪要都在云端完成**：客户端把 PCM 音频分块编码后，通过**原生 WebSocket + protobuf** 通道（`wetap::net::WcwssAPI`，protobuf 消息 `WtVoiceRecognize`）流式上传，服务端以带 `SEQ` 的**增量结果**回推；「智能纪要」是服务端生成的 **HTML 文档**（`RECAP_RESULT` + `HTML_VERSION` + `SHARE_TOKEN` + `COVER_URL`），并且**必须登录**（用户可见文案：「未登录无法生成纪要」）。
2. **APK 内没有可离线完成会议转写的 ASR 声学模型**：包内 152MB `assets` 里的 40 个 `.bin` 全部是输入法词典/语言模型（`index.json` 中 `in_ime_data: true`），唯一的 TFLite 模型 `wltm.bin` 的输入输出是 `char_seq`/`context` → `lm_logits`，属**输入法语言模型**；端侧真正与语音相关的只有**特征前端 + NN VAD**（`libNNVadEmbedJNI.so`、`res/raw/cms_40dim_chi`）。
3. **「离线语音」能力存在，但不是打包在 APK 里的本地能力，而是运行时下载的资源包**：离线解码器 `.so` 与模型通过资源中心（`hld.rescenter.offlineVoice`）下载后 `System.load()` 动态加载（`offline_voice_data.apk`、`offlineDir1~4`），而且录音笔的离线转写默认**上限只有 120 秒**（`voice_recorder_offline_max_sec` 默认 120，对应最长录音 10800 秒）。

---

## 1. 样本与基本信息

| 项 | 值 | 证据 |
|---|---|---|
| 包名 | `com.tencent.wetype` | `evidence/aapt2-badging.txt` |
| versionName / versionCode | **4.0.1 / 59201** | 同上 |
| compileSdk / targetSdk / minSdk | 36 / 36 / **24** | 同上 |
| ABI | **仅 arm64-v8a**（`lib/` 下只有 `arm64-v8a`，57 个 .so） | `evidence/apk-entry-list.json`、`asset-probe.txt` |
| 文件大小 | **230,561,398 字节（219.9 MiB）**，3,684 个 ZIP 条目 | 实测 + `apk-entry-list.json` |
| SHA-256 | `df62be88ea49afc54cbcd40e9cdf4029e79cdf3b90cebb09eb7ebe7e90621e73` | 实测，与 APK_PATH 记录一致 |
| 签名 | **v1（1 signer）+ v2（1 signer），v3/v3.1 缺失**；两者证书一致；自洽性通过 | `inspect_apk_signature`，evidence `ev_3223cb1b…` |
| 证书 SHA-256 | `9cff5c72f62319cad7a0b8515f6d788b0b462553f2db6037d4eaddfec1de9205` | 同上（**未做签名验证/信任链校验**，仅为声明值） |
| 体积构成 | `assets` 152.2MB / `lib` 98.4MB / 根目录 32.5MB（4 个 DEX 约 32.25MB + `resources.arsc` 1.8MB）/ `r/` 25.1MB | `apk_list.py` 输出、`asset-probe.txt` |

**加固判断（重要，避免过度断言）**：
- DEX **未加密/未剥离**：4 个 DEX 共解析出 **30,462 个 `class_defs`**、**216,788 条字符串**（去重 183,459），jadx 反编译了 8,787 个类（149 个类反编译失败）。`classes.dex` 8.5MB / `classes2.dex` 9.6MB / `classes3.dex` 10.1MB / `classes4.dex` 4.1MB。
- 但存在**类名混淆**（`hld.voicerecorder.A/B/C…M$A…`）、**资源目录重命名**（用 `r/` 替代 `res/`，如 `r/s/` 即 `res/raw/`）、以及 **Tinker/RFix 热修复**（`com.tencent.tinker.*`、`com.tencent.rfix.lib.engine.TinkerResultService`、`TinkerPatchService` 等）。
- 结论：**未见典型商业加固壳（如 DEX 整体加密/VM 化）的证据**；但 Tinker 热修复意味着**线上实际执行代码可在安装后被替换**，静态结论有时间点限制（见 §9）。

---

## 2. 权限与组件：后台录音能力

### 2.1 录音相关权限（`evidence/aapt2-badging.txt`）
```
android.permission.RECORD_AUDIO
android.permission.FOREGROUND_SERVICE
android.permission.FOREGROUND_SERVICE_MICROPHONE      ← 前台服务麦克风类型
android.permission.FOREGROUND_SERVICE_DATA_SYNC
android.permission.WAKE_LOCK
android.permission.POST_NOTIFICATIONS
android.permission.INTERNET / ACCESS_NETWORK_STATE / CHANGE_NETWORK_STATE
```
`uses-feature: android.hardware.microphone` 亦已声明。

### 2.2 录音笔专属组件（`evidence/aapt2-manifest.xmltree.txt`）

| 组件 | 属性 | 证据行 |
|---|---|---|
| `…hld.voicerecorder.VoiceRecorderService` | `exported=false`，`foregroundServiceType=0x80`（= **128 = FOREGROUND_SERVICE_TYPE_MICROPHONE**） | L231-234 |
| `…hld.voicerecorder.VoiceRecorderCaptureService` | `exported=false`，`process=":hld"`（独立进程），`foregroundServiceType=0x80` | L235-239 |
| `…hld.voicerecorder.VoiceRecorderActivity` | `exported=false`，`excludeFromRecents=true` | L320-328 |
| `…hld.voicerecorder.VoiceRecorderSessionActivity` | `exported=false`，`excludeFromRecents=true` | L329-337 |
| `…hld.voicerecorder.VoiceRecorderOrbView` | 录音动效视角（类） | `dex-all-classes.txt` |
| `…hld.aichat.activity.AiChatActivity` | AI 对话页 | L314-319 |
| `…hld.ui.voice.HldVoicePunctuationSettingActivity` | 语音标点设置页 | L396-399 |
| `…hld.voice.ScenePermissionTipsActivity` | 录音权限引导（`taskAffinity=com.tencent.wetype.permission`） | L413-418 |

补充证据（字符串）：
- 前台通知渠道：`com.tencent.wetype.notification.voice_recorder`、`…_ongoing`、`…_ongoing_v2`、`…_recap`、`…_recap_result`、`…_recap_result_v2`。
- 广播动作：`ACTION_VOICE_RECORDER_ELAPSED`、`ACTION_VOICE_RECORDER_MIC_PAUSED`、`ACTION_VOICE_RECORDER_REFRESH_LIVE`、`ACTION_VOICE_RECORDER_STOP`、`ACTION_VOICE_RECORDER_STOP_SERVICE`、`ACTION_VR_LOCK_SCREEN_DISMISSED`。
- 深链：`wetype://voiceRecorder`。

**判读**：录音笔被实现为「Activity（UI）+ `:hld` 独立进程的前台服务（采集）+ 前台服务（会话管理）」的结构，`foregroundServiceType=MICROPHONE` 说明它明确按「后台/锁屏持续录音」设计；这不改变数据仍需上传云端的事实（§4、§5）。

---

## 3. 录音采集链路

### 3.1 采集实现：AudioRecord + PCM 分帧（证据为未混淆的日志字符串）
`evidence/dex-recorder-evidence.txt` §「audio format / capture」：

```
AudioRecordWrapper.java
Construct AudioRecord, minBufSize:%d, sampleRate:%d, sampleCntPreFrame:%d,
          sizePreFrame:%d, timesOfMinBuffer:%d, readMode:%b
new AudioRecord start / new AudioRecord failed / new AudioRecord end
mAudioRecord getState is not STATE_UNINITIALIZED 1|2
mAudioRecord is null, so stop record.
RecordThread started. frameSize:%d
MMPcmRecorder sampleRate:%d channelCnt:%d durationPreFrame:%d newBufPreFrame:%b Biz:%d
fallback audio source after AudioRecord exception: %s -> %s
registerAudioRecordingCallback
pcmFrameToFileOffsetMap        ← PCM 帧 → 文件偏移 映射
.pcm / test.pcm / pcmFrameIndex / pcmFrameCounter / pcmBufferInShort
PCM_START_FAILED / PCM_RECORD_FAILED / PCM_MICROPHONE_BUSY / PCM_REC_INPUT_SILENT_ERROR
```
- 采集器为 **`AudioRecordWrapper` / `MMPcmRecorder`（AudioRecord 封装，PCM 分帧 + 帧索引）**，而非 MediaRecorder 直接录制文件；`pcmFrameToFileOffsetMap` 说明本地同时落 PCM 文件并维护帧-偏移索引（便于后续重传/定位）。
- 包内另有 `MediaCodec`/`MediaCodecList`/`AudioRecordingMonitor` 等引用，但录音笔主链路证据指向 AudioRecord+PCM。

### 3.2 编码：Opus（另有 SILK 能力）
- `com.tencent.voiceopus.VoiceOpus` → `System.loadLibrary("voiceopus")`；`libvoiceopus.so`（1,819,568B）导出 `Java_com_tencent_voiceopus_VoiceOpus_nativeEncInit` / `…_nativeEncode`，并含完整 `opus_encoder_create/opus_encode/opus_repacketizer_*`。
- `libwechatvoicesilk.so`（1,484,584B）为 WeChat SILK 编解码（`SKP_Silk_*` 全量符号）——**SILK 属微信语音消息栈，是否用于录音笔上传未证实**（见 §9）。
- 协议字段 `WtVoiceRecognize.ImeVoiceRecognizeRequest.FILE_ENCODE_TYPE`（uint32）说明**编码类型由服务端协议协商**；具体数值含义未证实。

### 3.3 端侧语音前端：NN VAD + FBANK/PLP 特征（这是 APK 内唯一的"本地语音计算"）
`libNNVadEmbedJNI.so`（277,496B，**未剥离符号**）：
```
WCONAN_BUILD_NAME: nnvadembed
Java_com_tencent_wxvoice_NNVadNative_Init / _SetParam / _Reset / _Release
Java_com_tencent_wxvoice_NNVadNative_OnlineProcess / _OnlineProcessShort / _OfflineProcess
Java_com_tencent_wxvoice_NNVadNative_GetOnlineBlockDataSize
[FBank_16k_E_D2_C_120_Offline]  voice_frame_size = 400
[FBank_16k_E_C_40_Offline]      [FBank_8k_E_C_40_Offline]  voice_frame_size = 200
[PLP_16k_E_P_D3_C_56_Offline]   [PLP_8k_E_P_D3_C_H_42_Offline]
wx_asr_feature_server_plp::%s failed, cms_path not configured
wx_asr_feature_server_diff_cms:%s read configure failed
wx_asr_feature_broker error, dyn extractor init failed
libvad: min_nspk_ms default 50ms / max_spk_ms 60000ms(1min) / sil_timeout 300ms / max_sil_time 2000ms
[INFO ] fixpoint float dnn model    [INFO ] load model
```
**判读**：APK 内确有 `wx_asr_*` 端侧**声学特征前端**（16k/8k 的 FBANK 40 维、PLP 56/42 维）、**CMS 归一化**（`cms_path`）与 **NN VAD 模型加载**能力，用于本地切分语音段落（VAD）与特征提取。它**不是**能独立产出文字的 ASR 引擎。

---

## 4. 转写链路：云端流式（协议级证据）

### 4.1 协议 protobuf（`com.tencent.wetype.pb`，jadx 反编译产物）

`WtVoiceRecognize.ImeVoiceRecognizeRequest` 字段（`evidence/jadx-src/sources/com/tencent/wetype/pb/WtVoiceRecognize.java` L76-99）：
```
BASEREQUEST=1, VOICE_ID=2, SCENE=3, VOICE_DATA=4, FILE_ENCODE_TYPE=5,
IS_END=6, SEQ=7, LAST_BUFFER=8, CH_SIMP2TRAD=9, WORDS=10,
CURRENT_VOICE_TOTAL_BYTES=11, LAST_SENDS=12, PRE_TEXT=13,
ALLOW_AGGRESSIVE_POLISH=14, SOURCE_TYPE=15, APP_NAME=16, APP_SCENE=17,
POST_TEXT=18, CAN_SERVER_PUSH=19, INCR_MODE=20,
RESULT_STABLE_LEN=21, PUNCTUATION_POLICY=22
```
`ImeVoiceRecognizeResponse` 字段（同文件 L1789-1811）：
```
BASERESPONSE=1, VOICE_ID=2, SEQ=3, RESULT_TEXT=4, END_FLAG=5, INTERVAL=6,
MAX_PACKET_SIZE=7, LAST_BUFFER=8, USED_WORDS=9, RECORDING_FRAME=12,
POLISHED_RESULT_TEXT=13, END_REQ_SEQ=14, AGGRESSIVE_POLISHED_RESULT_TEXT=15,
POLL_STATUS=16, ASR_PROGRESS=17, BASIC_POLISH_PROGRESS=18,
AGGRESSIVE_POLISH_PROGRESS=19, SERVER_SEND_TIME_MS=20, RESULT_STABLE_LEN=23
```
**结论（流式而非"录完再传"）**：
- 请求侧有 `VOICE_DATA`（音频块）+ `SEQ` + `IS_END` + `INCR_MODE` + `CURRENT_VOICE_TOTAL_BYTES` + `CAN_SERVER_PUSH`；
- 响应侧有 `RESULT_TEXT` + `SEQ` + `INTERVAL` + `MAX_PACKET_SIZE` + `POLL_STATUS` + `ASR_PROGRESS`（以及 polish 进度）。
- 这是典型的**分块上行、增量结果下行**的流式 ASR 协议；`MAX_PACKET_SIZE`/`INTERVAL` 由服务端下发，客户端按服务端节奏发包。

### 4.2 客户端流水线（埋点枚举，`evidence/dex-pipeline-keys.txt`）
```
stage:  pcm → encode → vad → online_asr | offline_asr → merge → host_write → callback
link_mode:          online | offline | dual_link | unknown
reason:             pcm_* / encode_init_failed / vad_process_failed / vad_unavailable /
                    online_asr_empty|failed / offline_asr_empty|failed|init_failed|unavailable /
                    request_failed / response_parse_failed / merge_empty / host_write_failed …
termination_actor:  client | host_app | server | system | user
termination_reason: result_timeout / pipeline_error / screen_lock / user_cancel / …
```
双链路（在线+离线并行）确实存在，日志字符串：
```
initDevice: dual-link mode enabled, creating offline scene
[双链路] 在线落后离线超过超时阈值，停止在线链路
[双链路] 离线休眠: 在线帧= / 离线唤醒: 在线帧= / 离线回调: 帧=
→ 在线+离线增量上屏. gen=
, 但 offlineDelta 是 onlineText 后缀, 跳过拼接
[merge] 离线更长且在线文本是离线前缀, delta从在线文本后截取
```
相关 AB/配置键：`voice_dual_link_enable`、`voice_dual_link_lag_timeout_frames`、`voice_dual_link_wake_*`、`voice_disable_stream_output`、`voice_enable_secondary_on_single_network`。

### 4.3 传输层：WebSocket + protobuf（原生）
`libime_net.so`（994,016B）关键字符串（`evidence/native-net-strings.txt`）：
```
wetype.weixin.qq.com          ← 生产 API 域名
wetype995.weixin.qq.com       ← 备用/灰度域名
/data/landun/workspace/wxime_business/3rd/ime-net/net/utils/wcwss_api.cpp
wetap::net::WcwssAPI::ConnectHost / SendMessage / CloseConnection /
    SwitchServerHost / ConnectionGroup / GETWsHttpData / StartHttpRequest
websocket::WebSocketPbRequest / websocket::WebSocketPbResponse
websocket::HttpRequest / websocket::HttpResponse
Sec-WebSocket-Protocol
[%s][%d][%s]: init wss api done.
[%s][%d][%s]: switch_to_debug_server:%d, wss_host:%s
[%s][%d][%s]: WcwssAPI Init Finished connected_: %d opened_: %d sign_key: %s****%s
```
配套 native 库：
- `libwcwss.so`（4,422,768B）：websocketpp 0.8.1 + asio + TLS，导出 `wcwss_connect_socket` / `wcwss_send_socket_message`，含 `wss://`；源码路径 `/Users/haodongxu/Dev/wcwebsocket/wcwss/wcwss_tls_handler.cpp`。
- `libandromeda.so`（6,415,080B）：Chromium net 栈（http2 / hpack / spdy），供 HTTP/2 通道。
- `libflurry_jni.so`（10,510,760B）：gRPC 实现，但 Java 侧 `com.tencent.wxkb.flurry.*` 用于**跨设备文件传输（WXP2P/LAN/WFD）**，**与语音转写无关**，不应误判为 ASR 通道。

**结论**：`WtVoiceRecognize` 这类 protobuf 请求由 `WcwssAPI`（WebSocket，protobuf over WS）发出，域名 `wetype.weixin.qq.com`；具体 URL 路径、`sign_key` 生成与鉴权在 native 层，**未证实**到完整 URL。

---

## 5. 「AI 纪要」：服务端生成、可分享 HTML

`WtVoiceRecap`（`evidence/jadx-src/sources/com/tencent/wetype/pb/WtVoiceRecap.java`）：
- 增量转写条目：`VOICE_ID=1, SESSION_ID=1, SEQ=1, IS_END=3, RESULT_TEXT=2`
- 会话快照：`STOP_SESSION`、`OFFLINE_STOP_SESSION_TEXT`、`CLIENT_STATE_SNAPSHOT`、`RESULT_FORMAT`、`CURRENT_VERSION`
- 纪要结果（`QueryRecapResp`）：`RECAP_RESULT=1`、`RECAP_RESULT_FORMAT=2`、`IS_FINAL=5`、`SESSION_STATUS=7`、`CAN_SHARE=8`、`SHARE_TOKEN=9`、`COVER_URL=10`、`CAN_EDIT=11`、`TOO_SHORT=12`、`SPAM_BLOCKED=15`、`ASR_INFO=3`
- 客户端状态快照：`HTML_VERSION=9`、`IF_HTML_EXPOSRE=12`、`SUMMARY_STAGE=10`、`SUMMARY_STATUS=11`、`DEPTH=8`、`CONTINUE_RECORDING_TIMES=3`
- 会话列表：`ListRecapSessionReq/Resp`（`TOTAL_COUNT/ITEMS/HAS_MORE`）、`DeleteRecapSessionReq`

用户可见文案（资源字符串，`evidence/aapt2-resources.txt`）：
```
"AI 录音笔实时转写中..."
"AI 录音笔正在总结全文"
"试试 AI 录音笔，生成可分享的内容"
"微信输入法智能纪要" / "录音纪要" / "智能转写"
"未登录无法生成纪要"          ← 纪要必须登录（云端账号）
"录音继续，纪要暂不可用"
"无录音转写内容"
```
**判读**：纪要 = 服务端对转写文本做结构化总结，产出 **HTML**（`HTML_VERSION`）+ **封面图**（`COVER_URL`）+ **分享 token**（`SHARE_TOKEN`/`CAN_SHARE`），并带 `SUMMARY_STAGE/STATUS` 渐进状态、`TOO_SHORT`/`SPAM_BLOCKED` 服务端校验。整条链路依赖服务端与登录态，客户端只是展示与上传。

相关 AI 能力也是云端的：`feature/a.java` L638 默认文案为 `"基于 DeepSeek-R1 / Hunyuan-T1 的 AI 助手"`（说明 AI 能力走云端大模型）。

---

## 6. 端侧能力边界：APK 里到底有什么、没有什么

### 6.1 内置模型清单（`assets/`，`evidence/model-probe.txt`）
- `assets/config/beta/` 共 40 个模型/词典文件，合计 **115.6MB**，`index.json` 中每条均为 `"in_ime_data": true`（输入法数据）。最大者：
  - `hwd_hand_write.bin` 31.5MB（手写识别）
  - `bwcn.bin` 28.0MB（中文 Bigram 词库）
  - `lmcn.bin` 14.8MB（中文语言模型）
  - `ap.bin` 9.2MB（头部字符串 `NIme trie header`，拼音 Trie）
- **唯一的 TFLite 模型**：`assets/config/beta/wltm.bin`（**2,696,016B**，magic `TFL3`，TFLite 2.11.0 / min_runtime 2.6.0）：
  ```
  serving_default    char_seq    context    lm_logits
  ```
  → 输入 `char_seq` + `context`，输出 `lm_logits`：**输入法语言模型（上屏打分/预测）**，不是语音声学模型。
- 全包扫描 `.tflite/.onnx/.gguf/.ncnn/.mnn/.safetensors` 等扩展名与 magic：**仅 1 个 TFL3（上述 wltm.bin），无 ONNX/GGUF/HDF5**。
- 顶层 `res/raw/`（APK 内为 `r/s/`）两个可疑小模型（`aapt2 dump resources` 确认资源名）：
  - `raw/model_251222_epoch_2_1317396_0_pt`（777,872B；int32 头 `1,6,0,1000,128` + float32 权重；命名含训练日期 251222/epoch_2/`_pt`）→ **疑似 NN VAD / embedding 小模型，用途未证实**
  - `raw/cms_40dim_chi`（324B；`uint32=40` + 40 个 float `8.07…14.66`）→ 与 `libNNVadEmbedJNI.so` 的 `cms_path` 及 `[FBank_..._C_40_Offline]` 呼应，**推定为 40 维中文 CMS 特征归一化参数**

### 6.2 推理框架
- `libtensorflowlite_c.so`（2,444,312B）由 `com.tencent.wxhld.WxhldApi` 加载（`System.loadLibrary("tensorflowlite_c")`）。
- `libwxhld.so`（36,414,608B，**输入法主的推理引擎**）含 **XNet**（`xnet::dnn::DnnModel/DnnInferenceModel/DnnCompilation`）+ TFLite C API + **decoder-only NN 语言模型**（`GPT2_WITH_PY_XNET`、`DecoderOnlyGPUNNModel`、`PrefillContext`）+ 拼音 E2E（`E2E Ch_En_Mix enc model`）。**全部服务于键盘输入预测，不是语音识别。**
- 另 `libwxhld_jni.so` 含配置键 `enable_asr_text_polish`（ASR 文本润色开关，属云端结果后处理开关）。

### 6.3 结论：**没有可离线完成会议转写的 ASR 模型**
判定依据（三条独立证据）：
1. 包内 40 个 `.bin` 全部标记 `in_ime_data: true`，属输入法词典/语言模型（§6.1）；
2. 唯一 TFLite 模型输入是 `char_seq`/`context`、输出 `lm_logits`，是语言模型（§6.1）；
3. 真正能产出文字的离线解码器/模型**不在 APK 内**，而是运行时下载（§6.4）。
> 注：`assets/config/beta/stt.bin`（1,215,033B）名字易误读为 speech-to-text，但它在 `index.json` 中为 `uniqueID=stt, type=65572, in_ime_data=true`，属输入法数据项，**非语音识别模型**（其作用未证实）。

### 6.4 「离线语音」真实形态：运行时下载的资源包（关键 nuance）
类与方法（jadx 反编译，`evidence/jadx-src/sources/com/tencent/wetype/plugin/hld/...`）：
- `hld.voice.offline.OfflineRequestCenter`、`OfflineVoiceSceneTrans`、`voice.offline.a…h`
- `hld.rescenter.offlineVoice.WxImeOfflineVoiceUtil`、`rescenter.offlineVoice.b`

**动态加载下载的 native 引擎**（`voice/offline/d.java`）：
```java
// L229-269  loadOfflineSo()
String strI = i(dVar, false, 1, null);          // 取自 rescenter 下载记录
if (!loadDecoderSoList.contains(strI)) { System.load(strI); loadDecoderSoList.add(strI); }
// L278-319  loadOfflineTextProcessSo()
String strM = m(dVar, false, 1, null);
if (!loadTextProcessSoList.contains(strM)) { System.load(strM); loadTextProcessSoList.add(strM); }
```
路径来源：`com.tencent.wetype.plugin.hld.rescenter.offlineVoice.b.f37968a.x(fromLocal)` → `ImeLocalCloudDictOuterClass.ImeLocalCloudDict.getPath()`（即资源中心下发的"本地云端词典"条目路径）。

资源与版本管理键（`evidence/dex-asr-keywords.txt`）：
```
offline_voice_data.apk / offline_voice_data_signed.apk / offline_voice_data_signed_1.apk
offlineDir.path / offlineDir1.path … offlineDir4.path
[current_using_offline_voice_res] / [newest_offline_voice_res（from kv）] / #runtime.offline_voice_res=
offlineVoiceDecoderSoVersion_ / offlineVoiceDecoderModelVersion_
offlineVoiceTextProcessSoVersion_ / offlineVoiceTextProcessModelVersion_ / offlineVoiceVersion_
ime_offline_voice_auto_download_enabled / offlineVoiceAutoDownloadEnabled
can_apply_offline_voice / force_use_offline_voice / using_offline_asr
feature_enable_standalone_offline_voice / silent_offline_voice_sdk
"开始触发离线语音更新下载" / "离线语音下载成功" / "离线语音下载失败"
"离线语音资源有更新，标记需要重启进程" / "离线语音资源更新，免重启直接可用"
"模拟离线ASR速度的目标RTF，越大越慢，0或空=关闭，例如 0.4"
```
用户可见文案（资源字符串）：
```
"启用单机模式需额外下载词库和离线语音模型到本地"
"下载离线语音模型"
"启用单机模式，需下载本地词库。开启后，输入法将处于离线状态，不支持语音转文字、跨设备等联网功能。"
"开启后，输入法将处于离线状态，不支持跨设备等联网功能。"
```
**量化上限（代码默认值，`hld/feature/a.java`）**：
```java
// L617-619
public static final int f2() { return j.f34391a.o("feature_voice_recorder_max_duration_sec", 10800); } // 3 小时
// L633-635
public static final int g2() { return j.f34391a.o("voice_recorder_offline_max_sec", 120); }              // 离线仅 120 秒
```
**判读**：微信输入法确实在演进"离线 ASR"，但（a）能力以**下载资源包**形式获得，首次使用需联网；（b）录音笔离线转写默认**仅 120 秒**，而云端录音上限 10800 秒；（c）"单机模式"官方文案本身承认需额外下载词库/离线语音模型，且部分文案明确"不支持语音转文字"。因此**不能把"上了离线模式"等同于"离线可完成长会议转写"**。

---

## 7. 与「本地化 / 离线 / 敏感场合适用」的差距（可直接引用的论证素材）

| # | 差距 | 硬证据 |
|---|---|---|
| 1 | 实时转写是**流式上传云端**，音频必然离开设备 | `WtVoiceRecognize.ImeVoiceRecognizeRequest`: `VOICE_DATA`+`SEQ`+`IS_END`+`INCR_MODE`；传输层 `WcwssAPI`（WebSocket）+ 域名 `wetype.weixin.qq.com` |
| 2 | 纪要由**服务端生成 HTML**，不是本地生成 | `WtVoiceRecap.QueryRecapResp`: `RECAP_RESULT`+`RECAP_RESULT_FORMAT`+`HTML_VERSION`+`SHARE_TOKEN`+`COVER_URL`+`SUMMARY_STAGE/STATUS` |
| 3 | 纪要**必须登录**（账号绑定 + 云端会话列表） | 文案「未登录无法生成纪要」；`ListRecapSession/DeleteRecapSession`、`SESSION_ID`/`VOICE_ID` |
| 4 | APK **不含 ASR 声学模型**，离线能力靠下载 | 40 个 `assets` 模型全为 `in_ime_data`；唯一 TFLite 为 `lm_logits` 语言模型；离线解码器 `System.load(下载路径)` |
| 5 | 离线转写**有硬性时长上限**（默认 120s vs 云端 10800s） | `feature/a.java` L617-619 / L633-635 |
| 6 | 端侧只有**VAD + 特征前端**，无本地解码 | `libNNVadEmbedJNI.so`：`NNVadNative.OnlineProcess/OfflineProcess`、`[FBank_16k…C_40_Offline]`、`cms_path` |
| 7 | 存在**运行时下发/热修复**，静态可审计性受限 | Tinker/RFix 组件（`TinkerPatchService` 等）+ 资源目录重命名 `r/` + 类名混淆 |
| 8 | 联网是**产品前提**而非可选优化 | 前台服务+锁屏录音设计 + `voice_transmission_termination_reason_screen_lock` 等；`result_timeout` 作为终止原因 |

> 可总结为一句话：**它把"录音 + 实时转写 + AI 纪要"做进了输入法，但把"理解"这一步整体放在了云端；离线部分只做到"VAD + 短时（2 分钟）兜底"。**

---

## 8. 与 CB08 录音卡安卓端 + EchoTrail 的架构对照（供报告差异化论证）

> CB08/EchoTrail 侧参数来自本项目任务背景（本地化转写目标），非本次逆向结论；微信输入法侧结论均见上文证据。

| 维度 | 微信输入法 4.0.1 | CB08 录音卡安卓端 + EchoTrail（目标架构） |
|---|---|---|
| 音频采集 | AudioRecord（`AudioRecordWrapper`/`MMPcmRecorder`）PCM 分帧 | 录音卡硬件采集，端侧接收/落盘 |
| 编码 | Opus（`libvoiceopus`），编码类型由协议 `FILE_ENCODE_TYPE` 协商 | 端侧自选，可全程本地 |
| 转写引擎 | **云端**（WebSocket+protobuf 流式），端侧仅 VAD/特征前端 | **本地 ASR 引擎**（离线可跑） |
| 模型位置 | APK 无 ASR 模型；离线包**运行时下载**（120s 上限） | 模型随端侧分发，首启即可离线 |
| 网络依赖 | 强（登录 + 上传 + 服务端总结） | 无（可完全断网） |
| 纪要生成 | 服务端 HTML + 分享 token | 端侧/本地生成结构化纪要 |
| 数据边界 | 音频与文本离开设备 | 音频与文本不出设备 |
| 审计性 | Tinker 热修复 + 混淆，行为可变 | 端侧可控、可审计 |

---

## 9. 未证实 / 覆盖不足（必须随报告披露）

1. **ASR WebSocket 的完整 URL 路径与鉴权参数未证实**：`libime_net.so` 只暴露域名 `wetype.weixin.qq.com` / `wetype995.weixin.qq.com` 与 `wcwss_api.cpp` 中的 `ws_host`/`sign_key` 逻辑；完整 URL、签名算法在 native 层，本次未做 native 反编译与控制流还原。**未做运行时抓包**（本次不使用设备）。
2. **上传编码类型数值未证实**：`FILE_ENCODE_TYPE` 为 uint32，具体枚举值（是否 Opus 16k/单声道等）未在本 APK 的 Java 层找到枚举映射；SILK 是否参与录音笔上传亦未证实。
3. **`res/raw/model_251222_epoch_2_1317396_0_pt.bin` 的具体用途未证实**：推断为 NN VAD/embedding 小模型（与 `libNNVadEmbedJNI.so` 的 DNN 模型加载路径、`cms_40dim_chi` 特征配置同批），但没有名称或符号直接绑定。
4. **离线 ASR 资源包的实际可用性/体积/质量未证实**：包内只有下载与加载逻辑，没有离线包本体；其覆盖语种、模型大小、是否对普通用户默认可用（受 `can_apply_offline_voice`/灰度控制）均未证实。
5. **`https://appassets.androidplatform.net/voice-recorder/` 对应的本地 WebView 资源未在 APK 的 `assets/` 中找到**（`assets/voice-recorder/` 不存在），推测录音笔部分 UI 走 WebView/RN 且资源可能随包外下发，**未证实**其内容来源（另存在 `voice_recorder/live` 路径字符串）。
6. **jadx 反编译不完整**：149 个类反编译失败，部分混淆方法输出 `UnsupportedOperationException("Method not decompiled")`；`voicerecorder` 包约 200 个类名被混淆为 `A/B/C…/M$A…`，个别调用链只能到"引用了某字符串/某协议字段"的粒度。
7. **运行时行为未观测**：无设备侧执行、无网络抓包、无内存/进程证据；所有"上传/流式/云端"结论均来自**静态协议定义 + 传输层符号 + 用户可见文案**，属强证据但非运行时观测。
8. **Tinker 热修复导致的版本漂移**：静态结论对应 SHA-256 `df62be88…`、4.0.1（59201）；线上热修复后行为可能变化。

---

## 10. 证据索引（可复核）

| 证据文件 | 内容 | 生成方式 |
|---|---|---|
| `APK_PATH.txt` | APK 绝对路径 | 手工写入 |
| `apk/wechat-ime-4.0.1.apk` | 被分析 APK 副本（230,561,398B，SHA-256 同上） | 复制 |
| `evidence/aapt2-badging.txt` | 版本/SDK/权限/ABI | `aapt2 dump badging` |
| `evidence/aapt2-manifest.xmltree.txt` | 完整清单（组件、exported、foregroundServiceType） | `aapt2 dump xmltree --file AndroidManifest.xml` |
| `evidence/aapt2-resources.txt` | 资源表（`raw/cms_40dim_chi`=0x7f100007、`raw/model_251222_…_pt`=0x7f10001c 等） | `aapt2 dump resources` |
| `evidence/apk-entry-list.json` | 3,684 条目清单与大小 | `tools/apk_list.py`（zipfile） |
| `evidence/asset-probe.txt` | assets 分组、模型扩展名扫描、`r/` 树、头部 magic、TFL3 全量扫描 | `tools/asset_probe.py` |
| `evidence/model-probe.txt` | `index.json` 全文、`wltm.bin` 张量名、两个 res/raw 小模型头部/浮点 | `tools/model_probe.py` |
| `evidence/dex-all-strings.txt` / `dex-all-classes.txt` | 4 个 DEX 全部字符串（去重 183,459）与类描述符（30,462） | `tools/dex_mine.py`（自写 DEX 解析） |
| `evidence/dex-asr-keywords.txt` | 离线/端侧/录音笔/纪要/ASR/RTF 等分组关键词证据 | `tools/asr_keywords.py` |
| `evidence/dex-pipeline-keys.txt` | `voice_transmission_*` 流水线/链路模式/终止原因枚举 | `tools/xkeys.py` |
| `evidence/dex-recorder-evidence.txt` | 录音采集/编码/上传/存储/`vr_*`/深链/含 voice 的 APK 条目 | `tools/recorder_evidence.py` |
| `evidence/dex-sections.txt` / `dex-endpoints.txt` | URL/域名/host、voice 相关类、关键字 | `tools/mine_report.py`、`tools/endpoints.py` |
| `evidence/native-net-strings.txt` | `libime_net.so`/`libandromeda.so`/`libwxhld_jni.so` 的域名与 `WcwssAPI` 符号 | `tools/netprobe.py` |
| `evidence/jadx-src/` | jadx 1.5.6 反编译结果（`--show-bad-code`，8,787 类） | jadx |
| `evidence/jadx-log.txt` | jadx 运行日志（149 类失败） | jadx 输出 |
| `evidence/sj-detail.html` / `sj-next-data.json` | 应用宝详情页与其内嵌 JSON（4.0.1 / 230,561,398B / md5） | `tools/dl.py` |
| `evidence/mi-details.html` | 小米应用商店详情页（含 MiVerify 下载校验线索） | `tools/dl.py` |
| REA evidence id | `ev_3223cb1bd24e1a368c03a2ba947e34ec03dea7838d4e24cd7c867124ecf12a16`（`inspect_apk_signature`） | REA |

分析脚本：`tools/apk_list.py`、`asset_probe.py`、`model_probe.py`、`dex_mine.py`、`asr_keywords.py`、`xkeys.py`、`recorder_evidence.py`、`endpoints.py`、`mine_report.py`、`libprobe.py`、`hldprobe.py`、`netprobe.py`、`dl.py`、`probe.py`、`findlive.py`。

### 复现命令（PowerShell，工作目录 `D:\project\dsh\research\rea`）
```powershell
$APK = 'D:\Downloads\Ghost Downloader\Programs\wxkb_1422_32.apk'
$AAPT = 'C:\Users\calc48\AppData\Local\Android\Sdk\build-tools\36.0.0\aapt2.exe'
& $AAPT dump badging $APK
& $AAPT dump xmltree --file AndroidManifest.xml $APK
& $AAPT dump resources $APK | Select-String 'cms_40dim_chi|model_251222'
python tools\apk_list.py; python tools\asset_probe.py; python tools\model_probe.py
python tools\dex_mine.py; python tools\asr_keywords.py; python tools\recorder_evidence.py
python tools\netprobe.py
# jadx（需把配置目录指向可写路径）
$env:JADX_CONFIG_DIR='D:\project\dsh\research\rea\.jadx-config'
$env:JADX_CACHE_DIR='D:\project\dsh\research\rea\.jadx-cache'
& 'D:\Programs\jadx-1.5.6\bin\jadx.bat' -d evidence\jadx-src -r --show-bad-code -j 8 $APK
```

---

## 11. 一句话给产品/报告的引用版本

> 微信输入法 4.0.1 的「AI 录音笔」在架构上是**云端转写 + 云端纪要**：APK 内只有 VAD 与声学特征前端（`libNNVadEmbedJNI.so`、`res/raw/cms_40dim_chi`），没有可离线产字的 ASR 模型；音频经 WebSocket+protobuf（`wetype.weixin.qq.com`）分块流式上传，服务端回推带 `SEQ` 的增量文本，并生成带分享链接的 HTML 纪要；其"离线语音"是**运行时下载**的资源包，录音笔离线转写默认仅 **120 秒**，与最长 10800 秒的云端录音形成鲜明对比——这正是"必须联网、敏感场合不可用"的架构级证据。
