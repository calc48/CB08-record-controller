# 调研证据目录说明（`_raw/`）

本目录是 `research/community/*.md` 里所有文件级引用的**可核对副本**，供复核用，不属于交付物。

## 内容

| 路径 | 内容 |
|---|---|
| `_community.html` | `https://nextproto.top/community` 原始 HTML 快照（2026-11-12 抓取，10 863 B），8 个作品卡片的标题/作者/描述/链接/封面图路径出处 |
| `_meta.json` | 7 个 GitHub 仓库的 API 元数据（star/fork/license/default_branch/created_at/pushed_at 等），2026-11-12 抓取 |
| `survey.txt` | 7 个仓库解压后的**完整文件清单 + 每文件字节数**（含已剪除的 kardo 二进制框架的尺寸证据） |
| `<repo>.tree.json` | GitHub git/trees 递归树（4 个仓库，含 pat-funasr 611 文件） |
| `<repo>.README.md` | 经 GitHub API 取回的 README 副本（4 个仓库） |
| `src/<repo>/…` | 7 个仓库的**完整源码解压副本**（来自 `https://codeload.github.com/<repo>/zip/refs/heads/<branch>`） |

`src/` 内目录名为 zip 内层根目录名（如 `NextProto-master/`、`kardo-main/`），已去掉外层重复套壳。

## 已剪除的内容（为控制体积，330MB → ~10MB）

| 剪除项 | 原体积 | 原因 | 证据保留处 |
|---|---|---|---|
| `zip/` 全部仓库压缩包 | 66.9 MB | 与 `src/` 内容重复 | — |
| `src/kardo/kardo-main/vendor/`、`vendor-mac/` | ~245 MB | 第三方 `onnxruntime` / `sherpa-onnx` xcframework **二进制**，非作者代码 | `survey.txt`（含逐文件字节数，如 `onnxruntime` 98 472 392 B、`SherpaOnnxC` 43 494 120 B） |
| `dsh-v0.1.5-rc.2/scripts/__pycache__/` | ~160 KB | 作者误提交的 `.pyc` | 已在 `dsh-ai-recorder.md` §6 记录 |

## 复现方式

```powershell
# 重新抓取源码（任选其一）
curl.exe -L -o repo.zip https://codeload.github.com/uui77/NextProto/zip/refs/heads/master
# 或
git clone https://github.com/uui77/NextProto
```

GitHub API 未认证限流 60 次/小时；如需重新抓元数据请间隔使用，或直接用 `codeload` 下载（不受 API 限流）。

## 已知抓取限制

- `raw.githubusercontent.com` 在本机握手超时，故 README 走 `api.github.com/repos/<repo>/readme`（base64）。
- `https://voice.app.workbuddy.host/`（EchoTrail）返回 403「链接不完整」，无 Wayback 快照，**未取得任何源码/界面证据**，详见 `echotrail.md` §0–§1。
- 7 个仓库内均无 UI 截图，社区封面图是宣传卡片而非界面截图，详见 `00-index.md`「图片素材」。
