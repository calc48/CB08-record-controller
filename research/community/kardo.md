# kardo（sudomarcma/kardo）

![社区封面](img/05-kardo.png)

- 仓库：<https://github.com/sudomarcma/kardo>
- 作者：sudomarcma
- 数据：Swift/SwiftUI（GitHub 语言标注 C++，因内联了 WebRTC VAD 的 C 源码与 onnxruntime 头文件）；158 个文件（含大量 xcframework 二进制）；3 star / 3 fork；**无 LICENSE 文件**；最近推送 2026-09-03
- 定位：*原生 iOS/macOS 客户端，全部端上处理、零云依赖*

## 1. 定位与目标用户

README 首句：「QS668/CB08 蓝牙录音笔的原生 App（SwiftUI，iOS 26 Liquid Glass 风格）。**全部端上处理，无云依赖**：本地 ASR + 说话人分离 + 跨录音声纹档案；AI 纪要走用户自配的 OpenAI 兼容接口」（`README.md:3-4`）。

**目标用户**：iPhone/Mac 用户、且在意录音内容不出设备的场景（访谈、法务、医疗、内部会议）。它把"隐私"做成了产品级卖点——唯一外发的是用户主动点"生成纪要"时发给自配端点的文本（`README.md:105`）。

**对 CB08 的重要性**：README 明确写"QS668/CB08"，是 8 个项目里**唯一一个在产品定位上直接对标 CB08 的移动端 App**，且实现了 CB08 尚缺的能力（本地 ASR、说话人、跨录音声纹）。

## 2. 技术栈

| 层 | 技术 | 证据 |
|---|---|---|
| UI | SwiftUI（iOS 26 Liquid Glass 风格）+ macOS target 用 AppKit/SwiftUI 混合 | `README.md:36-40`；`kardo-mac/` |
| 工程 | xcodegen，`project.yml` 为权威；双 target `kardo` / `kardo-mac` | `README.md:34-39` |
| BLE | CoreBluetooth（`kardo/BLE/KardoBluetooth.swift`、`KardoRecorder.swift`、`KardoBleTransport.swift`） | 文件树 |
| VAD | **WebRTC VAD C 源码随工程编译**（`webrtc-vad/`），`@_silgen_name` 桥接 | `kardo/ASR/KardoSpeechEngine.swift:694-700` |
| ASR | sherpa-onnx + **SenseVoice Small int8**（239 MB） | `README.md:16`；`KardoSpeechEngine.swift:43-74` |
| 说话人 | **campplus 声纹**（192 维）+ 余弦匹配 | `KardoSpeechEngine.swift:66-67`；`Services/KardoSpeakers.swift` |
| 播放 | AVAudioEngine + `AVAudioUnitTimePitch` 变速 + MPRemoteCommandCenter | `README.md:25`；`Services/KardoAudioPlayer.swift`、`KardoNowPlaying.swift` |
| LLM | OpenAI 兼容 `/chat/completions`；默认 `http://127.0.0.1:11434/v1` + `qwen2.5:3b`（即默认本地 Ollama） | `Services/KardoLlm.swift:50-51` |
| 测试 | `swiftc` 直编的 `Tests/coreTests.swift`（CRC 向量、真机抓包 golden 帧、Ogg 包装、分段合并、WAV 转换） | `README.md:82-90` |

## 3. 功能清单

1. **连接管理**：扫描、电量、容量（LE/BE 判别）、固件、时间同步（`README.md:23`）。
2. **文件**：`2-12` 分段探测真实文件名；下载（官方报文 + 候选名回退）；设备端/本地删除（均二次确认）（`:24`）。
3. **播放**：变速 0.5x–4x、锁屏/控制中心控制、后台续播、来电自动暂停（`:25`）。
4. **转写**：进度增量落库（中途失败保留已完成部分）、点段跳播、播放高亮自动滚动、说话人徽章 30 色（`:26`）。
5. **说话人**：点徽章单人命名、**跨录音自动识别**（`:27`）。
6. **AI 纪要**：OpenAI 兼容接口，输出 title/summary/key_points/todos/decisions/mindmap（`:28`）。
7. **本地导入**：WAV/MP3 等（iOS 暂不支持 Ogg/Opus 导入，会 toast）（`:29`）。
8. **主题跟随系统深浅色**。

