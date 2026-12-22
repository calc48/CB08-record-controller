"""本地离线语音转文字服务（SenseVoiceSmall 量化 ONNX + FSMN-VAD，CPU 推理）。

对外是 OpenAI 兼容的 ``POST /v1/audio/transcriptions``，另提供 ``GET /health``、
``GET /metrics``。默认只监听 127.0.0.1:18080，不需要联网（首次运行自动下载模型）。

启动：
    python server.py
    python server.py --host 0.0.0.0 --token mytoken      # 局域网暴露，需要 token
    python server.py --port 18081 --cache-dir D:\\models

设计要点：
* 音频解码：ffmpeg 优先（wav/opus/mp3/m4a/flac/silk 包装等），soundfile 兜底；
  录音卡写出的「裸 40B/帧 opus」会先包成合法 Ogg Opus 再交给 ffmpeg——
  与桌面端 protocol.py 同样处理，否则 ffprobe/ffmpeg 直接打不开。
* 分块策略：≤30s 直接整段识别（模型在 30s 窗口内最准，VAD 会漏掉轻语音）；
  更长的音频先跑 VAD，按语音段切（>25s 的段再切），VAD 一段都没检出或覆盖率
  低于 10% 时退回固定 30s 窗口，保证不丢内容。
* 稳定性：推理串行（加锁）+ 线程池支撑并发排队；所有异常转成结构化 JSON 错误，
  进程绝不因单个坏请求退出。
"""
from __future__ import annotations

import argparse
import asyncio
import io
import json
import logging
import os
import re
import struct
import subprocess
import sys
import tempfile
import threading
import time
import traceback
import urllib.parse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import numpy as np

BASE_DIR = Path(__file__).resolve().parent

# 依赖兜底：FastAPI 解析 multipart 需要 python-multipart。若当前 Python 环境没装，
# 用随包 vendor/ 目录里的副本（安装方式见 requirements.txt）。
# 必须在 import fastapi/starlette 之前注入，否则 starlette 会把 multipart 记为 None。
_VENDOR = BASE_DIR / "vendor"
if _VENDOR.is_dir() and str(_VENDOR) not in sys.path:
    sys.path.insert(0, str(_VENDOR))

# 这些名字必须留在模块全局命名空间：本模块用了 `from __future__ import annotations`，
# 注解是字符串，FastAPI 用模块 globals 解析 ForwardRef（如 Optional[UploadFile]）。
from fastapi import FastAPI, File, Form, Request, UploadFile  # noqa: E402
from fastapi.responses import JSONResponse, PlainTextResponse  # noqa: E402
from starlette.exceptions import HTTPException as StarletteHTTPException  # noqa: E402

VERSION = "1.0.0"
ENGINE = "sensevoice"
MODEL_NAME = "SenseVoiceSmall"
DEVICE = "cpu"
SAMPLE_RATE = 16000

# 30s 以内整段识别；超过就分块
WHOLE_FILE_MAX_SEC = 30.0
# 单个识别块的最大时长（秒）
MAX_CHUNK_SEC = 25.0
# VAD 覆盖率低于此值（且 VAD 有段落）时认为 VAD 不可信，退回固定窗口。
# 取 2%：本机录音卡样本 41s 中真实语音只占 6.8%，若阈值取 10% 会被误判成
# “VAD 不可信”，反而退到固定窗口把 20s 处的话切坏（见 SELFTEST.md 对比数据）。
MIN_VAD_COVERAGE = 0.02
# VAD 语音段两端补白（毫秒），避免切掉字头字尾
VAD_PAD_MS = 200
# 短于此时长直接报错（0.3s 级碎片没有识别意义）
MIN_DURATION_SEC = 0.5
# 静音判定：整段峰值低于此值认为没有人声
SILENCE_PEAK = 1e-4

DEFAULT_CONFIG: Dict[str, Any] = {
    "host": "127.0.0.1",
    "port": 18080,
    "token": "",
    "model_cache_dir": "",          # 空 = 自动（优先 ~/.cache/modelscope/hub）
    "ffmpeg_dir": r"D:\ffmpeg\bin",
    "max_upload_mb": 300,
    "max_duration_sec": 1800,
    "request_timeout_sec": 900,
    "max_concurrency": 2,
    "intra_op_num_threads": 8,
    "textnorm": "withitn",          # withitn=带标点/数字规范化  woitn=纯文本
    "auto_gain": True,              # 峰值归一化到 0.9（轻录音也能识别）
    "log_level": "INFO",
}

log = logging.getLogger("asr")


# --------------------------------------------------------------------------- #
# 配置
# --------------------------------------------------------------------------- #
def load_config(path: Optional[Path] = None) -> Dict[str, Any]:
    cfg = dict(DEFAULT_CONFIG)
    p = Path(path) if path else (BASE_DIR / "config.json")
    try:
        if p.is_file():
            data = json.loads(p.read_text(encoding="utf-8-sig"))
            if isinstance(data, dict):
                cfg.update({k: v for k, v in data.items() if v is not None})
    except (OSError, ValueError) as exc:
        log.warning("读取配置 %s 失败（用默认值）：%s", p, exc)
    return cfg


