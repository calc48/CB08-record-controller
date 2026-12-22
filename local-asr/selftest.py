"""本地 ASR 服务自检：冷启动、真实样本 RTF、边界用例、鉴权、并发、内存稳定性。

用法（在 local-asr 目录下）：
    python selftest.py                 # 全量自检，结果写 selftest_report.json
    python selftest.py --skip-auth     # 跳过需要额外起进程的鉴权/超限用例

脚本自己拉起 server.py 子进程（不依赖已有服务），所有时间用 perf_counter 墙钟，
服务端计时/RTF 另取 verbose_json 里的字段，两侧都记录，避免自说自话。
"""
from __future__ import annotations

import argparse
import ctypes
import json
import os
import shutil
import socket
import subprocess
import sys
import time
import traceback
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

BASE = Path(__file__).resolve().parent
FIXTURES = BASE / "fixtures"
REPORT = BASE / "selftest_report.json"
PY = sys.executable

RESEARCH_FIXTURES = BASE.parent / "research" / "fixtures"
SAMPLES = {
    "录音卡 9.2s WAV": RESEARCH_FIXTURES / "note20261023-224003.wav",
    "录音卡 9.2s 裸 Opus": RESEARCH_FIXTURES / "note20261023-224003.opus",
    "现场 41s WAV": RESEARCH_FIXTURES / "note20261023-004333.wav",
}


# --------------------------------------------------------------------------- #
# 工具
# --------------------------------------------------------------------------- #
def free_port(preferred: int) -> int:
    for port in range(preferred, preferred + 50):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            try:
                s.bind(("127.0.0.1", port))
                return port
            except OSError:
                continue
    raise RuntimeError("找不到空闲端口")


def system_info() -> Dict[str, Any]:
    info: Dict[str, Any] = {
        "python": sys.version.split()[0],
        "platform": sys.platform,
        "cwd": str(BASE),
        "cpu_count": os.cpu_count(),
    }
    try:
        class MEMORYSTATUSEX(ctypes.Structure):
            _fields_ = [
                ("dwLength", ctypes.c_ulong),
                ("dwMemoryLoad", ctypes.c_ulong),
                ("ullTotalPhys", ctypes.c_ulonglong),
                ("ullAvailPhys", ctypes.c_ulonglong),
                ("ullTotalPageFile", ctypes.c_ulonglong),
                ("ullAvailPageFile", ctypes.c_ulonglong),
                ("ullTotalVirtual", ctypes.c_ulonglong),
                ("ullAvailVirtual", ctypes.c_ulonglong),
                ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
            ]

        st = MEMORYSTATUSEX()
        st.dwLength = ctypes.sizeof(MEMORYSTATUSEX)
        if ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(st)):
            info["mem_total_mb"] = round(st.ullTotalPhys / 1048576)
            info["mem_avail_mb"] = round(st.ullAvailPhys / 1048576)
            info["mem_load_pct"] = int(st.dwMemoryLoad)
    except Exception:  # noqa: BLE001
        pass
    for mod in ("funasr_onnx", "onnxruntime", "fastapi", "uvicorn", "numpy",
                "soundfile", "librosa", "pydub"):
        try:
            m = __import__(mod)
            info[mod] = getattr(m, "__version__", "?")
        except Exception:  # noqa: BLE001
            info[mod] = None
    return info


def http_json(url: str, timeout: float = 10) -> Tuple[int, Any]:
    try:
        with urllib.request.urlopen(url, timeout=timeout) as r:
            return r.status, json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode("utf-8"))
        except Exception:  # noqa: BLE001
            return e.code, None
    except Exception as exc:  # noqa: BLE001
        return 0, {"_error": str(exc)}


def wait_health(port: int, timeout: float = 240.0) -> Tuple[float, Optional[Dict]]:
    t0 = time.perf_counter()
    last: Any = None
    while time.perf_counter() - t0 < timeout:
        code, body = http_json("http://127.0.0.1:%d/health" % port, timeout=2)
        last = body
        if code == 200 and isinstance(body, dict) and body.get("loaded"):
            return time.perf_counter() - t0, body
        time.sleep(0.15)
    raise RuntimeError("服务 %ds 内未就绪，最后响应：%r" % (int(timeout), last))