## 4. 实现方法

### 4.1 BLE 协议层

`kardo/Core/KardoProtocol.swift`（12.5 KB）实现与 open-protocol 文档一致的协议，并记录了**两处真机与文档的差异**：

- 帧 `[0x5A][SEQ][CRC-LE][LEN-LE][DATA]`，CRC-16/XMODEM（LEN+DATA），向量 `"123456789"→0x31C3`（`README.md:94`）。
- `AE21` 写用 **WRITE_WITHOUT_RESPONSE**，写前检查 `canSendWriteWithoutResponse`（`:95`）。
- `2-2` 导入请求必须 **36B 整帧一次写入**（`:96`）。
- `2-12` 分段探测（0–4096）拿真实文件名（`:98`）。
- **`2-8` 删除参数与官方文档不同**：真机抓包确认固件要求 `4B 零偏移 + 24B 完整文件名`（`:99`）。→ 这是社区里唯一记录该差异的仓库。
- 设备文件为**裸 Opus（40B/包、20ms/包、16kHz）**，包装 Ogg/Opus 后解码转 16k PCM WAV（`:100`）。

### 4.2 传输

CoreBluetooth 直接实现，未用第三方库。注意 `KardoBleTransport.swift` 仅 912 字节——传输层很薄，设备逻辑集中在 `KardoRecorder.swift`（28.8 KB）。

### 4.3 ASR 引擎（本项目最核心的部分，全本地）

`kardo/ASR/KardoSpeechEngine.swift`（27.5 KB）：

```
音频 → WebRTC VAD 流式分段 → SenseVoice Small int8 逐窗解码（中/英/日/韩/粤）
                          ↘ campplus 声纹 → 全局说话人池在线匹配（阈值 0.55）
                                                     ↓
                                    段级结果 → 显示层合并 → 落库
```

- **VAD 参数**（`KardoSpeechEngine.swift:608-658`）：30 ms 帧（480 samples @16k）、**静音 0.3 s 切段、最短语音 1.0 s、最长 20 s 熔断**，`mode: 1`；**O(1) 内存**，长录音不崩。段 >25 s 硬切（SenseVoice 安全输入窗口，`:315`）。
- **模型来源**：ModelScope 镜像直连、断点续传；URL 前缀 `https://modelscope.cn/models`（`:52-67`），三件套 = SenseVoice 模型(int8) + 词表 + `embedding/campplus.onnx`；模型约 275 MB，App 内「设置 → 语音转写」下载（`README.md:78`）。
- **recognizer 全程单实例**（`README.md:16`），避免反复加载。
- **ModelScope Range 踩坑**：对「Range 起点=文件尾」返回 404，故先 HEAD 取总大小（`:124`）。

### 4.4 说话人分离与跨录音声纹档案

- 录音内：campplus 192 维向量 L2 归一化后**在线余弦匹配归簇**，滚动质心 10% 更新（`README.md:17`）；阈值 **0.55** 是实测校准值——注释写明「同人 ≈0.55~0.65、异人 <0.55；0.75 会过度分裂」（`KardoSpeechEngine.swift:295-296`）。
- 跨录音（`Services/KardoSpeakers.swift`）：
  - 用户点徽章命名即建档，**manual 样本最可信**；
  - 每个说话人取**最长 3 个 ≥3 s 的干净段**提质心比对；
  - 命中自动命名并积累样本，auto 上限 5 条/人 + manual 5 条；
  - **短于 3 s 的语音不入库**（"噪声向量防污染"，`:73`）。
- **一个易错点被写进注释**：campplus 原始输出模长 ~14，「不归一化的点积恒超阈值」（`KardoSpeakers.swift:108`）——这是实测踩坑记录。

### 4.5 LLM

`Services/KardoLlm.swift` 的 system prompt（`:15-42`）要求**严格 JSON 输出**：