def setup_logging(level: str) -> None:
    lv = getattr(logging, str(level).upper(), logging.INFO)
    if not logging.getLogger().handlers:
        logging.basicConfig(
            level=lv,
            format="%(asctime)s %(levelname)-7s %(name)s | %(message)s",
            datefmt="%H:%M:%S")
    logging.getLogger().setLevel(lv)


# --------------------------------------------------------------------------- #
# 进程 / 系统内存（无需 psutil）
# --------------------------------------------------------------------------- #
def _win_memory() -> Tuple[Optional[float], Optional[float]]:
    """返回 (当前 RSS MB, 峰值 RSS MB)，Windows 用 psapi。"""
    try:
        import ctypes
        from ctypes import wintypes as wt

        class PMC(ctypes.Structure):
            _fields_ = [
                ("cb", wt.DWORD),
                ("PageFaultCount", wt.DWORD),
                ("PeakWorkingSetSize", ctypes.c_size_t),
                ("WorkingSetSize", ctypes.c_size_t),
                ("QuotaPeakPagedPoolUsage", ctypes.c_size_t),
                ("QuotaPagedPoolUsage", ctypes.c_size_t),
                ("QuotaPeakNonPagedPoolUsage", ctypes.c_size_t),
                ("QuotaNonPagedPoolUsage", ctypes.c_size_t),
                ("PagefileUsage", ctypes.c_size_t),
                ("PeakPagefileUsage", ctypes.c_size_t),
            ]

        pmc = PMC()
        pmc.cb = ctypes.sizeof(PMC)
        psapi = ctypes.WinDLL("psapi")
        kernel32 = ctypes.WinDLL("kernel32")
        kernel32.GetCurrentProcess.restype = ctypes.c_void_p
        fn = psapi.GetProcessMemoryInfo
        fn.argtypes = [ctypes.c_void_p, ctypes.POINTER(PMC), wt.DWORD]
        fn.restype = wt.BOOL
        handle = kernel32.GetCurrentProcess()
        if fn(handle, ctypes.byref(pmc), pmc.cb):
            return (pmc.WorkingSetSize / 1048576.0,
                    pmc.PeakWorkingSetSize / 1048576.0)
    except Exception:  # noqa: BLE001 - 取不到内存不影响服务
        pass
    return (None, None)


def _posix_memory() -> Tuple[Optional[float], Optional[float]]:
    try:
        info = Path("/proc/self/status").read_text()
        rss = peak = None
        for line in info.splitlines():
            if line.startswith("VmRSS:"):
                rss = int(line.split()[1]) / 1024.0
            elif line.startswith("VmHWM:"):
                peak = int(line.split()[1]) / 1024.0
        return rss, peak
    except OSError:
        return None, None


def process_memory_mb() -> Tuple[Optional[float], Optional[float]]:
    return _win_memory() if os.name == "nt" else _posix_memory()


class Metrics:
    """线程安全的运行指标（/metrics 的数据源）。"""

    def __init__(self) -> None:
        self.start = time.time()
        self._lock = threading.Lock()
        self.requests = 0
        self.failed = 0
        self.last_rtf: Optional[float] = None
        self.last_duration_sec: Optional[float] = None
        self.last_elapsed_sec: Optional[float] = None
        self.active = 0

    def begin(self) -> None:
        with self._lock:
            self.requests += 1
            self.active += 1

    def end(self, ok: bool, duration: Optional[float],
            elapsed: Optional[float]) -> None:
        with self._lock:
            self.active = max(0, self.active - 1)
            if not ok:
                self.failed += 1
            if duration is not None and elapsed is not None:
                self.last_duration_sec = round(float(duration), 3)
                self.last_elapsed_sec = round(float(elapsed), 3)
                self.last_rtf = round(float(elapsed) / duration, 4) if duration > 0 else None

    def snapshot(self) -> Dict[str, Any]:
        rss, peak = process_memory_mb()
        with self._lock:
            return {
                "requests": self.requests,
                "failed": self.failed,
                "last_rtf": self.last_rtf,
                "last_duration_sec": self.last_duration_sec,
                "last_elapsed_sec": self.last_elapsed_sec,
                "peak_mem_mb": round(peak, 1) if peak else None,
                "uptime_sec": round(time.time() - self.start, 1),
                "rss_mb": round(rss, 1) if rss else None,
                "queue": self.active,
            }


metrics = Metrics()


# --------------------------------------------------------------------------- #
# 音频解码
# --------------------------------------------------------------------------- #
class AudioError(Exception):
    """可读的客户端错误（会变成 4xx JSON）。"""

    def __init__(self, message: str, status: int = 400, code: str = "invalid_audio"):
        super().__init__(message)
        self.message = message
        self.status = status
        self.code = code