class Server:
    def __init__(self, port: int, extra_args: Optional[List[str]] = None,
                 name: str = "") -> None:
        self.port = port
        self.name = name or str(port)
        self.extra_args = list(extra_args or [])
        self.proc: Optional[subprocess.Popen] = None
        self.log_path = BASE / ("_selftest_srv_%s.log" % self.name)
        self._log = None

    def start(self) -> Tuple[float, Optional[Dict]]:
        env = dict(os.environ)
        env["PYTHONIOENCODING"] = "utf-8"
        self._log = open(self.log_path, "w", encoding="utf-8")
        self.proc = subprocess.Popen(
            [PY, "-u", "server.py", "--port", str(self.port)] + self.extra_args,
            cwd=str(BASE), stdout=self._log, stderr=subprocess.STDOUT, env=env)
        return wait_health(self.port)

    def stop(self) -> None:
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(timeout=10)
        if self._log:
            self._log.close()


def post_file(port: int, path: Path, fields: Optional[Dict[str, str]] = None,
              headers: Optional[Dict[str, str]] = None,
              timeout: float = 600) -> Tuple[float, int, Any, str]:
    """返回 (墙钟耗时, 状态码, JSON或None, 原始文本)。"""
    import httpx

    data = dict(fields or {})
    t0 = time.perf_counter()
    with httpx.Client(timeout=timeout) as client:
        with open(path, "rb") as f:
            files = {"file": (path.name, f, "application/octet-stream")}
            r = client.post("http://127.0.0.1:%d/v1/audio/transcriptions" % port,
                            files=files, data=data, headers=headers or {})
    wall = time.perf_counter() - t0
    try:
        body = r.json()
    except Exception:  # noqa: BLE001
        body = None
    return wall, r.status_code, body, r.text


# 合成语音基准（Windows SAPI Huihui 合成，带标准答案）——用于计算 CER。
# 真人样本（41s/9.2s）人声占比极低，只能证明链路可用与 RTF，不能评价准确率。
TTS_SAMPLES: Dict[str, str] = {
    "tts_meeting_zh.wav": (
        "各位同事下午好，今天会议主要讨论三件事。第一，本季度销售额比上季度"
        "增长了百分之十八。第二，下周三之前完成新版录音卡的固件测试。第三，"
        "张伟负责整理客户反馈，李娜负责准备演示文稿。请大家明确各自的任务和"
        "时间节点。"),
    "tts_short_zh.wav": "收到，明天上午十点在三楼会议室开会。",
}

_CN_DIGITS = "零一二三四五六七八九"