```json
{ "title": "≤25字", "summary": "2-5句", "key_points": ["3-8条"],
  "todos": [{"task","owner","due"}], "decisions": ["..."],
  "mindmap": "# 主题\n## 内容\n### 要点" }
```

约束写得非常具体：全中文、key_points ≤10 条、todos 要具体、**mindmap 必须合法 Markmap 语法（# 开头，不用 -/*，≤4 级）**、标题摘要不能漏核心结论。

### 4.6 存储与同步

- 本地落库（`Services/KardoLibrary.swift`，15.3 KB），无云同步。
- 声纹档案 = 说话人质心样本集合，存本地。
- 无服务器、无账号——"同步"在 kardo 里是反义词，它就是刻意不做。

## 5. 设计亮点

1. **真正的全本地**：BLE→VAD→ASR→声纹→落库全在设备内，唯一外发是用户主动触发的纪要文本。8 个项目里本地化最彻底的一个。
2. **跨录音声纹档案**：把"说话人"从"这次录音里的 A/B"升级为"跨录音可复用的身份"，且用 **manual 优先 + auto 限量 + ≥3s 净段**三重约束控制污染。这是产品级的细节，其他项目都没有。
3. **阈值来自实测而非拍脑袋**：0.55 的注释直接写了标定依据与过分裂现象。
4. **VAD 用 C 源码内编而非 Swift 重写**：性能与稳定性优先，O(1) 内存换长录音可用性。
5. **输出契约化**：LLM prompt 把 JSON schema、字段长度、Markmap 语法全写死，降低解析失败率。
6. **真机差异文档化**：`2-8` 删除参数与官方文档不一致这点被写进 README，对后来者价值极高。
7. **增量落库**：转写中途失败，已完成部分保留（`README.md:26`）——移动端长任务必备。

## 6. 不足与限制（均有证据）

1. **无 LICENSE 文件**：仓库根目录无 LICENSE/COPYING（仅有 `.gitignore`、`README.md`、`project.yml` 等）。→ 不能直接复用代码。
2. **平台锁定 iOS 26 / macOS**：README 写「SwiftUI，iOS 26 Liquid Glass 风格」、双 target 为 iOS + macOS（`README.md:3,36-39`）。**对 Android/CB08 完全不可移植**，只能移植算法与参数。
3. **iOS 不支持 Ogg/Opus 导入**：README 明说「iOS 暂不支持 Ogg/Opus 导入，会 toast 提示」（`README.md:29`）——而 QS668/CB08 设备侧文件恰恰是裸 Opus，这里存在能力缺口。
4. **模型 275 MB、需 App 内下载**：首次使用有等待与存储成本（`README.md:78`）；模型来自 ModelScope 直连，无镜像降级策略（仅对 Range 问题做了兼容）。
5. **面向个人、无协作**：无账号、无同步、无分享（设计选择，但对企业场景是限制）。
6. **构建门槛**：需 Xcode + xcodegen + 真机签名；仓库内 vendors 了 98 MB 的 onnxruntime 与 43 MB 的 sherpa-onnx 二进制（`vendor-mac/`、`vendor/`），仓库体积 53 MB（GitHub 计），clone 成本高。
7. **star/fork 极低（3/3）**，无 CI、无 issue 沉淀，采用前需自证。

## 7. 对我方两套应用的借鉴点（可落地）

### → CB08 安卓端（本项目借鉴价值最高的一个）