# ---- 裸 Opus（录音卡 40B/帧）包装成 Ogg Opus ------------------------------- #
_OGG_CRC_TABLE: List[int] = []


def _build_ogg_crc_table() -> List[int]:
    poly = 0x04C11DB7
    table = []
    for value in range(256):
        reg = value << 24
        for _ in range(8):
            reg = (((reg << 1) ^ poly) & 0xFFFFFFFF) if reg & 0x80000000 else ((reg << 1) & 0xFFFFFFFF)
        table.append(reg)
    return table


def _ogg_crc32(data: bytes) -> int:
    global _OGG_CRC_TABLE
    if not _OGG_CRC_TABLE:
        _OGG_CRC_TABLE = _build_ogg_crc_table()
    crc = 0
    for byte in data:
        crc = ((crc << 8) & 0xFFFFFFFF) ^ _OGG_CRC_TABLE[((crc >> 24) & 0xFF) ^ byte]
    return crc


def _ogg_page(payloads: List[bytes], granule: int, serial: int,
              seq: int, flags: int) -> bytes:
    body = b"".join(payloads)
    laces = bytearray()
    for p in payloads:
        n = len(p)
        while n >= 255:
            laces.append(255)
            n -= 255
        laces.append(n)
    header = bytearray(27 + len(laces))
    header[0:4] = b"OggS"
    header[4] = 0
    header[5] = flags
    struct.pack_into("<Q", header, 6, granule)
    struct.pack_into("<I", header, 14, serial)
    struct.pack_into("<I", header, 18, seq)
    header[26] = len(laces)
    header[27:27 + len(laces)] = bytes(laces)
    page = bytes(header) + body
    return page[:22] + struct.pack("<I", _ogg_crc32(page)) + page[26:]


def wrap_raw_opus(raw: bytes, sample_rate: int = SAMPLE_RATE,
                  frame_bytes: int = 40, packets_per_page: int = 50) -> bytes:
    """把「每帧固定 40B、20ms」的裸 Opus 流包装成完整 Ogg Opus 文件字节。"""
    serial = 0x51533638
    head = (b"OpusHead" + bytes([1, 1]) + struct.pack("<H", 312)
            + struct.pack("<I", sample_rate) + struct.pack("<h", 0) + bytes([0]))
    tags = (b"OpusTags" + struct.pack("<I", 5) + b"QS668"
            + struct.pack("<I", 0))
    pages = [_ogg_page([head], 0, serial, 0, 0x02),
             _ogg_page([tags], 0, serial, 1, 0x00)]
    seq, granule, buf = 2, 0, []
    for i in range(0, len(raw), frame_bytes):
        buf.append(raw[i:i + frame_bytes])
        if len(buf) >= packets_per_page:
            granule += 960 * len(buf)
            pages.append(_ogg_page(buf, granule, serial, seq, 0x00))
            seq += 1
            buf = []
    if buf:
        granule += 960 * len(buf)
        pages.append(_ogg_page(buf, granule, serial, seq, 0x00))
        seq += 1
    pages.append(_ogg_page([], granule, serial, seq, 0x04))
    return b"".join(pages)


_FFMPEG_STATE: Dict[str, Optional[str]] = {"dir": None}


def find_ffmpeg(ffmpeg_dir: Optional[str] = None) -> Optional[str]:
    """定位 ffmpeg 可执行文件，并把所在目录注入 PATH（pydub 等依赖）。"""
    if _FFMPEG_STATE["dir"]:
        exe = os.path.join(_FFMPEG_STATE["dir"], "ffmpeg.exe" if os.name == "nt" else "ffmpeg")
        return exe if os.path.isfile(exe) else None
    candidates: List[str] = []
    if ffmpeg_dir:
        candidates.append(os.path.expanduser(ffmpeg_dir))
    if os.name == "nt":
        candidates.append(r"D:\ffmpeg\bin")
    import shutil
    found = shutil.which("ffmpeg")
    if found:
        candidates.append(os.path.dirname(found))
    for d in candidates:
        name = "ffmpeg.exe" if os.name == "nt" else "ffmpeg"
        exe = os.path.join(d, name)
        if os.path.isfile(exe):
            _FFMPEG_STATE["dir"] = d
            if d not in os.environ.get("PATH", "").split(os.pathsep):
                os.environ["PATH"] = d + os.pathsep + os.environ.get("PATH", "")
            return exe
    return None


def _decode_with_ffmpeg(exe: str, path: Path, timeout: int = 300) -> np.ndarray:
    """ffmpeg 解码任意音频 → 16k 单声道 float32。"""
    cmd = [exe, "-nostdin", "-v", "error", "-i", str(path),
           "-ac", "1", "-ar", str(SAMPLE_RATE), "-f", "wav", "-"]
    proc = subprocess.run(cmd, capture_output=True, timeout=timeout)
    if proc.returncode != 0 or not proc.stdout:
        stderr = proc.stderr.decode("utf-8", "replace").strip().splitlines()
        detail = stderr[-1] if stderr else ("ffmpeg 退出码 %d" % proc.returncode)
        raise AudioError("音频解码失败：%s" % detail, 415, "decode_failed")
    import soundfile as sf
    audio, sr = sf.read(io.BytesIO(proc.stdout), dtype="float32", always_2d=False)
    if audio.ndim > 1:
        audio = audio.mean(axis=1)
    return np.asarray(audio, dtype=np.float32)


