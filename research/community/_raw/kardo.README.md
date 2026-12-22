# kardo — AI 录音卡（QS668 / CB08）原生 Swift 客户端

QS668/CB08 蓝牙录音笔的原生 App（SwiftUI，iOS 26 Liquid Glass 风格）。
**全部端上处理，无云依赖**：本地 ASR + 说话人分离 + 跨录音声纹档案；AI 纪要走用户自配的 OpenAI 兼容接口。

## 转写管线（全本地）

```
音频 → WebRTC VAD 流式分段 → SenseVoice Small int8 逐窗解码（中/英/日/韩/粤）
                          ↘ campplus 声纹 → 全局说话人池在线匹配（阈值 0.55）
                                                     ↓
                                    段级结果 → 显示层合并 → 落库
```

- **VAD**：WebRTC VAD C 源码随工程编译（`webrtc-vad/`），30ms 帧流式状态机 —— 静音 0.3s 切段、最短语音 1s、20s 熔断，O(1) 内存，长录音不崩
- **ASR**：sherpa-onnx + SenseVoice Small int8（239MB，ModelScope 直连断点续传），recognizer 全程单实例
- **说话人**：campplus 声纹（192 维，L2 归一化）逐段提取，录音内在线余弦匹配归簇（滚动质心 10% 更新）
- **跨录音声纹档案**（`KardoSpeakers`）：用户点徽章命名即建档（manual 最可信）；每个说话人取最长 3 个 ≥3s 的干净段提质心比对，命中自动命名并积累样本（auto 上限 5 条/人 + manual 5 条）；短于 3s 的语音不入库（噪声向量防污染）
- **显示层合并**：同说话人、间隔 ≤2s、合并后 ≤25s 才合并；单段不拆，时间线单调

## 功能

- 连接录音笔：扫描、电量、容量（LE/BE 判别）、固件、时间同步
- 文件：2-12 分段探测真实文件名、下载（官方报文格式 + 候选名回退）、设备端/本地删除（均二次确认）
- 播放：AVAudioEngine + 变速（0.5x–4x，AVAudioUnitTimePitch）、**锁屏/控制中心播放控制**（MPRemoteCommandCenter：播放/暂停/拖动进度）、后台/锁屏续播、来电自动暂停
- 转写：进度增量落库（中途失败已完成部分保留）、点段跳播、播放高亮自动滚动、说话人徽章 30 色区分
- 说话人：点徽章单人命名、跨录音自动识别
- AI 纪要：OpenAI 兼容 `/chat/completions`（端点/密钥/模型可配置）
- 本地导入：WAV/MP3 等（iOS 暂不支持 Ogg/Opus 导入，会 toast 提示）
- 主题跟随系统深浅色

## 工程

双 target（xcodegen 生成，`project.yml` 为权威）：

| target | bundle id | 说明 |
|---|---|---|
| kardo | com.darknight.kardo | iOS（iPhone 真机） |
| kardo-mac | com.darknight.kardo.mac | macOS（AppKit/SwiftUI 混合） |

```
kardo-native/
├── project.yml               # xcodegen 定义
├── webrtc-vad/               # WebRTC VAD C 源码（双 target 内编）
├── kardo/
│   ├── Core/                 # 协议(CRC-16/XMODEM)、Ogg 包装、段合并
│   ├── BLE/                  # CoreBluetooth 传输 + 设备逻辑
│   ├── ASR/KardoSpeechEngine.swift   # 管线主体：VAD/解码/声纹池/模型下载
│   ├── Services/
│   │   ├── KardoAppState.swift       # 中心状态（连接/下载/转写/纪要）
│   │   ├── KardoSpeakers.swift       # 跨录音声纹档案
│   │   ├── KardoAudioPlayer.swift    # AVAudioEngine 播放（中断处理）
│   │   ├── KardoNowPlaying.swift     # 锁屏/控制中心 Now Playing
│   │   └── ...
│   ├── Views/                # RootView / 列表 / 详情 / 设置
│   └── Assets.xcassets       # App 图标（SVG 生成，深蓝波形）
├── kardo-mac/                # macOS 视图与 target
├── vendor/                   # iOS: SherpaOnnxC + onnxruntime xcframework
└── vendor-mac/               # macOS 静态框架
```

## 构建与运行

```bash
xcodegen generate          # 新增/删除文件后需重新生成

# iOS 真机
xcodebuild -project kardo.xcodeproj -scheme kardo -configuration Debug \
  -destination 'generic/platform=iOS' -derivedDataPath build/Ios build
xcrun devicectl device install app --device <UDID> \
  build/Ios/Build/Products/Debug-iphoneos/kardo.app

# macOS
xcodebuild -project kardo.xcodeproj -scheme kardo-mac -configuration Debug \
  -derivedDataPath build/Mac build
```

模型（约 275MB）在 App 内「设置 → 语音转写」下载，仅需一次。

## 测试

```bash
swiftc -o /tmp/coreTests Tests/coreTests.swift \
  kardo/Core/KardoProtocol.swift kardo/Core/KardoOgg.swift \
  kardo/Core/KardoSegmentMerge.swift kardo/Services/KardoLibrary.swift \
  kardo/Services/KardoAudioConvert.swift -framework AVFoundation && /tmp/coreTests
```

覆盖：CRC 标准向量、真机抓包 golden 帧、流式帧解析、文件列表 BE 解码、
容量 LE/BE 判别、Ogg 包装结构、分段合并、WAV 转换。

## QS668 BLE V1.0 协议要点

- 帧：`[0x5A][SEQ][CRC-LE][LEN-LE][DATA]`，CRC-16/XMODEM（LEN+DATA），标准向量 "123456789"→0x31C3
- 服务 AE20；AE21 写（WRITE_WITHOUT_RESPONSE，写前检查 canSendWriteWithoutResponse）；AE22 控制/文件通知、AE23 按键通知
- 2-2 导入请求必须整帧 36B 一次 GATT 写入
- 列表 20B 文件名截断扩展名；2-12 分段探测（0-4096）拿真实文件名
- 下载候选 `[base.opus, base.wav, name]`；12s 空闲超时
- **2-8 删除参数与文档不同**：真机抓包确认固件要求 `4B 零偏移 + 24B 完整文件名`
- 设备文件为裸 Opus（40B/包、20ms/包、16kHz），包装 Ogg/Opus 后解码转 16k PCM WAV

## 说明

- 删除为破坏性操作，App 内均二次确认；2-9 删除全部不调用
- 转写、声纹、说话人匹配全部本地完成；唯一外发内容是用户主动触发的 AI 纪要（发往自配端点）