def _int_to_zh(n: int) -> str:
    """0-9999 的整数转中文（够覆盖“百分之十八”这类场景）。"""
    if n < 0:
        return "负" + _int_to_zh(-n)
    if n < 10:
        return _CN_DIGITS[n]
    if n < 20:
        return "十" + (_CN_DIGITS[n % 10] if n % 10 else "")
    if n < 100:
        return _CN_DIGITS[n // 10] + "十" + (_CN_DIGITS[n % 10] if n % 10 else "")
    if n < 1000:
        head = _CN_DIGITS[n // 100] + "百"
        rest = n % 100
        if rest == 0:
            return head
        return head + ("零" + _CN_DIGITS[rest] if rest < 10 else _int_to_zh(rest))
    head = _int_to_zh(n // 1000) + "千"
    rest = n % 1000
    if rest == 0:
        return head
    return head + ("零" + _CN_DIGITS[rest] if rest < 10 else _int_to_zh(rest))


def _num_to_zh(text: str) -> str:
    """把阿拉伯数字/百分号转成中文读法，便于和参考文本对齐。"""
    import re

    def repl_num(m: Any) -> str:
        raw = m.group(0)
        if "." in raw:
            head, tail = raw.split(".", 1)
            return _int_to_zh(int(head)) + "点" + "".join(
                _CN_DIGITS[int(c)] for c in tail if c.isdigit())
        return _int_to_zh(int(raw))

    def repl_pct(m: Any) -> str:
        raw = re.match(r"\d+(?:\.\d+)?", m.group(0))
        return "百分之" + repl_num(raw) if raw else m.group(0)

    text = re.sub(r"\d+(?:\.\d+)?\s*[%％]", repl_pct, text)
    return re.sub(r"\d+(?:\.\d+)?", repl_num, text)


def strip_punct(text: str) -> str:
    """去掉标点/空白/符号（CER 前归一化）。"""
    import unicodedata
    return "".join(ch for ch in text
                   if not unicodedata.category(ch)[0] in ("P", "Z", "S", "C"))


def edit_distance(ref: str, hyp: str) -> Tuple[int, int, int, int]:
    """返回 (总编辑距离, 替换, 删除, 插入)；标准 Levenshtein。"""
    n, m = len(ref), len(hyp)
    # dp[i][j] = (cost, sub, dele, ins)
    dp: List[List[Tuple[int, int, int, int]]] = [[(0, 0, 0, 0)] * (m + 1)
                                                for _ in range(n + 1)]
    dp[0] = [(j, 0, 0, j) for j in range(m + 1)]
    for i in range(1, n + 1):
        dp[i][0] = (i, 0, i, 0)
    for i in range(1, n + 1):
        for j in range(1, m + 1):
            if ref[i - 1] == hyp[j - 1]:
                dp[i][j] = dp[i - 1][j - 1]
            else:
                cand = [
                    (dp[i - 1][j - 1][0] + 1, dp[i - 1][j - 1][1] + 1,
                     dp[i - 1][j - 1][2], dp[i - 1][j - 1][3]),
                    (dp[i - 1][j][0] + 1, dp[i - 1][j][1],
                     dp[i - 1][j][2] + 1, dp[i - 1][j][3]),
                    (dp[i][j - 1][0] + 1, dp[i][j - 1][1],
                     dp[i][j - 1][2], dp[i][j - 1][3] + 1),
                ]
                dp[i][j] = min(cand)
    return dp[n][m]


def cer(ref_text: str, hyp_text: str) -> Dict[str, Any]:
    """算 CER；同时给“只去标点”和“再去数字归一化”两种口径。"""
    ref_norm = strip_punct(ref_text)
    hyp_norm = strip_punct(hyp_text)
    d0, s0, del0, ins0 = edit_distance(ref_norm, hyp_norm)
    hyp_num = strip_punct(_num_to_zh(hyp_text))
    d1, s1, del1, ins1 = edit_distance(ref_norm, hyp_num)
    return {
        "ref_chars": len(ref_norm),
        "hyp_chars": len(hyp_norm),
        "cer_raw": round(d0 / len(ref_norm), 4) if ref_norm else None,
        "edit_raw": {"total": d0, "sub": s0, "del": del0, "ins": ins0},
        "cer_number_normalized": round(d1 / len(ref_norm), 4) if ref_norm else None,
        "edit_number_normalized": {"total": d1, "sub": s1, "del": del1, "ins": ins1},
        "hyp_after_normalize": hyp_num,
    }


def collect_tts(port: int, label: str = "withitn") -> List[Dict[str, Any]]:
    rows: List[Dict[str, Any]] = []
    for name, ref in TTS_SAMPLES.items():
        path = RESEARCH_FIXTURES / name
        if not path.is_file():
            rows.append({"file": name, "missing": str(path)})
            continue
        wall, code, body, raw = post_file(port, path, {"response_format": "verbose_json"})
        row: Dict[str, Any] = {
            "file": name,
            "label": label,
            "bytes": path.stat().st_size,
            "http_status": code,
            "ref_text": ref,
            "wall_sec": round(wall, 3),
        }
        if code == 200 and isinstance(body, dict):
            hyp = body.get("text") or ""
            row.update({
                "hyp_text": hyp,
                "duration_sec": body.get("duration"),
                "server_elapsed_sec": body.get("elapsed"),
                "rtf_server": body.get("rtf"),
                "rtf_wall": round(wall / body["duration"], 4) if body.get("duration") else None,
                "strategy": body.get("strategy"),
            })
            row["score"] = cer(ref, hyp)
        else:
            row["error"] = body
        rows.append(row)
    return rows


def ffmpeg_bin() -> Optional[str]:
    exe = shutil.which("ffmpeg")
    if exe:
        return exe
    cand = Path(r"D:\ffmpeg\bin\ffmpeg.exe")
    return str(cand) if cand.is_file() else None


def make_boundary_fixtures() -> Dict[str, Path]:
    FIXTURES.mkdir(parents=True, exist_ok=True)
    out: Dict[str, Path] = {}
    ff = ffmpeg_bin()
    src = SAMPLES["录音卡 9.2s WAV"]

    empty = FIXTURES / "empty.wav"
    empty.write_bytes(b"")
    out["空文件（0 字节）"] = empty

    not_audio = FIXTURES / "not_audio.wav"
    not_audio.write_bytes(b"this is definitely not an audio file\n" * 10)
    out["非音频内容（.wav 后缀）"] = not_audio

    text_file = FIXTURES / "readme.txt"
    text_file.write_text("hello, not audio\n", encoding="utf-8")
    out["文本文件（.txt）"] = text_file

    if ff:
        silence = FIXTURES / "silence_2s.wav"
        subprocess.run([ff, "-y", "-v", "error", "-f", "lavfi",
                        "-i", "anullsrc=r=16000:cl=mono", "-t", "2",
                        str(silence)], check=False)
        if silence.is_file():
            out["纯静音 2s"] = silence

        for label, dur in (("超短 0.3s", "0.3"), ("超短 0.05s", "0.05")):
            p = FIXTURES / ("tiny_%s.wav" % dur.replace(".", "_"))
            subprocess.run([ff, "-y", "-v", "error", "-i", str(src),
                            "-t", dur, "-ar", "16000", "-ac", "1", str(p)],
                           check=False)
            if p.is_file():
                out[label] = p
    return out


def model_manifest() -> Dict[str, Any]:
    sys.path.insert(0, str(BASE))
    from model_store import ensure_models, load_manifest, MANIFEST_PATH
    old = load_manifest(MANIFEST_PATH)
    if old:
        return old
    return ensure_models(None, log_fn=lambda m: None)


# --------------------------------------------------------------------------- #
# 各项自检
# --------------------------------------------------------------------------- #
def collect_samples(port: int) -> List[Dict[str, Any]]:
    rows: List[Dict[str, Any]] = []
    for label, path in SAMPLES.items():
        if not path.is_file():
            rows.append({"label": label, "missing": str(path)})
            continue
        wall, code, body, raw = post_file(port, path, {"response_format": "verbose_json"})
        row: Dict[str, Any] = {
            "label": label,
            "file": str(path),
            "bytes": path.stat().st_size,
            "http_status": code,
            "wall_sec": round(wall, 3),
        }
        if code == 200 and isinstance(body, dict):
            row.update({
                "text": body.get("text"),
                "duration_sec": body.get("duration"),
                "server_elapsed_sec": body.get("elapsed"),
                "rtf_server": body.get("rtf"),
                "rtf_wall": round(wall / body["duration"], 4) if body.get("duration") else None,
                "strategy": body.get("strategy"),
                "chunks": body.get("chunks"),
                "language": body.get("language"),
                "has_speech": bool(body.get("text")),
                "text_len": len(body.get("text") or ""),
            })
        else:
            row["error"] = body
        rows.append(row)
    return rows


def collect_edges(port: int, fixtures: Dict[str, Path]) -> List[Dict[str, Any]]:
    rows: List[Dict[str, Any]] = []
    for label, path in fixtures.items():
        wall, code, body, raw = post_file(port, path)
        rows.append({
            "case": label,
            "http_status": code,
            "code": (body or {}).get("error", {}).get("code") if isinstance(body, dict) else None,
            "message": (body or {}).get("error", {}).get("message") if isinstance(body, dict) else raw[:200],
            "wall_sec": round(wall, 3),
            "ok": code >= 400,
        })

    import httpx
    url = "http://127.0.0.1:%d/v1/audio/transcriptions" % port
    sample = SAMPLES["录音卡 9.2s WAV"]

    # 缺少 file 字段
    with httpx.Client(timeout=60) as c:
        r = c.post(url, data={"language": "auto"})
    rows.append({"case": "缺少 file 字段", "http_status": r.status_code,
                 "code": _err_code(r), "message": _err_msg(r), "ok": r.status_code == 400})

    # language 非法
    with httpx.Client(timeout=120) as c:
        with open(sample, "rb") as f:
            r = c.post(url, files={"file": (sample.name, f, "audio/wav")},
                       data={"language": "klingon"})
    rows.append({"case": "非法 language", "http_status": r.status_code,
                 "code": _err_code(r), "message": _err_msg(r), "ok": r.status_code == 400})

    # response_format 非法
    with httpx.Client(timeout=120) as c:
        with open(sample, "rb") as f:
            r = c.post(url, files={"file": (sample.name, f, "audio/wav")},
                       data={"response_format": "srt"})
    rows.append({"case": "非法 response_format", "http_status": r.status_code,
                 "code": _err_code(r), "message": _err_msg(r), "ok": r.status_code == 400})

    # response_format=text
    wall, code, body, raw = post_file(port, sample, {"response_format": "text"})
    rows.append({"case": "response_format=text", "http_status": code,
                 "code": None, "message": raw[:120],
                 "ok": code == 200 and not raw.strip().startswith("{")})

    # form 字段名用 model / prompt（OpenAI 客户端常带）
    wall, code, body, raw = post_file(
        port, sample, {"model": "whisper-1", "prompt": "", "temperature": "0"})
    rows.append({"case": "带 model/prompt/temperature 字段", "http_status": code,
                 "code": None, "message": (body or {}).get("text", "")[:60],
                 "ok": code == 200})
    return rows


def _err_code(r: Any) -> Optional[str]:
    try:
        return r.json().get("error", {}).get("code")
    except Exception:  # noqa: BLE001
        return None


def _err_msg(r: Any) -> Optional[str]:
    try:
        return r.json().get("error", {}).get("message")
    except Exception:  # noqa: BLE001
        return r.text[:200]


def collect_concurrency(port: int) -> Dict[str, Any]:
    """两个并发请求（服务内部串行推理，但必须都成功）。"""
    import asyncio
    import httpx

    sample = SAMPLES["录音卡 9.2s WAV"]
    url = "http://127.0.0.1:%d/v1/audio/transcriptions" % port

    async def one(client: httpx.AsyncClient) -> Dict[str, Any]:
        t0 = time.perf_counter()
        with open(sample, "rb") as f:
            r = await client.post(url, files={"file": (sample.name, f, "audio/wav")})
        return {"status": r.status_code, "elapsed": round(time.perf_counter() - t0, 3),
                "text": (r.json() or {}).get("text", "")[:40] if r.status_code == 200 else r.text[:100]}

    async def run() -> List[Dict[str, Any]]:
        async with httpx.AsyncClient(timeout=300) as client:
            return await asyncio.gather(one(client), one(client))

    t0 = time.perf_counter()
    results = asyncio.run(run())
    return {"requests": len(results), "wall_sec": round(time.perf_counter() - t0, 3),
            "all_200": all(r["status"] == 200 for r in results), "detail": results}


def collect_stability(port: int, n: int = 10) -> Dict[str, Any]:
    """连续 n 次转写，记录首末 RSS / 峰值，检查是否泄漏。"""
    sample = SAMPLES["录音卡 9.2s WAV"]
    _, before = http_json("http://127.0.0.1:%d/metrics" % port)
    times: List[float] = []
    failed = 0
    texts = set()
    for i in range(n):
        wall, code, body, raw = post_file(port, sample)
        times.append(round(wall, 3))
        if code != 200:
            failed += 1
        else:
            texts.add((body or {}).get("text", ""))
    _, after = http_json("http://127.0.0.1:%d/metrics" % port)
    return {
        "runs": n,
        "failed": failed,
        "distinct_texts": len(texts),
        "texts_preview": list(texts)[:3],
        "rtf_each": [round(t / 9.2, 4) for t in times],
        "wall_sec_each": times,
        "rss_before_mb": (before or {}).get("rss_mb"),
        "rss_after_mb": (after or {}).get("rss_mb"),
        "rss_delta_mb": round(((after or {}).get("rss_mb") or 0) -
                              ((before or {}).get("rss_mb") or 0), 1),
        "peak_mem_mb": (after or {}).get("peak_mem_mb"),
        "metrics": after,
    }


def collect_auth(port: int, token: str) -> Dict[str, Any]:
    sample = SAMPLES["录音卡 9.2s WAV"]
    no_token = post_file(port, sample)
    bad_token = post_file(port, sample, headers={"X-ASR-Token": "wrong"})
    good_token = post_file(port, sample, headers={"X-ASR-Token": token})
    bearer = post_file(port, sample, headers={"Authorization": "Bearer " + token})
    return {
        "no_token_status": no_token[1],
        "bad_token_status": bad_token[1],
        "good_token_status": good_token[1],
        "bearer_status": bearer[1],
        "ok": no_token[1] == 401 and bad_token[1] == 401
              and good_token[1] == 200 and bearer[1] == 200,
    }


def collect_oversize(port: int) -> Dict[str, Any]:
    big = RESEARCH_FIXTURES / "note20261023-004333.wav"  # 1.31MB
    wall, code, body, raw = post_file(port, big)
    return {
        "file": str(big),
        "bytes": big.stat().st_size if big.is_file() else None,
        "http_status": code,
        "code": (body or {}).get("error", {}).get("code"),
        "message": (body or {}).get("error", {}).get("message"),
        "ok": code == 413,
    }


# --------------------------------------------------------------------------- #
# main
# --------------------------------------------------------------------------- #
def main(argv: Optional[List[str]] = None) -> int:
    ap = argparse.ArgumentParser(description="local-asr 自检")
    ap.add_argument("--skip-extra-servers", action="store_true",
                    help="跳过鉴权/超限（需另起两个进程）")
    args = ap.parse_args(argv)

    report: Dict[str, Any] = {
        "generated_at": time.strftime("%Y-%m-%d %H:%M:%S%z"),
        "system": system_info(),
        "model_manifest": model_manifest(),
    }
    fixtures = make_boundary_fixtures()

    main_srv = Server(free_port(18082), name="main")
    auth_srv = None
    limit_srv = None
    try:
        t0 = time.perf_counter()
        cold, health = main_srv.start()
        report["cold_start"] = {
            "spawn_to_ready_sec": round(cold, 2),
            "python_and_uvicorn_overhead_sec": round(cold - (health or {}).get("load_sec", 0), 2),
            "model_load_sec": (health or {}).get("load_sec"),
            "health": health,
        }
        _, metrics = http_json("http://127.0.0.1:%d/metrics" % main_srv.port)
        report["memory_after_load"] = metrics

        report["samples"] = collect_samples(main_srv.port)
        report["tts_accuracy"] = collect_tts(main_srv.port, "withitn(默认)")
        report["edge_cases"] = collect_edges(main_srv.port, fixtures)
        report["concurrency"] = collect_concurrency(main_srv.port)
        report["stability"] = collect_stability(main_srv.port, 10)
        code, health_after = http_json("http://127.0.0.1:%d/health" % main_srv.port)
        report["process_alive_after_all"] = code == 200 and bool(health_after.get("loaded"))
        _, final_metrics = http_json("http://127.0.0.1:%d/metrics" % main_srv.port)
        report["final_metrics"] = final_metrics

        if not args.skip_extra_servers:
            token = "selftest-token-9f3c"
            auth_srv = Server(free_port(18182), ["--token", token], name="auth")
            t_auth = time.perf_counter()
            auth_srv.start()
            report["auth"] = collect_auth(auth_srv.port, token)
            report["auth"]["startup_sec"] = round(time.perf_counter() - t_auth, 2)

            limit_srv = Server(free_port(18282), ["--max-upload-mb", "1"], name="limit")
            limit_srv.start()
            report["oversize"] = collect_oversize(limit_srv.port)

            # 文本规范化模式对比（woitn 无 ITN/标点），用于准确率章节
            t_wo = time.perf_counter()
            woitn_srv = Server(free_port(18382), ["--textnorm", "woitn"], name="woitn")
            try:
                woitn_srv.start()
                report["tts_accuracy_woitn"] = collect_tts(woitn_srv.port, "woitn")
                report["tts_accuracy_woitn_runtime_sec"] = round(
                    time.perf_counter() - t_wo, 2)
            finally:
                woitn_srv.stop()
    except Exception:  # noqa: BLE001
        report["fatal"] = traceback.format_exc()
    finally:
        for srv in (main_srv, auth_srv, limit_srv):
            if srv:
                srv.stop()

    report["all_ok"] = bool(
        report.get("cold_start", {}).get("health", {}).get("loaded")
        and all(s.get("http_status") == 200 for s in report.get("samples", []))
        and all(t.get("http_status") == 200 for t in report.get("tts_accuracy", []))
        and all(e.get("ok") for e in report.get("edge_cases", []))
        and report.get("concurrency", {}).get("all_200")
        and report.get("stability", {}).get("failed") == 0
        and report.get("process_alive_after_all")
        and not report.get("fatal")
    )
    REPORT.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n",
                      encoding="utf-8")
    print("自检完成：%s" % REPORT)
    print("all_ok = %s" % report["all_ok"])
    if report.get("fatal"):
        print(report["fatal"])
    return 0 if report["all_ok"] else 2


if __name__ == "__main__":
    sys.exit(main())