def _resample_linear(audio: np.ndarray, sr: int, target: int = SAMPLE_RATE) -> np.ndarray:
    if sr == target or audio.size == 0:
        return audio
    duration = len(audio) / float(sr)
    n = max(1, int(round(duration * target)))
    src = np.linspace(0.0, len(audio) - 1.0, n)
    return np.interp(src, np.arange(len(audio)), audio).astype(np.float32)


def decode_audio(path: Path, ffmpeg_dir: Optional[str] = None) -> np.ndarray:
    """解码成 16kHz 单声道 float32 numpy 数组；失败抛 AudioError。"""
    p = Path(path)
    if not p.is_file() or p.stat().st_size == 0:
        raise AudioError("音频文件为空或不存在", 400, "empty_file")

    # 裸 Opus（录音卡 40B/帧）先包装成 Ogg，否则 ffmpeg 打不开
    try:
        head = p.open("rb").read(4)
    except OSError as exc:
        raise AudioError("读取音频失败：%s" % exc, 400, "read_failed")
    if head != b"OggS" and p.suffix.lower() in (".opus", ".ogg"):
        raw = p.read_bytes()
        packaged = wrap_raw_opus(raw)
        tmp = tempfile.NamedTemporaryFile(suffix=".ogg.opus", delete=False)
        tmp.close()
        Path(tmp.name).write_bytes(packaged)
        log.info("裸 Opus 已包装为 Ogg Opus：%d 分包（%.1fs）",
                 len(raw) // 40, len(raw) / 40 * 0.02)
        p = Path(tmp.name)

    exe = find_ffmpeg(ffmpeg_dir)
    audio: Optional[np.ndarray] = None
    if exe:
        try:
            audio = _decode_with_ffmpeg(exe, p)
        except AudioError:
            raise
        except subprocess.TimeoutExpired:
            raise AudioError("音频解码超时", 408, "decode_timeout")
        except Exception as exc:  # noqa: BLE001 - 回退 soundfile
            log.warning("ffmpeg 解码异常（%s），尝试 soundfile", exc)

    if audio is None:
        try:
            import soundfile as sf
            audio, sr = sf.read(str(p), dtype="float32", always_2d=False)
            if audio.ndim > 1:
                audio = audio.mean(axis=1)
            audio = _resample_linear(np.asarray(audio, dtype=np.float32), sr)
        except AudioError:
            raise
        except Exception as exc:  # noqa: BLE001
            raise AudioError(
                "无法解码该文件（不是受支持的音频，或文件已损坏）：%s" % exc,
                415, "decode_failed")

    if audio is None or audio.size == 0:
        raise AudioError("音频解码后为空", 400, "empty_audio")
    return audio


def _apply_gain(audio: np.ndarray) -> Tuple[np.ndarray, float]:
    """峰值归一化到 0.9（与桌面端 auto 增益一致），返回 (音频, 实际增益)。"""
    peak = float(np.max(np.abs(audio))) if audio.size else 0.0
    if peak < SILENCE_PEAK:
        return audio, 1.0
    if peak >= 0.9:
        return audio, 1.0
    gain = 0.9 / peak
    return (audio * gain).astype(np.float32), gain


# --------------------------------------------------------------------------- #
# 推理引擎
# --------------------------------------------------------------------------- #
class AsrEngine:
    """持有 SenseVoiceSmall + FSMN-VAD，串行推理。"""

    def __init__(self, cfg: Dict[str, Any]) -> None:
        self.cfg = cfg
        self.asr = None
        self.vad = None
        self.cache_dir: Optional[str] = None
        self.manifest: Optional[Dict[str, Any]] = None
        self.load_sec: Optional[float] = None
        self.load_error: Optional[str] = None
        self._infer_lock = threading.Lock()
        self._load_lock = threading.Lock()

    # -- 加载 -------------------------------------------------------------- #
    @property
    def loaded(self) -> bool:
        return self.asr is not None and self.vad is not None

    def ensure_loaded(self) -> None:
        if self.loaded or self.load_error:
            return
        with self._load_lock:
            if self.loaded or self.load_error:
                return
            t0 = time.time()
            try:
                from model_store import ensure_models, repo_local_dir
                manifest = ensure_models(
                    self.cfg.get("model_cache_dir") or None,
                    log_fn=lambda m: log.info("%s", m))
                self.manifest = manifest
                self.cache_dir = manifest["cache_dir"]
                from funasr_onnx import SenseVoiceSmall, Fsmn_vad
                sv_dir = repo_local_dir(self.cache_dir,
                                        "danieldong/sensevoice-small-onnx-quant")
                vad_dir = repo_local_dir(self.cache_dir,
                                         "iic/speech_fsmn_vad_zh-cn-16k-common-onnx")
                threads = int(self.cfg.get("intra_op_num_threads") or 8)
                log.info("加载 SenseVoiceSmall（%s，threads=%d）…", sv_dir, threads)
                self.asr = SenseVoiceSmall(str(sv_dir), batch_size=1, quantize=True,
                                           device_id=-1, intra_op_num_threads=threads)
                log.info("加载 FSMN-VAD（%s）…", vad_dir)
                self.vad = Fsmn_vad(str(vad_dir), batch_size=1, quantize=True,
                                    device_id=-1, intra_op_num_threads=min(4, threads))
                self.load_sec = round(time.time() - t0, 2)
                log.info("模型加载完成：%.2fs（缓存目录 %s）", self.load_sec, self.cache_dir)
            except Exception as exc:  # noqa: BLE001 - 启动失败也要能提供 /health
                self.load_error = "%s: %s" % (type(exc).__name__, exc)
                log.error("模型加载失败：%s", self.load_error)
                log.debug("%s", traceback.format_exc())

    # -- 分块计划 ---------------------------------------------------------- #
    def _vad_segments(self, audio: np.ndarray) -> List[Tuple[int, int]]:
        """返回 [(start_ms, end_ms), ...]；VAD 异常/无语音返回 []。"""
        try:
            result = self.vad(audio)
        except Exception as exc:  # noqa: BLE001
            log.warning("VAD 调用异常，退回固定窗口：%s", exc)
            return []
        segments: Any = None
        if isinstance(result, list) and result and isinstance(result[0], list):
            segments = result[0]
        if not isinstance(segments, list):
            return []
        out: List[Tuple[int, int]] = []
        for seg in segments:
            try:
                start, end = int(seg[0]), int(seg[1])
            except (TypeError, ValueError, IndexError):
                continue
            if end > start:
                out.append((start, end))
        return out

    def _plan_chunks(self, audio: np.ndarray, duration: float
                     ) -> Tuple[List[Tuple[int, int]], str, List[Tuple[int, int]]]:
        """返回 ([(start_ms,end_ms)...], 策略名, 原始 VAD 段)。"""
        total_ms = int(duration * 1000)
        if duration <= WHOLE_FILE_MAX_SEC:
            return [(0, total_ms)], "whole", []

        raw_segments = self._vad_segments(audio)
        speech_ms = sum(e - s for s, e in raw_segments)
        coverage = speech_ms / max(total_ms, 1)
        if raw_segments and coverage >= MIN_VAD_COVERAGE:
            chunks: List[Tuple[int, int]] = []
            max_ms = int(MAX_CHUNK_SEC * 1000)
            for s, e in raw_segments:
                s = max(0, s - VAD_PAD_MS)
                e = min(total_ms, e + VAD_PAD_MS)
                while e - s > max_ms:  # 超长语音段再切
                    chunks.append((s, s + max_ms))
                    s += max_ms
                if e > s:
                    chunks.append((s, e))
            return chunks, "vad", raw_segments

        # VAD 不可信（无语音段或覆盖率过低）→ 固定窗口，保证不丢内容
        max_ms = int(MAX_CHUNK_SEC * 1000)
        chunks = [(s, min(total_ms, s + max_ms))
                  for s in range(0, total_ms, max_ms)]
        return chunks, "fixed", raw_segments

    # -- 识别 -------------------------------------------------------------- #
    def transcribe(self, audio: np.ndarray, language: str = "auto"
                   ) -> Dict[str, Any]:
        """整段音频识别，返回 {text, duration, elapsed, strategy, rtf, ...}。"""
        if self.load_error:
            raise AudioError("模型未加载成功：%s" % self.load_error,
                             status=503, code="model_unavailable")
        if not self.loaded:
            raise AudioError("模型尚未加载完成，请稍后重试", status=503,
                             code="model_loading")

        duration = len(audio) / float(SAMPLE_RATE)
        if duration < MIN_DURATION_SEC:
            raise AudioError("音频太短（%.2fs），至少需要 %.1fs" % (duration, MIN_DURATION_SEC),
                             400, "audio_too_short")
        if duration > float(self.cfg.get("max_duration_sec") or 1800):
            raise AudioError("音频超过单请求上限 %ss" %
                             self.cfg.get("max_duration_sec"), 413, "audio_too_long")
        peak = float(np.max(np.abs(audio))) if audio.size else 0.0
        if peak < SILENCE_PEAK:
            raise AudioError("音频是静音，未检测到人声", 422, "no_speech")

        gain = 1.0
        if self.cfg.get("auto_gain", True):
            audio, gain = _apply_gain(audio)

        textnorm = str(self.cfg.get("textnorm") or "withitn")
        t0 = time.time()
        with self._infer_lock:  # CPU 推理串行，避免线程争抢
            chunks, strategy, vad_raw = self._plan_chunks(audio, duration)
            texts = self._run_chunks(audio, chunks, language, textnorm)
            # 兜底：VAD 切出来的块全都没识别出内容时，按固定窗口再试一次
            if not texts and strategy == "vad":
                log.info("VAD 分块未识别到内容，退回固定窗口重试")
                total_ms = int(duration * 1000)
                max_ms = int(MAX_CHUNK_SEC * 1000)
                chunks = [(s, min(total_ms, s + max_ms))
                          for s in range(0, total_ms, max_ms)]
                strategy = "fixed_retry"
                texts = self._run_chunks(audio, chunks, language, textnorm)
            text = _join_texts(texts)
            elapsed = time.time() - t0

        if not text:
            raise AudioError("未识别到语音内容（可能是静音或纯噪声）", 422,
                             "no_speech")
        speech_ms = sum(e - s for s, e in vad_raw)
        return {
            "text": text,
            "duration": round(duration, 3),
            "elapsed": round(elapsed, 3),
            "rtf": round(elapsed / duration, 4) if duration else None,
            "strategy": strategy,
            "chunks": len(chunks),
            "gain": round(gain, 2),
            "language": language,
            "vad_segments": len(vad_raw),
            "vad_coverage": round(speech_ms / max(int(duration * 1000), 1), 3),
            "has_speech": bool(text),
        }

    def _run_chunks(self, audio: np.ndarray, chunks: List[Tuple[int, int]],
                    language: str, textnorm: str) -> List[str]:
        texts: List[str] = []
        for idx, (s_ms, e_ms) in enumerate(chunks):
            seg = audio[int(s_ms * SAMPLE_RATE / 1000):
                        int(e_ms * SAMPLE_RATE / 1000)]
            if seg.size == 0:
                continue
            try:
                out = self.asr(seg, language=language, textnorm=textnorm)
            except Exception as exc:  # noqa: BLE001 - 单块失败不影响整体
                log.warning("第 %d/%d 块识别失败（%s），跳过", idx + 1,
                            len(chunks), exc)
                continue
            piece = _clean_text(out[0] if out else "")
            if piece:
                texts.append(piece)
        return texts


def _clean_text(text: str) -> str:
    """去掉 SenseVoice 的 <|zh|><|NEUTRAL|> 等 tag，压缩空白。"""
    text = re.sub(r"<\|[^>]+\|>", "", str(text or ""))
    return re.sub(r"\s+", " ", text).strip()


_CJK = re.compile(r"[\u3000-\u303f\u3400-\u4dbf\u4e00-\u9fff\uff00-\uffef]")


def _join_texts(parts: List[str]) -> str:
    """中文直接相连，英文/数字之间补空格。"""
    out = ""
    for part in parts:
        part = part.strip()
        if not part:
            continue
        if out and not (_CJK.search(out[-1]) or _CJK.search(part[0])):
            out += " "
        out += part
    return out


# --------------------------------------------------------------------------- #
# FastAPI 应用
# --------------------------------------------------------------------------- #
def _error(status: int, message: str, code: str = "") -> Any:
    body: Dict[str, Any] = {"error": {"message": message}}
    if code:
        body["error"]["code"] = code
    body["error"]["type"] = "invalid_request_error" if status < 500 else "server_error"
    return JSONResponse(status_code=status, content=body)


def create_app(cfg: Dict[str, Any]) -> Any:
    engine = AsrEngine(cfg)
    app = FastAPI(title="local-asr", version=VERSION,
                  description="本地离线语音转文字服务（SenseVoiceSmall + FSMN-VAD，CPU）")
    app.state.engine = engine
    app.state.cfg = cfg

    loop_holder: Dict[str, Any] = {}
    executor = ThreadPoolExecutor(max_workers=max(1, int(cfg.get("max_concurrency") or 2)),
                                  thread_name_prefix="asr-infer")

    @app.on_event("startup")
    def _startup() -> None:  # 同步加载：端口可用时 /health 就是 loaded:true
        loop_holder["loop"] = asyncio.get_running_loop()
        log.info("=" * 62)
        log.info("local-asr %s · %s（%s）· 端口 %s", VERSION, MODEL_NAME, DEVICE,
                 cfg.get("port"))
        engine.ensure_loaded()
        if engine.loaded:
            log.info("服务就绪：http://%s:%s  健康检查 /health", cfg.get("host"),
                     cfg.get("port"))
        else:
            log.error("服务已启动但模型不可用，/health 会返回 ok:false：%s",
                      engine.load_error)
        log.info("=" * 62)

    @app.on_event("shutdown")
    def _shutdown() -> None:
        executor.shutdown(wait=False, cancel_futures=True)

    # 统一结构化错误（避免 FastAPI 默认 {"detail": ...}）
    @app.exception_handler(StarletteHTTPException)
    async def _http_exc(_request: Request, exc: StarletteHTTPException) -> Any:
        return _error(exc.status_code, str(exc.detail), "http_error")

    try:
        from fastapi.exceptions import RequestValidationError

        @app.exception_handler(RequestValidationError)
        async def _validation_exc(_request: Request, exc: RequestValidationError) -> Any:
            return _error(400, "请求参数不合法：%s" % json.dumps(
                exc.errors(), ensure_ascii=False, default=str)[:500], "bad_request")
    except ImportError:  # pragma: no cover
        pass

    def _auth_error(request: Request) -> Optional[Any]:
        token = str(cfg.get("token") or "")
        if not token:
            return None
        given = request.headers.get("x-asr-token") or ""
        if not given:
            auth = request.headers.get("authorization") or ""
            if auth.lower().startswith("bearer "):
                given = auth[7:].strip()
        if given != token:
            return _error(401, "缺少或错误的 X-ASR-Token 头", "unauthorized")
        return None

    @app.get("/health")
    def health() -> Any:
        body: Dict[str, Any] = {
            "ok": bool(engine.loaded),
            "engine": ENGINE,
            "model": MODEL_NAME,
            "device": DEVICE,
            "loaded": bool(engine.loaded),
            "version": VERSION,
            "queue": metrics.snapshot()["queue"],
        }
        if engine.load_error:
            body["error"] = engine.load_error
        if engine.load_sec is not None:
            body["load_sec"] = engine.load_sec
        return body

    @app.get("/metrics")
    def get_metrics() -> Any:
        return metrics.snapshot()

    @app.get("/")
    def index() -> Any:
        return {
            "service": "local-asr",
            "version": VERSION,
            "engine": ENGINE,
            "model": MODEL_NAME,
            "endpoints": ["/health", "/metrics", "POST /v1/audio/transcriptions"],
            "loaded": bool(engine.loaded),
            "load_sec": engine.load_sec,
            "cache_dir": engine.cache_dir,
            "docs": "/docs",
        }

    # ---- 主接口 ----------------------------------------------------------- #
    @app.post("/v1/audio/transcriptions")
    async def transcriptions(
        request: Request,
        file: Optional[UploadFile] = File(None),
        model: Optional[str] = Form(None),
        language: Optional[str] = Form(None),
        response_format: Optional[str] = Form(None),
        prompt: Optional[str] = Form(None),
        temperature: Optional[str] = Form(None),
    ) -> Any:
        denied = _auth_error(request)
        if denied is not None:
            return denied

        if file is None:
            # 有些客户端把文件放在 "audio" 字段，宽松兼容
            form = None
            try:
                form = await request.form()
            except Exception:  # noqa: BLE001
                form = None
            if form:
                for key in ("audio", "upload", "data"):
                    cand = form.get(key)
                    if cand is not None and hasattr(cand, "read"):
                        file = cand  # type: ignore[assignment]
                        break
            if file is None:
                return _error(400, "缺少 file 字段（multipart/form-data 音频文件）",
                              "missing_file")

        language = (language or "auto").strip().lower()
        if language in ("zh-cn", "zh_cn", "cmn", "mandarin"):
            language = "zh"
        if language not in ("auto", "zh", "en", "yue", "ja", "ko"):
            return _error(400, "不支持的 language=%r，可选：auto/zh/en/yue/ja/ko"
                          % language, "bad_language")
        fmt = (response_format or "json").strip().lower()
        if fmt not in ("json", "text", "verbose_json"):
            return _error(400, "不支持的 response_format=%r，可选：json/text/verbose_json"
                          % fmt, "bad_response_format")
        if model is not None and model.strip() and model.strip().lower() not in (
                MODEL_NAME.lower(), "sensevoice", "sensevoice-small", "default"):
            log.info("忽略不匹配的 model=%r（固定使用 %s）", model, MODEL_NAME)

        metrics.begin()
        t_start = time.time()
        tmp_path: Optional[Path] = None
        duration: Optional[float] = None
        try:
            max_bytes = int(float(cfg.get("max_upload_mb") or 300) * 1048576)
            suffix = Path(file.filename or "audio.wav").suffix or ".wav"
            if len(suffix) > 10:
                suffix = ".bin"
            tmp = tempfile.NamedTemporaryFile(suffix=suffix, delete=False)
            tmp_path = Path(tmp.name)
            written = 0
            while True:
                block = await file.read(1024 * 1024)
                if not block:
                    break
                written += len(block)
                if written > max_bytes:
                    raise AudioError("上传文件超过上限 %.0f MB"
                                     % (max_bytes / 1048576), 413, "file_too_large")
                tmp.write(block)
            tmp.close()
            if written == 0:
                raise AudioError("上传的音频文件是空的", 400, "empty_file")

            audio = decode_audio(tmp_path, cfg.get("ffmpeg_dir"))
            duration = len(audio) / float(SAMPLE_RATE)

            timeout = float(cfg.get("request_timeout_sec") or 900)
            loop = loop_holder.get("loop") or asyncio.get_running_loop()
            fut = loop.run_in_executor(
                executor, lambda: engine.transcribe(audio, language=language))
            try:
                result = await asyncio.wait_for(fut, timeout=timeout)
            except asyncio.TimeoutError:
                raise AudioError("转写超时（>%.0fs）" % timeout, 504, "timeout")

            elapsed = time.time() - t_start
            metrics.end(True, duration, elapsed)
            log.info("转写成功：%.2fs 音频 / %.2fs 耗时（RTF %.3f，策略 %s，%d 块）",
                     duration, elapsed, (elapsed / duration) if duration else 0,
                     result["strategy"], result["chunks"])
            if fmt == "text":
                return PlainTextResponse(result["text"])
            if fmt == "verbose_json":
                return {
                    "text": result["text"],
                    "duration": result["duration"],
                    "language": result["language"],
                    "strategy": result["strategy"],
                    "chunks": result["chunks"],
                    "elapsed": result["elapsed"],
                    "rtf": result["rtf"],
                }
            # 默认 json：text 在前保持 OpenAI 兼容；额外字段供两端展示/追溯
            # （桌面端 .meta.json 的 model/耗时、安卓结果卡片的模型/引擎/耗时）。
            return {
                "text": result["text"],
                "model": MODEL_NAME,
                "engine": ENGINE,
                "device": DEVICE,
                "duration": result["duration"],
                "duration_ms": int(round(result["duration"] * 1000)),
                "elapsed": result["elapsed"],
                "elapsed_ms": int(round(result["elapsed"] * 1000)),
                "rtf": result["rtf"],
                "language": result["language"],
            }
        except AudioError as exc:
            metrics.end(False, duration, time.time() - t_start)
            log.warning("请求失败（%d %s）：%s", exc.status, exc.code, exc.message)
            return _error(exc.status, exc.message, exc.code)
        except (asyncio.CancelledError,):
            metrics.end(False, duration, time.time() - t_start)
            raise
        except Exception as exc:  # noqa: BLE001 - 兜底，绝不让进程挂
            metrics.end(False, duration, time.time() - t_start)
            log.error("未预期异常：%s\n%s", exc, traceback.format_exc())
            return _error(500, "内部错误：%s: %s" % (type(exc).__name__, exc),
                          "internal_error")
        finally:
            if tmp_path is not None:
                try:
                    tmp_path.unlink()
                except OSError:
                    pass

    return app


# --------------------------------------------------------------------------- #
# 入口
# --------------------------------------------------------------------------- #
def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        description="本地离线语音转文字服务（SenseVoiceSmall ONNX + FSMN-VAD）")
    p.add_argument("--config", default=None, help="配置文件路径（默认 ./config.json）")
    p.add_argument("--host", default=None, help="监听地址（默认 127.0.0.1）")
    p.add_argument("--port", type=int, default=None, help="端口（默认 18080）")
    p.add_argument("--token", default=None, help="设置 X-ASR-Token 访问令牌")
    p.add_argument("--cache-dir", default=None, help="模型缓存目录")
    p.add_argument("--threads", type=int, default=None, help="ONNX 推理线程数")
    p.add_argument("--textnorm", default=None, choices=["withitn", "woitn"],
                   help="文本规范化：withitn=带标点数字（默认），woitn=纯文本")
    p.add_argument("--no-gain", action="store_true", help="关闭峰值归一化")
    p.add_argument("--max-upload-mb", type=int, default=None,
                   help="单请求上传大小上限（MB，默认 300）")
    p.add_argument("--max-duration-sec", type=int, default=None,
                   help="单请求音频时长上限（秒，默认 1800）")
    p.add_argument("--log-level", default=None, help="DEBUG/INFO/WARNING/ERROR")
    return p


