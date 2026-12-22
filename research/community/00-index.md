# 社区同类作品调研总表（NextProto 开发者社区 8 个项目）

> 调研对象：<https://nextproto.top/community>（页面快照：`_community.html`，抓取于 2026-11-12）
> 数据口径：GitHub 仓库 star/fork/license 抓取于 2026-11-12（`_meta.json`）；代码事实来自 **7 个仓库的完整源码 zip 离线核对**（`_raw/src/`），非仅凭 README 转述。
> 说明：社区页面共 8 个作品，其中 EchoTrail 聆迹 为我方作品（作者 WorkBuddy），其余 7 个为他人作品。

## 总表

| # | 项目 | 作者 | 语言/栈 | Star | License | 定位 | 一句话亮点 | 证据链接 |
|---|---|---|---|---|---|---|---|---|
| 1 | ai-recorder-card-open-protocol（QS668 开放协议） | nextproto1024 | Python + JS（Web Bluetooth） | 13 | MIT | 厂商侧「协议即产品」：公开 BLE 底层协议 + Web 调试台 + SDK 薄封装 | 把 QS668 的 UUID/帧格式/CRC/命令表全部公开，是其他所有实现的**事实标准源头** | [GitHub](https://github.com/nextproto1024/ai-recorder-card-open-protocol) · [协议文档](https://github.com/nextproto1024/ai-recorder-card-open-protocol/blob/main/docs/protocol.zh-CN.md) |
| 2 | 聆迹 EchoTrail | WorkBuddy（我方） | Web（SPA，托管于 voice.app.workbuddy.host） | 未公开 | 未公开 | 本机优先的客户拜访语音记忆库 | 「每个结论都能回到原文证据」——把转写结果做成**可追溯的论点/立场/待办**，而非一段文本 | [站点](https://voice.app.workbuddy.host/#dossier)（本次 403 无法访问，见该篇说明） |
| 3 | pat-funasr | patdelphi | Python（FunASR + Gradio + FastAPI） | 4 | 无 LICENSE 文件（README 称遵循 FunASR 许可） | 自托管离线转写**后端**：长音频 ASR + 说话人分离 + LLM 校对/纪要/脑图 + 翻译 | 工程化最完整：长音频 4min 分块 + 2×重叠指纹去重、双模型互校、LLM 熔断与校对回填 | [GitHub](https://github.com/patdelphi/pat-funasr) · [README](https://github.com/patdelphi/pat-funasr/blob/main/README.md) |
| 4 | NextProto（QS668 完整蓝牙方案） | uui77 | Python（bleak+funasr-onnx）+ 微信小程序 JS | 7 | MIT | 一份协议、两套端：桌面 Python 全功能 + 微信小程序随身版 | 唯一同时覆盖**桌面本地 ASR** 与**小程序云端 ASR** 的双端实现，且自带裸 Opus→Ogg 容器修复 | [GitHub](https://github.com/uui77/NextProto) · [README.zh](https://github.com/uui77/NextProto/blob/master/README.zh.md) |
| 5 | kardo | sudomarcma | Swift / SwiftUI（iOS 26 + macOS 双 target） | 3 | 无 LICENSE 文件 | 原生 iOS/macOS 客户端，**全端上处理、零云依赖** | 唯一把「本地 ASR + campplus 跨录音声纹档案」都做进 App 的：说话人自动命名跨录音复用 | [GitHub](https://github.com/sudomarcma/kardo) · [README](https://github.com/sudomarcma/kardo/blob/main/README.md) |
| 6 | dsh-ai-recorder | Cherryleave23 | TypeScript（DSH 插件）+ Python（BLE 守护进程） | 1 | BSD-3-Clause | 把录音卡变成 **DSH 会话 Agent 的耳朵**：BLE 直连→转写→按模式投递 | 唯一做**分层管线（L1 采集→L5 会话对应）**并暴露完整本地 HTTP API 的工程化作品 | [GitHub](https://github.com/Cherryleave23/dsh-ai-recorder) · [README](https://github.com/Cherryleave23/dsh-ai-recorder/blob/master/README.md) |
| 7 | record（QS668/CB08 桌面处理程序） | lomehong | Python（bleak + FastAPI） | **36**（社区最高） | 无 LICENSE 文件 | 协议研究的**参考实现**：REPL + Web 控制台，覆盖协议全部 4 个命令类型 | 把「协议可调试性」做到极致：`smoke` 只读巡检、`raw`/`rawframe` 任意封包、40 项无设备单测 | [GitHub](https://github.com/lomehong/record) · [README](https://github.com/lomehong/record/blob/master/README.md) |
| 8 | Recorder Transcribe（录音卡转飞书妙记 Skill） | lzkdev | Python（Agent Skill + lark-cli） | 0 | MIT | 不做 ASR，只做**交付管道**：录音/USB→飞书妙记→逐字稿+总结+待办 | 「上传前人声门禁 + SHA-256 去重 + 断点恢复状态机」，把不靠谱的云转写做成了可靠工作流 | [GitHub](https://github.com/lzkdev/recorder-transcribe) · [SKILL.md](https://github.com/lzkdev/recorder-transcribe/blob/main/skills/recorder-transcribe/SKILL.md) |

> Star 数据注意：社区 8 个作品里只有 7 个是 GitHub 仓库，且 star 均 ≤ 36，样本整体处于「早期小众」阶段；star 不能代表完成度——pat-funasr（4 star）代码量与完成度远超 record（36 star）。

## 逐项文档

| 文档 | 内容 |
|---|---|
| [ai-recorder-card-open-protocol.md](ai-recorder-card-open-protocol.md) | 协议源头：帧格式/CRC/命令表/数据关系，Web 调试台 |
| [echotrail.md](echotrail.md) | 我方基线：站点不可达的证据说明 + 按社区介绍的能力拆解 |
| [pat-funasr.md](pat-funasr.md) | 离线转写后端：分块去重、双模型互校、LLM 校对回填、纪要/脑图 JSON |
| [uui77-nextproto.md](uui77-nextproto.md) | 双端方案 + 裸 Opus→Ogg 容器修复 + 音量增益 |
| [kardo.md](kardo.md) | 全本地管线：WebRTC VAD + SenseVoice int8 + campplus 声纹档案 |
| [dsh-ai-recorder.md](dsh-ai-recorder.md) | 五层管线 + 下载件前导字节自检 + 三件套产物 + HTTP API |
| [lomehong-record.md](lomehong-record.md) | 参考实现：可调试性、超时策略、无设备单测、安全巡检 |
| [recorder-transcribe.md](recorder-transcribe.md) | 交付管道：VAD 门禁、去重、状态机恢复、Agent Skill 形态 |

## 图片素材

`img/` 下 7 张图均为 NextProto 社区页面提供的**封面宣传图**（`/uploads/community/*.png`，1200×675），不是真实界面截图：

| 文件 | 对应项目 |
|---|---|
| `img/01-open-protocol.png` | QS668 开放协议 |
| `img/02-echotrail.png` | 聆迹 EchoTrail |
| `img/03-pat-funasr.png` | pat-funasr |
| `img/04-uui77-nextproto.png` | uui77/NextProto |
| `img/05-kardo.png` | kardo |
| `img/06-dsh-ai-recorder.png` | dsh-ai-recorder |
| `img/07-lomehong-record.png` | record |
| —（无） | recorder-transcribe（社区未上传封面） |

> 真实界面截图未能取得：7 个仓库内仅有 open-protocol 的二维码图片（`website/purchase-qr-*.jpg`、`website/support-tech-*.png`），无 UI 截图；EchoTrail 站点需鉴权无法截屏。

## 跨项目横向结论（详见各篇，此处只列要点）

1. **协议层零分歧**：7 个实现全部按同一份 QS668/CB08 协议 V1.0 实现，帧格式 `5A SEQ CRC16(LE) LEN(LE) TYPE CMD PARAMS`、CRC-16/XMODEM、服务 `AE20` / 写 `AE21` / 通知 `AE22`（+按键 `AE23`）。差异只在工程细节：`2-2` 导入帧必须 **36 字节一次 GATT 写入**、列表文件名 **20 字节截断**需按 `wav→opus→原名` 候选回退、旧固件不发 `2-18` 收尾帧需 1.2s 空闲兜底。
2. **本地化转写是社区共识方向**：kardo（全本地）、uui77 桌面（本地 ONNX）、record（本地 FunASR）、pat-funasr（全本地模型）、dsh（faster-whisper/whisper.cpp/FunASR/Qwen3-ASR 本地）、recorder-transcribe（仅 VAD 本地、ASR 上云）。真正"异步全本地"的只有 kardo 与 dsh。
3. **云端仍普遍**：open-protocol 的转写工具只有豆包/OpenAI 两种云 provider；uui77 小程序走 dashscope Paraformer（实测约 10 元/月）；recorder-transcribe 整条 ASR 依赖飞书额度。
4. **许可证是最大法务风险**：record / kardo / pat-funasr **均无 LICENSE 文件**，不能直接拷贝代码，只能借鉴设计。
5. **缺口即机会**：没有一个作品同时做到「全本地 ASR + 结构化可追溯证据 + 移动端原生」。这正是 CB08 + EchoTrail 的差异化空间。
