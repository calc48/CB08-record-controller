"""SenseVoiceSmall + FSMN-VAD 的 ONNX 模型缓存、下载与清单（SHA-256）。

只依赖标准库；被 server.py 与 selftest.py 共用，也能单独运行做预下载：

    python model_store.py                 # 下载到默认缓存目录并打印清单
    python model_store.py --cache-dir D:\\models
    python model_store.py --print-manifest

缓存目录优先级（与桌面应用共用，避免重复下载 242MB）：
    1. 环境变量 ASR_MODEL_CACHE
    2. config.json 的 model_cache_dir
    3. ~/.cache/modelscope/hub          ← 桌面应用用这个
    4. <本目录>/models                  ← 上面都不可写时的回退（只读介质/受限沙箱）
已存在完整模型的只读目录会被优先复用（不下载、不写盘）。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import logging
import os
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional

log = logging.getLogger("asr.models")

BASE_DIR = Path(__file__).resolve().parent
MANIFEST_PATH = BASE_DIR / "models_manifest.json"

SENSEVOICE_REPO = "danieldong/sensevoice-small-onnx-quant"
SENSEVOICE_FILES = (
    "model_quant.onnx",
    "config.yaml",
    "am.mvn",
    "chn_jpn_yue_eng_ko_spectok.bpe.model",
)
VAD_REPO = "iic/speech_fsmn_vad_zh-cn-16k-common-onnx"
VAD_FILES = ("model_quant.onnx", "config.yaml", "am.mvn")

MODELS: Dict[str, Dict[str, Any]] = {
    "sensevoice": {
        "repo": SENSEVOICE_REPO,
        "files": list(SENSEVOICE_FILES),
        "label": "SenseVoiceSmall 量化 ONNX（多语种 ASR）",
    },
    "vad": {
        "repo": VAD_REPO,
        "files": list(VAD_FILES),
        "label": "FSMN-VAD 量化 ONNX（语音端点检测）",
    },
}

MS_RESOLVE = ("https://www.modelscope.cn/api/v1/models/"
              "{repo}/resolve/{revision}/{filename}")
MS_REVISION = "master"


class ModelError(RuntimeError):
    """模型缺失或下载失败。"""


def fmt_size(n: Optional[int]) -> str:
    if n is None:
        return "?"
    n = float(n)
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return ("%d %s" % (n, unit)) if unit == "B" else ("%.1f %s" % (n, unit))
        n /= 1024.0
    return "%.1f GB" % n


def default_shared_cache_dir() -> str:
    """与桌面应用一致的 ModelScope 缓存目录。"""
    return os.path.join(os.path.expanduser("~"), ".cache", "modelscope", "hub")


def repo_local_dir(cache_dir: str | Path, repo: str) -> Path:
    """ModelScope 本地布局：cache_dir/<owner>/<name>。"""
    return Path(cache_dir).joinpath(*repo.split("/"))


def sha256_file(path: Path, chunk: int = 1024 * 1024) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            block = f.read(chunk)
            if not block:
                break
            h.update(block)
    return h.hexdigest()


def is_file_ready(path: Path) -> bool:
    try:
        return path.is_file() and path.stat().st_size > 0
    except OSError:
        return False


def is_model_ready(cache_dir: str | Path, key: str) -> bool:
    spec = MODELS[key]
    d = repo_local_dir(cache_dir, spec["repo"])
    return all(is_file_ready(d / name) for name in spec["files"])


def models_ready(cache_dir: str | Path) -> bool:
    return all(is_model_ready(cache_dir, k) for k in MODELS)


def is_writable_dir(path: str | Path) -> bool:
    """不落文件地判断目录可写（不存在则尝试建）。"""
    p = Path(path)
    try:
        p.mkdir(parents=True, exist_ok=True)
        probe = p / (".write_probe_%d_%d" % (os.getpid(), int(time.time() * 1000)))
        with open(probe, "wb") as f:
            f.write(b"1")
        probe.unlink()
        return True
    except OSError:
        return False


def resolve_cache_dir(preferred: Optional[str] = None,
                      base_dir: str | Path = BASE_DIR) -> str:
    """按优先级选缓存目录：先复用已就绪目录，再取第一个可写目录。"""
    candidates: List[str] = []
    for c in (os.environ.get("ASR_MODEL_CACHE"), preferred,
              default_shared_cache_dir()):
        if c:
            c = os.path.expanduser(os.path.expandvars(str(c)))
            if c not in candidates:
                candidates.append(c)
    fallback = str(Path(base_dir) / "models")
    if fallback not in candidates:
        candidates.append(fallback)

    for c in candidates:  # 1) 已有完整模型（哪怕只读）直接用
        if models_ready(c):
            return c
    for c in candidates:  # 2) 第一个可写目录
        if is_writable_dir(c):
            return c
    raise ModelError("找不到可写或已就绪的模型缓存目录，候选：%s" % candidates)


def _modelscope_url(repo: str, filename: str, revision: str = MS_REVISION) -> str:
    return MS_RESOLVE.format(repo=repo, revision=revision,
                             filename=urllib.parse.quote(filename, safe=""))


def download_file(url: str, dest: Path, retries: int = 3,
                  timeout: int = 180,
                  log_fn: Callable[[str], None] = log.info) -> int:
    """下载单文件到 dest（先写 .part 再改名），返回字节数。"""
    dest.parent.mkdir(parents=True, exist_ok=True)
    part = dest.with_name(dest.name + ".part")
    last_err: Optional[BaseException] = None
    for attempt in range(1, retries + 1):
        try:
            req = urllib.request.Request(url, headers={
                "User-Agent": "local-asr/1.0 (+modelscope resolve)"})
            t0 = time.time()
            done = 0
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                total = resp.headers.get("Content-Length")
                total = int(total) if total else None
                last_pct = -10
                with open(part, "wb") as f:
                    while True:
                        chunk = resp.read(256 * 1024)
                        if not chunk:
                            break
                        f.write(chunk)
                        done += len(chunk)
                        if total:
                            pct = int(done * 100 / total)
                            if pct >= last_pct + 10:
                                last_pct = pct
                                log_fn("    %s: %d%% (%s / %s)" % (
                                    dest.name, pct, fmt_size(done), fmt_size(total)))
            if done == 0:
                raise ModelError("下载得到 0 字节：%s" % url)
            os.replace(part, dest)
            return done
        except Exception as exc:  # noqa: BLE001 - 网络错误种类多，统一重试
            last_err = exc
            try:
                if part.exists():
                    part.unlink()
            except OSError:
                pass
            if attempt < retries:
                wait = 2 * attempt
                log_fn("    第 %d 次下载失败（%s: %s），%ds 后重试" %
                       (attempt, type(exc).__name__, exc, wait))
                time.sleep(wait)
    raise ModelError("下载失败（重试 %d 次）：%s（%s）" %
                     (retries, url, last_err))


def build_manifest(cache_dir: str | Path,
                   downloaded: Optional[Dict[str, float]] = None) -> Dict[str, Any]:
    """扫描缓存目录，生成文件清单（字节数 + SHA-256 + 下载耗时）。"""
    cache_dir = Path(cache_dir)
    downloaded = downloaded or {}
    out: Dict[str, Any] = {
        "version": 1,
        "generated_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "cache_dir": str(cache_dir),
        "models": {},
    }
    total = 0
    for key, spec in MODELS.items():
        d = repo_local_dir(cache_dir, spec["repo"])
        files = []
        for name in spec["files"]:
            p = d / name
            st = p.stat()
            total += st.st_size
            rel = "%s/%s" % (spec["repo"], name)
            files.append({
                "name": name,
                "path": str(p),
                "bytes": st.st_size,
                "sha256": sha256_file(p),
                "download_sec": downloaded.get(rel),
                "url": _modelscope_url(spec["repo"], name),
            })
        out["models"][key] = {
            "label": spec["label"],
            "repo": spec["repo"],
            "dir": str(d),
            "total_bytes": sum(f["bytes"] for f in files),
            "files": files,
        }
    out["total_bytes"] = total
    return out


def write_manifest(manifest: Dict[str, Any],
                   path: str | Path = MANIFEST_PATH) -> Path:
    path = Path(path)
    path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
                    encoding="utf-8")
    return path


def load_manifest(path: str | Path = MANIFEST_PATH) -> Optional[Dict[str, Any]]:
    p = Path(path)
    try:
        return json.loads(p.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None


def manifest_matches(manifest: Optional[Dict[str, Any]],
                     cache_dir: str | Path) -> bool:
    """清单是否仍与磁盘一致（按字节数校验，避免每次启动重算 242MB SHA）。"""
    if not manifest or manifest.get("cache_dir") != str(Path(cache_dir)):
        return False
    try:
        for key, spec in MODELS.items():
            entry = manifest["models"][key]
            d = repo_local_dir(cache_dir, spec["repo"])
            for f, name in zip(entry["files"], spec["files"]):
                if f["name"] != name or not is_file_ready(d / name):
                    return False
                if (d / name).stat().st_size != f["bytes"]:
                    return False
            if entry.get("repo") != spec["repo"]:
                return False
        return True
    except (KeyError, OSError, TypeError):
        return False


def ensure_models(preferred_cache: Optional[str] = None,
                  log_fn: Callable[[str], None] = log.info,
                  manifest_path: str | Path = MANIFEST_PATH,
                  force_manifest: bool = False) -> Dict[str, Any]:
    """确保两套模型都在本地，返回清单。缺失文件才下载。"""
    cache_dir = resolve_cache_dir(preferred_cache)
    log_fn("模型缓存目录：%s" % cache_dir)

    downloaded: Dict[str, float] = {}
    for key, spec in MODELS.items():
        d = repo_local_dir(cache_dir, spec["repo"])
        missing = [n for n in spec["files"] if not is_file_ready(d / n)]
        if not missing:
            log_fn("[%s] 已缓存：%s（%d 个文件）" % (key, d, len(spec["files"])))
            continue
        log_fn("[%s] 需要下载 %d 个文件到 %s" % (key, len(missing), d))
        for name in missing:
            url = _modelscope_url(spec["repo"], name)
            t0 = time.time()
            log_fn("[%s] 下载 %s" % (key, name))
            n = download_file(url, d / name, log_fn=log_fn)
            elapsed = time.time() - t0
            downloaded["%s/%s" % (spec["repo"], name)] = round(elapsed, 2)
            log_fn("[%s] %s 完成：%s，%.2fs，%.2f MB/s" % (
                key, name, fmt_size(n), elapsed, n / max(elapsed, 1e-6) / 1048576.0))

    manifest = build_manifest(cache_dir, downloaded)
    if downloaded:
        write_manifest(manifest, manifest_path)
    else:
        old = load_manifest(manifest_path)
        if manifest_matches(old, cache_dir) and not force_manifest:
            manifest = old  # 保留历史下载耗时
        else:
            write_manifest(manifest, manifest_path)
    return manifest


def describe(manifest: Dict[str, Any]) -> str:
    lines = ["模型清单（缓存目录：%s）" % manifest["cache_dir"]]
    total = 0
    for key, entry in manifest["models"].items():
        lines.append("  [%s] %s -> %s" % (key, entry["repo"], entry["dir"]))
        for f in entry["files"]:
            sec = f.get("download_sec")
            lines.append("    %-40s %12d B  %s  %s" % (
                f["name"], f["bytes"], f["sha256"],
                ("%.2fs" % sec) if sec else "已缓存"))
        total += entry["total_bytes"]
    lines.append("  合计：%d B（%.1f MB）" % (total, total / 1048576.0))
    return "\n".join(lines)


def main(argv: Optional[List[str]] = None) -> int:
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    ap = argparse.ArgumentParser(description="下载/校验本地 ASR 模型")
    ap.add_argument("--cache-dir", default=None, help="模型缓存目录（默认自动选择）")
    ap.add_argument("--manifest", default=str(MANIFEST_PATH))
    ap.add_argument("--force-manifest", action="store_true",
                    help="即使缓存命中，也重算 SHA-256 清单")
    ap.add_argument("--print-manifest", action="store_true",
                    help="只打印 models_manifest.json，不联网")
    args = ap.parse_args(argv)

    if args.print_manifest:
        m = load_manifest(args.manifest)
        if not m:
            print("清单不存在：%s" % args.manifest)
            return 1
        print(json.dumps(m, ensure_ascii=False, indent=2))
        return 0

    m = ensure_models(args.cache_dir, print, args.manifest, args.force_manifest)
    print(describe(m))
    return 0


if __name__ == "__main__":
    sys.exit(main())