def main(argv: Optional[List[str]] = None) -> int:
    args = build_parser().parse_args(argv)
    cfg = load_config(Path(args.config) if args.config else None)
    for key, val in (("host", args.host), ("port", args.port), ("token", args.token),
                     ("model_cache_dir", args.cache_dir),
                     ("intra_op_num_threads", args.threads),
                     ("max_upload_mb", args.max_upload_mb),
                     ("max_duration_sec", args.max_duration_sec),
                     ("textnorm", args.textnorm), ("log_level", args.log_level)):
        if val is not None:
            cfg[key] = val
    if args.no_gain:
        cfg["auto_gain"] = False
    setup_logging(cfg.get("log_level") or "INFO")

    host = str(cfg.get("host") or "127.0.0.1")
    port = int(cfg.get("port") or 18080)
    if host not in ("127.0.0.1", "localhost", "::1") and not cfg.get("token"):
        log.warning("⚠ 正在对非本机地址 %s 开放服务且未设置 token："
                    "同一局域网内任何人都能调用本机转写接口。", host)

    find_ffmpeg(cfg.get("ffmpeg_dir"))
    app = create_app(cfg)

    import uvicorn
    uvicorn.run(app, host=host, port=port,
                log_level=str(cfg.get("log_level") or "INFO").lower(),
                access_log=False)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(0)