| 借鉴点 | 落到哪个 Tab | 具体做法 |
|---|---|---|
| **端上全本地 ASR 管线** | 转写 Tab（新增「本地转写」引擎选项） | CB08 当前只有"填 OpenAI 兼容地址"一条路（联网）。可照 kardo 的管线在 Android 上落地：WebRTC VAD（有 Java/NDK 版）→ 30 ms 帧、静音 0.3 s 切段、最短 1 s、**20 s 熔断**；再用 sherpa-onnx Android AAR + SenseVoice int8 逐段解码。参数可直接沿用 kardo 的实测值。 |
| **VAD 参数与 25 s 窗口** | 转写 Tab（本地模式） | 20 s 熔断 + 段 >25 s 硬切，是 SenseVoice 的安全输入窗口，可避免长段解码失败/截断。 |
| **campplus 声纹做说话人** | 转写 Tab（结果增加「说话人」标签） | 192 维 L2 归一化 + 余弦 0.55；短于 3 s 不入库。Android 端可用 onnxruntime-android 跑 campplus.onnx（约 28 MB）。 |
| **`2-8` 删除真机参数** | 文件 Tab（删除） | CB08 已知"单个删除被固件拒绝（2-13=01）"（`使用说明.md:83`）。kardo 的记录提示可试 `4B 零偏移 + 24B 完整名` 这一变体，作为 CB08 已排除的 9 种载荷之外的**第 10 种**候选。 |
| **`2-12` 分段探测真实文件名** | 文件 Tab（下载） | 用 `2-12`（0–4096）拿回真实文件名，比"候选名回退"更确定，可减少 code=1 重试。 |
| **增量落库** | 转写 Tab | 长录音转写中途退出/崩溃时保留已完成段，重进续跑。 |
| **LLM 输出契约** | 转写 Tab（若加"生成纪要"） | 直接复用 kardo 的 JSON schema + 字段长度约束 + Markmap 语法要求；Android 端可做 schema 校验失败重试一次。 |

### → EchoTrail

| 借鉴点 | 落到哪个能力 | 具体做法 |
|---|---|---|
| **跨录音声纹档案** | 客户/说话人维度 | EchoTrail 是"客户拜访记忆库"，客户身份本应跨拜访复现。用 kardo 的 manual 优先 + auto 限量 + ≥3 s 净段策略，可把"这个客户的声音"做成跨拜访资产，并在纪要里稳定标注同一客户。 |
| **纪要 JSON schema** | 「AI 纪要 / 观点 / 立场 / 待办」 | `todos[{task,owner,due}]` + `decisions[]` + `key_points[]` 是现成模板；EchoTrail 只需把 `key_points` 拆成「观点/立场」两类。 |
| **增量落库 + 点段跳播** | 证据可追溯交互 | 「点段跳播 + 播放高亮自动滚动」正是"结论可回到原文证据"的交互实现范式，值得照搬到 EchoTrail 的证据面板。 |
| **阈值实测标定方法论** | 说话人/身份匹配 | 不照抄 0.55，但要照抄"用真实样本校准并在代码注释写清依据"的做法。 |

## 8. 证据清单

| 结论 | 证据 |
|---|---|
| 全本地管线图 | `README.md:6-19` |
| VAD 参数 30ms/0.3s/1s/20s | `kardo/ASR/KardoSpeechEngine.swift:608-658` |
| 阈值 0.55 及标定说明 | `KardoSpeechEngine.swift:295-296`；`Services/KardoSpeakers.swift:29,73,108` |
| campplus 192 维/归一化 | `KardoSpeechEngine.swift:66-67,440`；`KardoSpeakers.swift:108` |
| 模型 URL/275 MB | `KardoSpeechEngine.swift:52-74`；`README.md:78` |
| LLM JSON prompt | `Services/KardoLlm.swift:15-42` |
| 2-8 删除参数差异 | `README.md:99` |
| 2-2 36B 单写、2-12 探测 | `README.md:96,98` |
| 无 LICENSE | 仓库根目录文件树无 LICENSE |
| iOS 26 双 target | `README.md:3,36-39`；`kardo-mac/`、`project.yml` |
| 不支持 Ogg 导入 | `README.md:29` |

## 9. 未验证 / 推测

- **未验证**：README 的"3 target 构建命令"未实际执行；`Tests/coreTests.swift` 未运行。
- **推测**：campplus 在 Android 上的精度与 iOS 一致（同一 ONNX 模型应可移植，但未实测）。
- **未验证**：`2-8` 的"4B 零偏移 + 24B 完整名"是否同样适用于 CB08 固件——kardo 是 QS668 抓包结论，CB08 固件版本不同，需自行抓包确认。
