# 参考文献 | REFERENCES

[1] 项目组. AI+录音卡应用现状调研[R]. 2026-09-18.

[2] 项目组. AI+语音需求文档[R]. 2026-09.

[3] 项目组. 任务1：现有同类应用分析报告[R]. 2026-11-13.

[4] 项目组. 任务2-1：应用修改完善方案[R]. 2026-11-13.

[5] 项目组. 任务2-2：本地模型自检记录[R]. 2026-11-13.

[6] 项目组. v1.3 版本迭代修复与验收报告[R]. 2026-11-24.

[7] 项目组. CB08 / QS668 AI 录音卡·本地优先全栈套件：README[EB/OL]. 2026-12.

[8] 阿里云. 通义听悟计费规则[EB/OL]. https://help.aliyun.com/zh/tingwu/pricing-and-billing-rules, 2026-09-18.

[9] DeepSeek. 模型与价格[EB/OL]. https://api-docs.deepseek.com/zh-cn/quick_start/pricing/, 2026-09-18.

[10] 项目组. 微信输入法“AI 录音笔”真机试用取证报告[R]. 2026-11-13.

[11] 华经产业研究院. 2025 年中国 AI 会议录音笔行业市场规模及出货量分析[EB/OL]. https://www.huaon.com/channel/trend/1171833.html. 转引自[1].

[12] 雷科技. 199 元 AI 录音卡实测[EB/OL]. https://www.leikeji.com/article/78611. 转引自[1].

[13] 品玩. AI 录音卡横评[EB/OL]. https://www.pingwest.com/a/309430. 转引自[1].

[14] 项目组. local-asr 自检记录：SELFTEST.md 与 selftest_report.json[R]. 2026-11.

# 附录 A 交付物与证据索引 | APPENDIX A

## A.1 交付物清单

{{TABLE
caption: 表 A-1 主要交付物与位置
widths: 94,242,108,145.6
note: 说明：模型权重、真实录音、签名库与构建产物不纳入版本库；路径以项目根目录为基准。
| 类别 | 位置 | 版本 / 规模 | 说明 |
| Android 客户端 | record cards apk/CB08RecordCard | v1.3.1；158,142 B | Java 源码、资源、构建脚本、协议与边界断言 |
| 桌面端 | record cards web/desktop | Python 3.10+ / FastAPI | CLI、Web 控制台、USB 自动导入、AI 摘要 |
| 本地 ASR | local-asr | 1.0.0 | SenseVoiceSmall 量化 ONNX + FSMN-VAD，CPU |
| 验收记录 | record cards apk/field-test* | v1.0 / v1.1 / v1.3 | 真机截图、uiautomator、logcat、下载件 |
| 分析与验收文档 | 应用完善/任务*.md | 4 份 | 竞品分析、修改方案、模型自检、v1.3 验收 |
| 报告资产 | report-assets | 5 张主图 + 源文件 | 图表 HTML/PNG、Univer 源、构建脚本 |
}}

## A.2 主要证据索引

**真机与模拟器证据**：`record cards apk/field-test-v130/results-v130.md` 记录了 Android 17 模拟器 15 PASS / 3 SKIP 与 Android 15 真机 12 PASS / 1 SKIP 的逐项结果；`shots-real/`、`artifacts-real/` 保存截图与产物。早期轮次见 `field-test/results.md` 与 `field-test-v110/results-v110.md`。

**离线断言证据**：`record cards apk/quality/` 下的 `ProtocolEdgeTest`、`AsrEdgeTest`、`LocalServiceEdgeTest`、`EdgeV130Test` 输出文件，以及 `run_tests.py` 的 20 项协议回归。本报告撰写日复跑 `python CB08RecordCard\run_tests.py` 为 20/0。

**本地 ASR 证据**：`local-asr/SELFTEST.md`、`local-asr/selftest_report.json`、`report-build/lead_verify_asr.json`；覆盖模型哈希、冷启动、RTF、内存、并发、边界与连续运行。

**桌面端与真实链路证据**：`record cards web/desktop/tests/` 下 128 项单测；`tools/usb_selftest.py` 的 18/18 假卡端到端；`_verification/desktop-e2e-20261124/` 的真实 Web API + 真实 ASR 产物（含 1 条静音 `empty_result`）。

**市场与竞品证据**：`research/wechat-ime/wechat-ime-review.md` 与 `research/wechat-ime/evidence/` 的 131 份命令输出；`应用完善/任务1_现有同类应用分析报告.md` 的 7 个社区作品源码核对与能力矩阵；`report-build/img/` 的微信输入法截图。

## A.3 术语表

{{TABLE
caption: 表 A-2 主要术语
widths: 86,200,303.6
note: 说明：仅解释本文用法，不是标准定义。
| 术语 | 含义 | 在本文中的位置 |
| BLE / GATT | 低功耗蓝牙及其通用属性配置文件 | 设备连接、特征读写与通知 |
| MTU | 一次 ATT 负载的最大字节数 | 下载请求与数据分片 |
| RTF | Real-Time Factor，处理耗时/音频时长 | 本地 ASR 性能；1.0 为实时 |
| CER | Character Error Rate，字错误率 | 合成语音基准准确率；需归一化 |
| VAD | Voice Activity Detection，人声活动检测 | 静音门禁、长音频切块 |
| ONNX | 开放神经网络交换格式 | SenseVoiceSmall 量化模型格式 |
| SHA-256 | 256 位安全散列 | 文件完整性、去重与幂等 |
| 幂等 | 同一操作执行多次与执行一次效果相同 | USB 导入、ASR 去重 |
| 本地优先 | 默认在本地处理，云端为显式可选 | 总体设计、隐私边界 |
| 说话人分离 | 判断“谁在何时说话”的能力 | 当前方案未提供，列为主要局限 |
}}

## A.4 复现入口

桌面端单测：在 `record cards web/desktop` 下执行 `python -m unittest discover -s tests`，本报告撰写日复跑为 128 项全部通过。Android 协议回归：在 `record cards apk` 下执行 `python CB08RecordCard/run_tests.py`，20 项全部通过；更完整的 730 项断言需按验收报告编译或运行对应 Java 测试。本地 ASR：在 `local-asr` 下运行 `run.bat`，再以 `curl http://127.0.0.1:18080/health` 检查就绪；首次运行需先下载或复用约 231 MB 模型。
