"""USB 录音卡自动导入流水线（Windows 可移动磁盘）。

功能：
    1. 轮询可移动磁盘（纯 ctypes，本地 WMI 可能拒绝访问，故不使用 WMI）；
    2. 识别录音卡（盘根有 ``record/`` 目录或盘根有录音文件）；
    3. 枚举录音文件，按 basename 分组（同名的 wav + opus + ... 视为一条）；
    4. 复制到本地下载目录（默认 ``<output_dir>/YYYY-MM-DD/``），
       先写 ``.part`` → 大小 + SHA-256 校验 → ``os.replace`` 原子改名；
    5. 校验通过后自动删除卡上源文件（可关闭），删除失败明确记录；
    6. 导入完成后调用本地 ASR HTTP 服务转写，写同目录同名 ``.txt``
       （以及 ``.meta.json`` 和向后兼容的 ``.transcript.json``）；
    7. ASR 不可用时任务落 ``pending`` 队列，指数退避重试；可选回退到
       进程内 ``recorder.asr``；空文本记为 ``empty_result``，不生成空 txt。

设计要点：
    * 本模块不依赖 FastAPI/httpx/psutil/watchdog，只用标准库，便于打包；
    * Windows 相关代码全部隔离在函数内（非 Windows 导入不会崩溃）；
    * 后台线程只有两个（轮询 + 转写），``stop()`` 可安全退出；
    * 所有状态都通过 ``threading.RLock`` 保护，可被 Web 线程读取；
    * 流水线核心函数（扫描/分组/复制校验/删除/转写）都是模块级函数，
      便于单测直接调用，不依赖后台线程。
"""

import errno
import json
import logging
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import uuid
import wave
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Callable, Dict, List, Optional, Sequence, Tuple

from .transcripts import (transcript_lock, write_transcript,
                          write_transcript_failure)

logger = logging.getLogger(__name__)

#: 视为“录音”的扩展名（小写、带点）。同一 basename 的多个文件为一组。
AUDIO_EXTS = (".wav", ".opus", ".mp3", ".m4a", ".flac", ".ogg", ".amr")

#: 录音卡上的录音目录名（卡根下）。
CARD_RECORD_DIR = "record"

#: 枚举时要忽略的目录/文件。
_IGNORE_NAMES = {"system volume information", "$recycle.bin", "recycler",
                 "lost+found", ".trashes", ".spotlight-v100", ".fseventsd"}

#: Windows 文件名非法字符（与 web.py 现有约定保持一致）。
_ILLEGAL_CHARS = re.compile(r'[\\/:*?"<>|\x00-\x1f]')


# ============================================================================
# 配置
# ============================================================================


@dataclass
class UsbConfig:
    """USB 自动导入配置。持久化在 ``<output_dir>/.usb_config.json``。"""

    #: 插入录音卡后自动导入
    enabled: bool = True
    #: 安全模式：只导入/转写，永不删除卡上文件（优先级高于 auto_delete）
    dry_run: bool = False
    #: 校验通过后自动删除卡上源文件
    auto_delete: bool = True
    #: 导入成功后自动调用本地 ASR 转写
    auto_transcribe: bool = True
    #: 本地 ASR 服务地址（POST {asr_base_url}/v1/audio/transcriptions）
    asr_base_url: str = "http://127.0.0.1:18080"
    #: 可选访问令牌（X-ASR-Token）；只持久化在本机配置，API 不返回明文
    asr_token: str = ""
    #: ASR 单次请求超时（秒）
    asr_timeout: float = 120.0
    #: 轮询间隔（秒）
    poll_interval: float = 30.0
    #: 测试/无卡环境：把该普通目录当作“录音卡根目录”监视（空 = 用真实可移动盘）
    watch_dir: str = ""
    #: 是否按日期归档到子目录（关闭则直接放 output_dir 根）
    archive_by_date: bool = True
    #: 日期子目录格式（沿用现有应用的 YYYY-MM-DD 约定）
    archive_dir_format: str = "%Y-%m-%d"
    #: ASR 不可用时回退到进程内 recorder.asr（首次会加载/下载模型，较慢）
    fallback_local_asr: bool = False
    #: 转写失败最大重试次数（指数退避）
    max_retries: int = 6
    #: 重试基础延迟（秒），第 n 次延迟 = base * 2^(n-1)，封顶 retry_max_delay
    retry_base_delay: float = 2.0
    retry_max_delay: float = 300.0
    #: 历史记录保留条数
    history_limit: int = 200

    # ---------------------------------------------------------------- 序列化

    def as_dict(self) -> dict:
        return asdict(self)

    @property
    def can_delete(self) -> bool:
        """是否允许删除卡上文件：auto_delete 开启且未处于安全模式。"""
        return bool(self.auto_delete) and not bool(self.dry_run)

    def as_safe_dict(self) -> dict:
        """给前端用的配置：隐藏令牌明文，只暴露是否已配置。"""
        data = asdict(self)
        data["asr_token_configured"] = bool(data.pop("asr_token", ""))
        data["asr_token"] = ""
        return data

    @classmethod
    def from_dict(cls, raw: dict) -> "UsbConfig":
        """宽松解析：未知字段忽略，类型错误回落默认值，数值做范围钳制。"""
        cfg = cls()
        if not isinstance(raw, dict):
            return cfg

        def _bool(key, default):
            v = raw.get(key, default)
            if isinstance(v, bool):
                return v
            if isinstance(v, (int, float)):
                return bool(v)
            if isinstance(v, str):
                s = v.strip().lower()
                if s in ("1", "true", "yes", "on"):
                    return True
                if s in ("0", "false", "no", "off", ""):
                    return False
            return default

        def _num(key, default, lo, hi, cast=float):
            try:
                v = cast(raw.get(key, default))
            except (TypeError, ValueError):
                return default
            if v != v or v in (float("inf"), float("-inf")):  # NaN/inf
                return default
            return max(lo, min(hi, v))

        cfg.enabled = _bool("enabled", cfg.enabled)
        cfg.dry_run = _bool("dry_run", cfg.dry_run)
        cfg.auto_delete = _bool("auto_delete", cfg.auto_delete)
        cfg.auto_transcribe = _bool("auto_transcribe", cfg.auto_transcribe)
        cfg.archive_by_date = _bool("archive_by_date", cfg.archive_by_date)
        cfg.fallback_local_asr = _bool("fallback_local_asr",
                                       cfg.fallback_local_asr)

        base = str(raw.get("asr_base_url") or cfg.asr_base_url).strip()
        base = base.rstrip("/")
        if not re.match(r"^https?://[^/\s]+", base):
            base = cls.asr_base_url
        cfg.asr_base_url = base
        raw_token = str(raw.get("asr_token") or "").strip()
        # 请求头不允许 CR/LF；异常配置直接丢弃令牌，避免头注入。
        if "\r" in raw_token or "\n" in raw_token:
            raw_token = ""
        cfg.asr_token = raw_token[:4096]
        cfg.asr_timeout = _num("asr_timeout", cfg.asr_timeout, 1.0, 3600.0)
        cfg.poll_interval = _num("poll_interval", cfg.poll_interval, 0.5, 3600.0)
        cfg.max_retries = int(_num("max_retries", cfg.max_retries, 0, 20, int))
        cfg.retry_base_delay = _num("retry_base_delay",
                                    cfg.retry_base_delay, 0.2, 3600.0)
        cfg.retry_max_delay = _num("retry_max_delay",
                                   cfg.retry_max_delay, 1.0, 86400.0)
        cfg.history_limit = int(_num("history_limit", cfg.history_limit,
                                     20, 2000, int))
        watch = raw.get("watch_dir")
        if isinstance(watch, str) and watch.strip():
            cfg.watch_dir = os.path.expandvars(os.path.expanduser(watch.strip()))
        fmt = str(raw.get("archive_dir_format") or cfg.archive_dir_format)
        # 只允许简单 strftime 格式，避免路径穿越
        if not re.match(r"^[%A-Za-z0-9_\-]{3,40}$", fmt):
            fmt = cls.archive_dir_format
        cfg.archive_dir_format = fmt
        return cfg


def config_path(output_dir: Path) -> Path:
    return Path(output_dir) / ".usb_config.json"


def load_config(output_dir: Path) -> UsbConfig:
    """读取 USB 配置。

    * 用 ``utf-8-sig`` 读取：兼容 Windows 记事本/PowerShell 写出的 UTF-8 BOM；
    * 配置存在但解析失败时，**绝不回落到会删卡的默认值**：返回安全默认配置
      （enabled/auto_delete/auto_transcribe 全部关闭）并记 ERROR，等待用户
      在界面上重新保存配置。这是防止“配置损坏 → 默默删光录音卡”的关键保护。
    """
    p = config_path(output_dir)
    if not p.is_file():
        return UsbConfig()
    try:
        raw = json.loads(p.read_text(encoding="utf-8-sig"))
        if not isinstance(raw, dict):
            raise ValueError("配置 JSON 不是对象")
        return UsbConfig.from_dict(raw)
    except Exception as exc:
        logger.error("读取 USB 配置失败（已改用安全默认值：不自动导入/删除/"
                     "转写，安全模式开启，请到界面重新保存配置）：%s", exc)
        return UsbConfig(enabled=False, auto_delete=False,
                         auto_transcribe=False, dry_run=True)


def save_config(output_dir: Path, cfg: UsbConfig) -> None:
    output_dir = Path(output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    _atomic_write_text(config_path(output_dir),
                       json.dumps(cfg.as_dict(), ensure_ascii=False, indent=2))


# ============================================================================
# 通用小工具
# ============================================================================


def _atomic_write_text(path: Path, text: str) -> None:
    """原子写文本：每次使用唯一临时文件 + os.replace（同目录）。"""
    path = Path(path)
    fd, tmp_name = tempfile.mkstemp(
        prefix=f".{path.name}.", suffix=".tmp", dir=str(path.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(text)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp_name, path)
    except BaseException:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def sanitize_filename(name: str, max_stem_len: int = 180) -> str:
    """把任意文件名清洗为 Windows 合法名字（保留中文/空格）。

    * 去掉非法字符；去掉尾部的点/空格（Windows 不允许）；
    * 处理 CON/PRN/AUX/NUL/COM1..9/LPT1..9 保留名；
    * 过长时截断 stem，保留扩展名。
    """
    name = (name or "").strip()
    if not name:
        return "unnamed"
    name = _ILLEGAL_CHARS.sub("_", name)
    stem, dot, ext = name.rpartition(".")
    if not dot:          # 没有扩展名
        stem, ext = name, ""
    stem = stem.rstrip(". ") or "unnamed"
    if len(stem) > max_stem_len:
        stem = stem[:max_stem_len]
    reserved = {"con", "prn", "aux", "nul"}
    reserved |= {f"com{i}" for i in range(1, 10)}
    reserved |= {f"lpt{i}" for i in range(1, 10)}
    if stem.lower() in reserved:
        stem = "_" + stem
    return f"{stem}.{ext}" if ext else stem


def sha256_file(path: Path, chunk_size: int = 1024 * 1024,
                stop_event: Optional[threading.Event] = None) -> str:
    """流式计算 SHA-256（大文件不占内存）。"""
    import hashlib
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            if stop_event is not None and stop_event.is_set():
                raise InterruptedError("操作已被取消")
            chunk = f.read(chunk_size)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def wav_duration(path: Path) -> Optional[float]:
    """读 WAV 头拿时长；失败返回 None（不抛异常）。"""
    try:
        with wave.open(str(path), "rb") as w:
            rate = w.getframerate()
            if not rate:
                return None
            return round(w.getnframes() / float(rate), 3)
    except Exception:
        return None


def _fmt_size(n: int) -> str:
    if n >= 1024 ** 3:
        return f"{n / 1024 ** 3:.2f} GB"
    if n >= 1024 ** 2:
        return f"{n / 1024 ** 2:.1f} MB"
    if n >= 1024:
        return f"{n / 1024:.1f} KB"
    return f"{n} B"


# ============================================================================
# 可移动磁盘枚举（Windows 隔离实现）
# ============================================================================


def is_supported() -> bool:
    """当前平台是否支持自动检测可移动磁盘（仅 Windows 实现真实检测）。"""
    return sys.platform.startswith("win")


def list_removable_drives() -> List[Path]:
    """返回当前插入的可移动磁盘根路径（如 ``[WindowsPath('E:/')]``）。

    仅 Windows 有实现；其他平台返回空列表（可注入 drive_provider 测试）。
    不使用 WMI / PowerShell，避免本机 WMI 拒绝访问与外部进程开销。
    """
    if not sys.platform.startswith("win"):
        return []
    try:
        import ctypes
        from ctypes import wintypes

        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.GetLogicalDrives.argtypes = ()
        kernel32.GetLogicalDrives.restype = wintypes.DWORD
        kernel32.GetDriveTypeW.argtypes = (wintypes.LPCWSTR,)
        kernel32.GetDriveTypeW.restype = wintypes.UINT

        mask = int(kernel32.GetLogicalDrives())
        drives: List[Path] = []
        for i in range(26):
            if not (mask & (1 << i)):
                continue
            root = f"{chr(ord('A') + i)}:\\"
            # DRIVE_REMOVABLE == 2
            if kernel32.GetDriveTypeW(root) == 2:
                drives.append(Path(root))
        return drives
    except Exception as exc:  # 防御：任何 API 异常都不应影响主程序
        logger.debug("枚举可移动磁盘失败：%s", exc)
        return []


def drive_volume_label(root: Path) -> Optional[str]:
    """读卷标（用于状态展示）；失败返回 None。仅 Windows。"""
    if not sys.platform.startswith("win"):
        return None
    try:
        import ctypes
        from ctypes import wintypes

        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.GetVolumeInformationW.argtypes = (
            wintypes.LPCWSTR, wintypes.LPWSTR, wintypes.DWORD,
            ctypes.POINTER(wintypes.DWORD), ctypes.POINTER(wintypes.DWORD),
            ctypes.POINTER(wintypes.DWORD), wintypes.LPWSTR, wintypes.DWORD)
        kernel32.GetVolumeInformationW.restype = wintypes.BOOL
        buf = ctypes.create_unicode_buffer(261)
        ok = kernel32.GetVolumeInformationW(str(root), buf, 261, None, None,
                                            None, None, 0)
        return buf.value or None if ok else None
    except Exception:
        return None


# ============================================================================
# 录音卡识别与枚举
# ============================================================================


@dataclass
class CardRecording:
    """卡上的一条录音：同一 basename 的所有文件。"""

    stem: str              # 不含扩展名的 basename
    files: List[Path]      # 实际存在的文件（wav/opus/...）
    rel_dir: str = ""      # 相对于卡上录音目录的子目录（一般为空）

    @property
    def primary(self) -> Path:
        """首选转写文件：wav > flac > m4a > mp3 > opus（PCM 最好）。"""
        order = {".wav": 0, ".flac": 1, ".m4a": 2, ".mp3": 3, ".ogg": 4,
                 ".amr": 5, ".opus": 6}
        return sorted(self.files,
                      key=lambda p: order.get(p.suffix.lower(), 99))[0]

    @property
    def total_size(self) -> int:
        total = 0
        for p in self.files:
            try:
                total += p.stat().st_size
            except OSError:
                pass
        return total

    @property
    def mtime(self) -> float:
        try:
            return self.primary.stat().st_mtime
        except OSError:
            return 0.0

    def describe(self) -> dict:
        return {"stem": self.stem, "files": [p.name for p in self.files],
                "size": self.total_size, "mtime": int(self.mtime * 1000),
                "primary": self.primary.name}

    def quick_key(self) -> str:
        """廉价去重键：basename + 文件数 + 总大小 + 主文件 mtime。"""
        try:
            mtime_ns = self.primary.stat().st_mtime_ns
        except OSError:
            mtime_ns = 0
        return f"{self.stem}|{len(self.files)}|{self.total_size}|{mtime_ns}"


def is_recording_card(root: Path) -> bool:
    """判断一个盘根是否是“录音卡”。

    条件（任一）：存在 ``record/`` 目录；或盘根直接有录音文件。
    """
    try:
        root = Path(root)
        if (root / CARD_RECORD_DIR).is_dir():
            return True
        for entry in root.iterdir():
            if entry.is_file() and entry.suffix.lower() in AUDIO_EXTS:
                return True
    except OSError:
        return False
    return False


def card_media_root(root: Path) -> Path:
    """录音文件所在目录：优先 ``record/``，否则盘根。"""
    rec = Path(root) / CARD_RECORD_DIR
    try:
        if rec.is_dir():
            return rec
    except OSError:
        pass
    return Path(root)


def _is_ignored(entry: Path) -> bool:
    name = entry.name
    if name.lower() in _IGNORE_NAMES:
        return True
    if name.startswith("."):
        return True
    # Windows 临时/系统文件
    if name.lower().endswith((".tmp", ".part", ".sys", ".ini")):
        return name.lower() == "desktop.ini"
    return False


def enumerate_recordings(root: Path) -> List[CardRecording]:
    """枚举卡上录音并分组（同名 wav+opus 合并为一条）。

    扫描 ``record/`` 目录（存在时）或盘根，忽略 ``System Volume Information``、
    隐藏文件、``.part``/``.tmp`` 等临时文件。按文件所在相对目录分组，
    避免不同子目录同名文件被误合并。
    """
    media_root = card_media_root(root)
    groups: Dict[Tuple[str, str], List[Path]] = {}
    try:
        entries = list(media_root.iterdir())
    except OSError as exc:
        logger.warning("枚举录音目录失败 %s：%s", media_root, exc)
        return []
    for entry in entries:
        try:
            if not entry.is_file():
                continue
            if _is_ignored(entry):
                continue
            if entry.suffix.lower() not in AUDIO_EXTS:
                continue
            key = ("", entry.stem)
            groups.setdefault(key, []).append(entry)
        except OSError as exc:  # 拔卡/权限问题：跳过该文件，不整体失败
            logger.warning("读取卡上文件信息失败 %s：%s", entry, exc)
    recordings = [CardRecording(stem=stem, files=sorted(files),
                                rel_dir=rel_dir)
                  for (rel_dir, stem), files in groups.items()]
    recordings.sort(key=lambda r: (r.rel_dir, r.stem))
    return recordings


# ============================================================================
# 复制 + 校验
# ============================================================================


class ImportErrorBase(Exception):
    """导入相关错误的基类。"""


class VerifyError(ImportErrorBase):
    """复制后校验失败（大小或 SHA-256 不一致）。"""


class CopyInterrupted(ImportErrorBase):
    """复制中断（拔卡、IO 错误、取消）。``part_path`` 保留以便排查/续传。"""

    def __init__(self, message: str, part_path: Optional[Path] = None):
        super().__init__(message)
        self.part_path = part_path


def _unique_target(dst_dir: Path, filename: str,
                   src_sha256: Optional[str]) -> Tuple[Path, bool]:
    """为本地目标挑一个不冲突的名字。

    返回 ``(target, is_duplicate)``：
        * 目标不存在 → (target, False)
        * 目标存在且 SHA-256 与源一致 → (已有文件, True)（视为已导入过）
        * 目标存在但内容不同 → ``name(1).ext``、``name(2).ext`` …
    """
    name = sanitize_filename(filename)
    target = dst_dir / name
    if not target.exists():
        return target, False
    if src_sha256:
        try:
            if target.is_file() and sha256_file(target) == src_sha256:
                return target, True
        except OSError:
            pass
    stem, dot, ext = name.rpartition(".")
    if not dot:
        stem, ext = name, ""
    base = stem
    for i in range(1, 1000):
        cand = dst_dir / (f"{base}({i}).{ext}" if ext else f"{base}({i})")
        if not cand.exists():
            return cand, False
    raise ImportErrorBase("同名文件过多，无法生成唯一文件名")


def _resume_prefix_ok(part_path: Path, src_path: Path,
                      src_size: int) -> bool:
    """检查已有 ``.part`` 是否是源文件的前缀（用于拔卡后续传）。"""
    try:
        part_size = part_path.stat().st_size
        if part_size <= 0 or part_size > src_size:
            return False
        # 与源文件同样长度块比对 SHA-256
        import hashlib
        h_part = hashlib.sha256()
        with open(part_path, "rb") as f:
            while True:
                chunk = f.read(1024 * 1024)
                if not chunk:
                    break
                h_part.update(chunk)
        h_src = hashlib.sha256()
        with open(src_path, "rb") as f:
            remaining = part_size
            while remaining > 0:
                chunk = f.read(min(1024 * 1024, remaining))
                if not chunk:
                    return False
                h_src.update(chunk)
                remaining -= len(chunk)
        return h_part.hexdigest() == h_src.hexdigest()
    except OSError:
        return False


def copy_with_verify(src: Path, dst_dir: Path,
                     stop_event: Optional[threading.Event] = None,
                     progress_cb: Optional[Callable[[int, int], None]] = None,
                     allow_resume: bool = True
                     ) -> Tuple[Path, str, bool]:
    """把 ``src`` 复制到 ``dst_dir`` 并校验，返回 ``(target, sha256, 是否重复)``。

    流程：``src -> target.part``（流式复制并同时算源 SHA-256）→ 校验大小 →
    回读 ``.part`` 算 SHA-256 与源比对 → ``os.replace`` 原子改名。

    * 校验失败抛 :class:`VerifyError`，**不删除**源文件，保留 ``.part``；
    * 复制中断（拔卡/取消）抛 :class:`CopyInterrupted`，保留 ``.part``；
    * 目标已存在且 SHA-256 相同视为重复导入，返回 ``(已有文件, sha, True)``。
    """
    import hashlib

    src = Path(src)
    dst_dir = Path(dst_dir)
    src_size = src.stat().st_size
    # 先算源 SHA-256（顺带给出“重复导入”判定所需的值）
    h_src = hashlib.sha256()
    done = 0
    try:
        with open(src, "rb") as f:
            while True:
                if stop_event is not None and stop_event.is_set():
                    raise CopyInterrupted("导入已取消", None)
                chunk = f.read(1024 * 1024)
                if not chunk:
                    break
                h_src.update(chunk)
                done += len(chunk)
                if progress_cb:
                    progress_cb(done, src_size)
    except (OSError, IOError) as exc:
        raise CopyInterrupted(f"读取源文件失败：{exc}") from exc
    src_sha = h_src.hexdigest()

    dst_dir.mkdir(parents=True, exist_ok=True)
    target, duplicate = _unique_target(dst_dir, src.name, src_sha)
    if duplicate:
        return target, src_sha, True

    part = target.with_name(target.name + ".part")
    offset = 0
    if allow_resume and part.is_file() and _resume_prefix_ok(part, src, src_size):
        offset = part.stat().st_size
        logger.info("断点续传 %s：已有 %s", src.name, _fmt_size(offset))
    elif part.is_file():
        # 旧的无效 .part：重新开始（保留到新复制覆盖）
        offset = 0

    try:
        with open(src, "rb") as fsrc, open(part, "ab" if offset else "wb") as fdst:
            if offset:
                fsrc.seek(offset)
            copied = offset
            while True:
                if stop_event is not None and stop_event.is_set():
                    raise CopyInterrupted("导入已取消", part)
                chunk = fsrc.read(1024 * 1024)
                if not chunk:
                    break
                fdst.write(chunk)
                copied += len(chunk)
                if progress_cb:
                    progress_cb(copied, src_size)
            fdst.flush()
            os.fsync(fdst.fileno())
    except (OSError, IOError) as exc:
        raise CopyInterrupted(f"复制中断（可能已拔卡）：{exc}", part) from exc

    # ---- 校验 1：大小 ----
    try:
        part_size = part.stat().st_size
    except OSError as exc:
        raise CopyInterrupted(f"校验时无法读取临时文件：{exc}", part) from exc
    if part_size != src_size:
        raise VerifyError(f"大小不一致：源 {src_size} B，复制 {part_size} B")

    # ---- 校验 2：SHA-256（回读落盘内容）----
    try:
        dst_sha = sha256_file(part, stop_event=stop_event)
    except (OSError, IOError) as exc:
        raise CopyInterrupted(f"校验时读取临时文件失败：{exc}", part) from exc
    except InterruptedError as exc:
        raise CopyInterrupted(str(exc), part) from exc
    if dst_sha != src_sha:
        raise VerifyError(
            f"SHA-256 不一致：源 {src_sha[:16]}…，复制 {dst_sha[:16]}…")

    # ---- 原子改名 ----
    try:
        os.replace(str(part), str(target))
    except OSError as exc:
        raise CopyInterrupted(f"原子改名失败：{exc}", part) from exc
    return target, src_sha, False


def delete_verified_source(src: Path, expected_sha256: str,
                           expected_size: Optional[int] = None) -> None:
    """删除卡上源文件，但删除前**再次**校验大小 + SHA-256。

    任何不一致都抛 :class:`VerifyError`，绝不删除可能已被改动的用户数据。
    删除失败抛 :class:`OSError`（由调用方记录并继续）。
    """
    src = Path(src)
    actual_size = src.stat().st_size
    if expected_size is not None and actual_size != expected_size:
        raise VerifyError(
            f"删除前校验失败（大小变化 {expected_size}→{actual_size}），已保留：{src.name}")
    actual_sha = sha256_file(src)
    if actual_sha != expected_sha256:
        raise VerifyError(f"删除前校验失败（SHA-256 变化），已保留：{src.name}")
    try:
        src.unlink()
    except OSError as exc:
        raise OSError(f"删除卡上文件失败：{src}：{exc}") from exc


# ============================================================================
# 本地 ASR 服务客户端（标准库 HTTP，multipart 流式上传）
# ============================================================================


class AsrError(Exception):
    """ASR 调用错误基类。``kind`` 用于状态机与日志。"""

    kind = "error"


class AsrUnavailable(AsrError):
    """服务未启动/网络不可达/超时。"""
    kind = "unavailable"


class AsrHttpError(AsrError):
    """服务返回非 2xx。"""

    kind = "http_error"

    def __init__(self, message: str, status: int = 0):
        super().__init__(message)
        self.status = status


class AsrBadResponse(AsrError):
    """返回内容不是预期 JSON（或缺少 text 字段）。"""
    kind = "bad_response"


def _is_no_speech_body(raw: bytes) -> bool:
    """判断错误响应是否表示「无人声」（本地服务 422 + code=no_speech）。

    兼容三种写法：JSON 里的 ``code``/``type`` 字段为 no_speech，或中文提示
    含「无人声/静音」。解析失败时按提示文本兜底。
    """
    text = raw.decode("utf-8", "replace")
    try:
        data = json.loads(text)
    except Exception:
        data = None
    if isinstance(data, dict):
        err = data.get("error")
        if isinstance(err, dict):
            code = str(err.get("code") or "").strip().lower()
            typ = str(err.get("type") or "").strip().lower()
            if code == "no_speech" or typ == "no_speech":
                return True
        if str(data.get("code") or "").strip().lower() == "no_speech":
            return True
    lowered = text.lower()
    return ("no_speech" in lowered or "无人声" in text or "纯静音" in text
            or "静音" in text)


class LocalAsrClient:
    """调用本地 ASR 服务的极简客户端（``urllib``/``http.client`` 标准库）。"""

    def __init__(self, base_url: str, timeout: float = 120.0,
                 token: str = ""):
        self.base_url = (base_url or "").strip().rstrip("/")
        self.timeout = float(timeout)
        self.token = str(token or "").strip().replace("\r", "").replace("\n", "")
        self.transcribe_path = "/v1/audio/transcriptions"
        self.health_path = "/health"

    # ------------------------------------------------------------ 内部

    @staticmethod
    def _split(url: str) -> Tuple[str, str, int, bool]:
        from urllib.parse import urlsplit
        parts = urlsplit(url)
        scheme = parts.scheme or "http"
        host = parts.hostname or "127.0.0.1"
        port = parts.port or (443 if scheme == "https" else 80)
        return scheme, host, port, parts.path or ""

    def _request(self, method: str, path: str, body_stream=None,
                 content_length: Optional[int] = None,
                 content_type: Optional[str] = None,
                 timeout: Optional[float] = None) -> Tuple[int, bytes]:
        import http.client

        scheme, host, port, base_path = self._split(self.base_url)
        full_path = (base_path.rstrip("/") + path) or "/"
        timeout = self.timeout if timeout is None else timeout
        conn_cls = (http.client.HTTPSConnection if scheme == "https"
                    else http.client.HTTPConnection)
        conn = conn_cls(host, port, timeout=timeout)
        try:
            conn.putrequest(method.upper(), full_path, skip_accept_encoding=True)
            conn.putheader("Accept", "application/json")
            if self.token:
                conn.putheader("X-ASR-Token", self.token)
            if content_type:
                conn.putheader("Content-Type", content_type)
            if content_length is not None:
                conn.putheader("Content-Length", str(content_length))
            conn.endheaders()
            if body_stream is not None:
                body_stream(conn)
            resp = conn.getresponse()
            raw = resp.read()
            return resp.status, raw
        finally:
            try:
                conn.close()
            except Exception:
                pass

    # ------------------------------------------------------------ 公开 API

    def health(self, timeout: float = 3.0) -> bool:
        """``GET {base}/health`` 探活；任何异常都返回 False。"""
        try:
            status, _ = self._request("GET", self.health_path, timeout=timeout)
            return 200 <= status < 300
        except Exception:
            return False

    def transcribe(self, audio_path: Path) -> dict:
        """上传音频并返回 ``{"text": ...}``。

        异常：:class:`AsrUnavailable` / :class:`AsrHttpError` /
        :class:`AsrBadResponse`，由调用方决定重试策略。
        """
        audio_path = Path(audio_path)
        try:
            size = audio_path.stat().st_size
        except OSError as exc:
            raise AsrUnavailable(f"读取音频失败：{exc}") from exc

        import uuid as _uuid
        boundary = "----rea" + _uuid.uuid4().hex
        safe_name = audio_path.name.replace('"', "_").replace("\r", "_")
        safe_name = safe_name.replace("\n", "_")
        head = (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="file"; '
            f'filename="{safe_name}"\r\n'
            f"Content-Type: application/octet-stream\r\n\r\n"
        ).encode("utf-8")
        tail = f"\r\n--{boundary}--\r\n".encode("utf-8")
        total = len(head) + size + len(tail)
        content_type = f"multipart/form-data; boundary={boundary}"

        def _stream(conn):
            conn.send(head)
            with open(audio_path, "rb") as f:
                while True:
                    chunk = f.read(1024 * 1024)
                    if not chunk:
                        break
                    conn.send(chunk)
            conn.send(tail)

        try:
            status, raw = self._request(
                "POST", self.transcribe_path, body_stream=_stream,
                content_length=total, content_type=content_type)
        except (OSError, ConnectionError) as exc:
            raise AsrUnavailable(f"ASR 服务不可达：{exc}") from exc
        except Exception as exc:
            # socket.timeout / http.client 异常等
            raise AsrUnavailable(f"ASR 请求失败：{type(exc).__name__}: {exc}") from exc

        if not (200 <= status < 300):
            preview = raw[:300].decode("utf-8", "replace")
            # 服务端对「无人声/纯静音」返回 422 + code=no_speech：这是**正常结果**
            # 而不是失败（录音卡上短静音/误触片段很常见）。按空文本返回，
            # 由调用方落 empty_result，避免把正常静音记成转写失败。
            if status == 422 and _is_no_speech_body(raw):
                return {"text": "", "no_speech": True,
                        "raw": {"error": {"code": "no_speech",
                                          "message": preview}},
                        "http_status": status}
            raise AsrHttpError(f"ASR 返回 HTTP {status}：{preview}", status=status)
        try:
            data = json.loads(raw.decode("utf-8"))
        except Exception as exc:
            preview = raw[:200].decode("utf-8", "replace")
            raise AsrBadResponse(f"ASR 返回非 JSON：{preview!r}") from exc
        if not isinstance(data, dict):
            raise AsrBadResponse("ASR 返回 JSON 不是对象")
        text = data.get("text")
        if text is None:
            raise AsrBadResponse("ASR 返回 JSON 缺少 text 字段")
        if not isinstance(text, str):
            text = str(text)
        return {"text": text, "raw": data}


def local_asr_transcribe(path: Path, language: str = "auto") -> str:
    """回退：用应用内置 ``recorder.asr`` 进程内转写（首次会加载模型）。"""
    from . import asr as _asr
    result = _asr.transcribe_file_sync(Path(path), language=language,
                                       model="sensevoice", spk=False)
    if isinstance(result, dict):
        return str(result.get("text") or "")
    return str(result or "")


# ============================================================================
# 转写结果落盘
# ============================================================================


def write_transcript_files(audio_path: Path, output_dir: Path, text: str,
                           meta: Optional[dict] = None) -> Path:
    """兼容包装：统一交给 ``recorder.transcripts.write_transcript`` 落盘。"""
    audio_path = Path(audio_path)
    meta = dict(meta or {})
    write_transcript(
        audio_path, Path(output_dir), text or "",
        model=str(meta.get("model") or ""),
        spk=bool(meta.get("spk")),
        spk_mode=str(meta.get("spk_mode") or "off"),
        language=str(meta.get("language") or "auto"),
        meta=meta,
    )
    return audio_path.with_suffix(".txt")


def _write_failure_meta(audio_path: Path, output_dir: Path, meta: dict) -> None:
    """失败/空结果也写 .meta.json（不写 txt），便于排查且不冒充成功。"""
    out = dict(meta)
    out.setdefault("version", 1)
    out.setdefault("status", "failed")
    out["updated_at"] = int(time.time() * 1000)
    write_transcript_failure(Path(audio_path), Path(output_dir), out)


# ============================================================================
# 持久化：历史记录 + 去重索引
# ============================================================================


class HistoryStore:
    """把导入/转写历史与去重索引持久化到 ``.usb_history.json``。"""

    MAX_SEEN = 5000

    def __init__(self, output_dir: Path, limit: int = 200):
        self.path = Path(output_dir) / ".usb_history.json"
        self.limit = int(limit)
        self.records: List[dict] = []
        self.seen: Dict[str, dict] = {}
        self._lock = threading.RLock()
        self.load()

    # ------------------------------------------------------------------

    def load(self) -> None:
        try:
            if not self.path.is_file():
                return
            raw = json.loads(self.path.read_text(encoding="utf-8"))
            if isinstance(raw, dict):
                recs = raw.get("records")
                seen = raw.get("seen")
                if isinstance(recs, list):
                    self.records = [r for r in recs if isinstance(r, dict)]
                if isinstance(seen, dict):
                    self.seen = {k: v for k, v in seen.items()
                                 if isinstance(v, dict)}
        except Exception as exc:
            logger.warning("读取 USB 历史失败（忽略）：%s", exc)

    def save(self) -> None:
        with self._lock:
            self.records = self.records[-self.limit:]
            if len(self.seen) > self.MAX_SEEN:
                # 保留最近更新的条目
                items = sorted(self.seen.items(),
                               key=lambda kv: kv[1].get("at", 0))
                self.seen = dict(items[-self.MAX_SEEN:])
            payload = {"version": 1, "records": self.records,
                       "seen": self.seen}
            # 锁必须覆盖整个“快照 + 写盘”，否则旧快照可能后落盘覆盖新记录；
            # 唯一临时文件同时避免并发写入争抢同一个 .tmp。
            try:
                self.path.parent.mkdir(parents=True, exist_ok=True)
                _atomic_write_text(self.path, json.dumps(
                    payload, ensure_ascii=False, indent=2))
            except OSError as exc:
                logger.warning("保存 USB 历史失败：%s", exc)

    # ------------------------------------------------------------------

    def add_record(self, record: dict) -> dict:
        with self._lock:
            record = dict(record)
            record.setdefault("id", uuid.uuid4().hex[:12])
            record.setdefault("at", int(time.time() * 1000))
            self.records.append(record)
            self.records = self.records[-self.limit:]
        self.save()
        return record

    def update_record(self, record_id: str, **changes) -> Optional[dict]:
        with self._lock:
            for rec in reversed(self.records):
                if rec.get("id") == record_id:
                    rec.update(changes)
                    rec["updated_at"] = int(time.time() * 1000)
                    found = dict(rec)
                    break
            else:
                return None
        self.save()
        return found

    def mark_seen(self, sha256: str, *, name: str, size: int,
                  local: str) -> None:
        with self._lock:
            self.seen[sha256] = {"name": name, "size": int(size),
                                 "local": local,
                                 "at": int(time.time() * 1000)}
        self.save()

    def is_seen(self, sha256: str) -> bool:
        with self._lock:
            return sha256 in self.seen

    def seen_entry(self, sha256: str) -> Optional[dict]:
        with self._lock:
            entry = self.seen.get(sha256)
            return dict(entry) if entry else None

    def history(self, limit: int = 50, kind: Optional[str] = None) -> List[dict]:
        with self._lock:
            recs = list(reversed(self.records))
        if kind:
            recs = [r for r in recs if r.get("kind") == kind]
        return recs[:max(1, min(int(limit), self.limit))]


# ============================================================================
# 主服务
# ============================================================================


def _now_ms() -> int:
    return int(time.time() * 1000)


class UsbImportService:
    """USB 录音卡自动导入服务（两个后台线程 + 线程安全状态）。

    典型用法::

        svc = UsbImportService(output_dir)
        svc.start()
        ...
        svc.stop()

    测试时可注入 ``drive_provider``（返回假的“盘根”目录列表）与
    ``asr_client``，并用 :meth:`scan_once` 同步驱动整条流水线。
    """

    def __init__(self, output_dir: Path,
                 config: Optional[UsbConfig] = None,
                 drive_provider: Optional[Callable[[], Sequence[Path]]] = None,
                 asr_client: Optional[LocalAsrClient] = None,
                 event_cb: Optional[Callable[[dict], None]] = None,
                 history: Optional[HistoryStore] = None):
        self.output_dir = Path(output_dir).resolve()
        self.output_dir.mkdir(parents=True, exist_ok=True)
        self.cfg = config or load_config(self.output_dir)
        self._drive_provider = drive_provider or list_removable_drives
        self._asr_client = asr_client or LocalAsrClient(
            self.cfg.asr_base_url, self.cfg.asr_timeout, self.cfg.asr_token)
        if hasattr(self._asr_client, "token"):
            self._asr_client.token = self.cfg.asr_token
        self.event_cb = event_cb
        self.history = history or HistoryStore(self.output_dir,
                                               limit=self.cfg.history_limit)

        self._lock = threading.RLock()
        self._pipeline_lock = threading.Lock()
        self._stop = threading.Event()
        self._wake = threading.Event()
        self._poll_thread: Optional[threading.Thread] = None
        self._transcribe_thread: Optional[threading.Thread] = None

        # 待转写队列：dict[item_id] -> item
        self._pending: Dict[str, dict] = {}
        # 导入失败记录：quick_key -> {"attempts", "next_at", "error"}
        self._failed_imports: Dict[str, dict] = {}
        # 本轮已处理（成功/重复）的录音键；避免每次轮询重复哈希大文件，
        # 只在“盘移除”或“文件消失”时自然失效（键里含盘符 + 大小 + mtime）。
        self._handled: set = set()

        self._state = {
            "started": False,
            "drives": [],
            "current_drive": None,
            "card_present": False,
            "recordings": 0,
            "last_scan_at": 0,
            "last_import": None,
            "recent_errors": [],
            "stats": {"imported": 0, "deleted": 0, "transcribed": 0,
                      "failed": 0, "duplicates": 0, "empty": 0},
        }

    # ------------------------------------------------------------ 生命周期

    def start(self) -> None:
        if self._poll_thread is not None and self._poll_thread.is_alive():
            return
        self._stop.clear()
        self._state["started"] = True
        self._poll_thread = threading.Thread(
            target=self._poll_loop, name="usb-import-poll", daemon=True)
        self._transcribe_thread = threading.Thread(
            target=self._transcribe_loop, name="usb-import-asr", daemon=True)
        self._poll_thread.start()
        self._transcribe_thread.start()
        logger.info("USB 自动导入已启动（enabled=%s auto_delete=%s "
                    "auto_transcribe=%s asr=%s）", self.cfg.enabled,
                    self.cfg.auto_delete, self.cfg.auto_transcribe,
                    self.cfg.asr_base_url)

    def stop(self, timeout: float = 8.0) -> None:
        self._stop.set()
        self._wake.set()
        for t in (self._poll_thread, self._transcribe_thread):
            if t is not None and t.is_alive():
                t.join(timeout=timeout)
        alive = [t.name for t in (self._poll_thread, self._transcribe_thread)
                 if t is not None and t.is_alive()]
        if alive:
            logger.warning("USB 后台线程未在超时内退出：%s", alive)
        self._state["started"] = False
        self._poll_thread = self._transcribe_thread = None
        logger.info("USB 自动导入已停止")

    def is_running(self) -> bool:
        return (self._poll_thread is not None
                and self._poll_thread.is_alive())

    # ------------------------------------------------------------ 配置

    def get_config(self) -> dict:
        return self.cfg.as_safe_dict()

    def apply_config(self, raw: dict) -> dict:
        """合并新配置并持久化；返回生效后的配置。"""
        updates = dict(raw or {})
        clear_token = bool(updates.pop("clear_asr_token", False))
        if "asr_token" in updates:
            token = str(updates.get("asr_token") or "").strip()
            if token:
                updates["asr_token"] = token
            else:
                # 密码框留空 = 保留旧令牌，避免只改其他配置时意外清掉鉴权。
                updates.pop("asr_token", None)
        if clear_token:
            updates["asr_token"] = ""
        merged = self.cfg.as_dict()
        for k, v in updates.items():
            if k in merged:
                merged[k] = v
        new_cfg = UsbConfig.from_dict(merged)
        with self._lock:
            self.cfg = new_cfg
            self.history.limit = new_cfg.history_limit
        save_config(self.output_dir, new_cfg)
        if self._asr_client is not None:
            self._asr_client.base_url = new_cfg.asr_base_url
            self._asr_client.timeout = new_cfg.asr_timeout
            if hasattr(self._asr_client, "token"):
                self._asr_client.token = new_cfg.asr_token
        self._wake.set()
        logger.info("USB 配置已更新：%s",
                    json.dumps(new_cfg.as_safe_dict(), ensure_ascii=False))
        return new_cfg.as_safe_dict()

    # ------------------------------------------------------------ 事件/日志

    def _emit(self, event: dict) -> None:
        cb = self.event_cb
        if cb is None:
            return
        try:
            cb(event)
        except Exception as exc:  # 前端推送失败不影响流水线
            logger.debug("USB 事件推送失败：%s", exc)

    def _error(self, message: str) -> None:
        logger.warning(message)
        with self._lock:
            errors = self._state["recent_errors"]
            errors.append({"at": _now_ms(), "message": message})
            del errors[:-5]

    # ------------------------------------------------------------ 状态

    def status(self) -> dict:
        with self._lock:
            state = dict(self._state)
            pending = len(self._pending)
            failed_imports = len(self._failed_imports)
            records = list(self.history.records)
        failed = sum(1 for r in records[-50:]
                     if r.get("status") in ("failed", "delete_failed"))
        return {
            "supported": is_supported(),
            "running": self.is_running(),
            "listening": self.is_running() and bool(self.cfg.enabled),
            "drive": state.get("current_drive"),
            "drives": state.get("drives") or [],
            "card_present": state.get("card_present", False),
            "recordings": state.get("recordings", 0),
            "last_scan_at": state.get("last_scan_at", 0),
            "last_import": state.get("last_import"),
            "queue": {"pending": pending, "failed_imports": failed_imports,
                      "failed_recent": failed},
            "recent_errors": state.get("recent_errors") or [],
            "stats": dict(state.get("stats") or {}),
            "output_dir": str(self.output_dir),
            "dry_run": bool(self.cfg.dry_run),
            "config": self.cfg.as_safe_dict(),
        }

    def history_records(self, limit: int = 50,
                        kind: Optional[str] = None) -> List[dict]:
        return self.history.history(limit=limit, kind=kind)

    # ------------------------------------------------------------ 扫描入口

    def _scan_drives(self) -> List[Path]:
        # 测试/无卡环境：watch_dir 直接当作“卡根”，用于端到端演练与演示。
        watch = (self.cfg.watch_dir or "").strip()
        if watch:
            p = Path(watch)
            return [p] if p.is_dir() else []
        try:
            found = list(self._drive_provider() or [])
        except Exception as exc:
            self._error(f"枚举可移动磁盘失败：{exc}")
            found = []
        return [Path(p) for p in found]

    def scan_once(self) -> dict:
        """同步扫描一次全部可移动磁盘并处理录音卡。

        返回摘要：``{"drives", "cards", "imported", "duplicates",
        "failed", "deleted", "pending"}``。线程安全，可被 API 线程直接调用。
        """
        with self._pipeline_lock:
            return self._scan_locked()

    def _scan_locked(self) -> dict:
        started = time.time()
        drives = self._scan_drives()
        summary = {"drives": [str(d) for d in drives], "cards": [],
                   "imported": [], "duplicates": 0, "failed": 0,
                   "deleted": 0, "pending": 0}
        with self._lock:
            old = set(self._state.get("drives") or [])
            new = {str(d) for d in drives}
            self._state["drives"] = sorted(new)
            self._state["last_scan_at"] = _now_ms()
        inserted = new - old
        removed = old - new
        for drive in sorted(inserted):
            self._emit({"type": "usb", "event": "drive_insert",
                        "drive": drive})
            logger.info("检测到可移动磁盘：%s", drive)
        for drive in sorted(removed):
            self._emit({"type": "usb", "event": "drive_remove",
                        "drive": drive})
            logger.info("可移动磁盘已移除：%s", drive)
        if removed:
            with self._lock:
                self._handled = {k for k in self._handled
                                 if not any(k.startswith(d) for d in removed)}

        current_drive: Optional[str] = None
        card_present = False
        recordings_total = 0
        for drive in drives:
            try:
                if not drive.exists():
                    continue
                if not is_recording_card(drive):
                    continue
                card_present = True
                current_drive = str(drive)
                recordings = enumerate_recordings(drive)
                recordings_total = len(recordings)
                label = drive_volume_label(drive)
                summary["cards"].append({
                    "drive": str(drive),
                    "label": label,
                    "recordings": recordings_total,
                })
                logger.info("录音卡 %s（%s）发现 %d 条录音",
                            drive, label or "无卷标", recordings_total)
                self._emit({"type": "usb", "event": "card_detected",
                            "drive": str(drive), "label": label,
                            "recordings": recordings_total})
                for recording in recordings:
                    self._process_recording(recording, summary,
                                            drive=str(drive))
                break  # 一次只处理一张卡，避免同名冲突
            except Exception as exc:  # 单盘异常不应终止其它盘
                self._error(f"处理磁盘 {drive} 失败：{type(exc).__name__}: {exc}")
                logger.exception("处理磁盘失败：%s", drive)

        with self._lock:
            if card_present:
                self._state["current_drive"] = current_drive
                self._state["recordings"] = recordings_total
            else:
                self._state["current_drive"] = None
                self._state["recordings"] = 0
            self._state["card_present"] = card_present
            if not card_present and (inserted or removed):
                self._emit({"type": "usb", "event": "card_absent"})

        summary["pending"] = self.pending_count()
        summary["recordings"] = recordings_total
        summary["card_present"] = card_present
        summary["elapsed_ms"] = int((time.time() - started) * 1000)
        self._emit({"type": "usb", "event": "scan_done",
                    "summary": {k: v for k, v in summary.items()
                                if k != "cards"},
                    "cards": summary["cards"]})
        return summary

    def trigger_scan(self) -> None:
        """唤醒轮询线程立即扫描（非阻塞）。"""
        self._wake.set()

    # ------------------------------------------------------------ 单条录音流水线

    def _process_recording(self, rec: CardRecording, summary: dict,
                           drive: str = "") -> None:
        if not self.cfg.enabled:
            return
        quick = rec.quick_key()
        handled_key = f"{drive}|{quick}"
        with self._lock:
            # 本进程内已经处理过（成功/重复）的录音不再重复哈希大文件
            if handled_key in self._handled:
                return
            failure = self._failed_imports.get(quick)
        # 失败退避：未到重试时间的跳过（失败不会被无限重试刷屏）
        if failure and time.time() < failure.get("next_at", 0):
            return

        self._emit({"type": "usb", "event": "import_start",
                    "stem": rec.stem, "size": rec.total_size,
                    "files": [p.name for p in rec.files]})
        t0 = time.time()
        record = {"kind": "import", "stem": rec.stem,
                  "files": [p.name for p in rec.files],
                  "size": rec.total_size, "status": "running",
                  "drive": drive, "dry_run": bool(self.cfg.dry_run)}
        rec_id = self.history.add_record(record)["id"]

        # 输出目录（按日期归档）
        dst_dir = self.output_dir
        if self.cfg.archive_by_date:
            try:
                dst_dir = (self.output_dir /
                           time.strftime(self.cfg.archive_dir_format))
            except Exception:
                dst_dir = self.output_dir

        copied: List[Tuple[Path, Path, str, int]] = []  # (src, dst, sha, size)
        errors: List[str] = []
        duplicate_any = False
        try:
            for src in rec.files:
                try:
                    size = src.stat().st_size
                    target, sha, dup = copy_with_verify(src, dst_dir)
                    copied.append((src, target, sha, size))
                    duplicate_any = duplicate_any or dup
                    if dup:
                        logger.info("已导入过（SHA-256 命中），跳过复制：%s",
                                    src.name)
                except VerifyError as exc:
                    errors.append(f"{src.name} 校验失败：{exc}")
                    logger.error("校验失败，保留源文件 %s：%s", src, exc)
                except CopyInterrupted as exc:
                    errors.append(f"{src.name} 复制中断：{exc}"
                                  + (f"（残留 {exc.part_path.name}）"
                                     if exc.part_path else ""))
                    logger.error("复制中断 %s：%s", src, exc)
                except OSError as exc:
                    errors.append(f"{src.name} 读取失败：{exc}")
                    logger.error("读取卡上文件失败 %s：%s", src, exc)
        except Exception as exc:  # 兜底，不让一条录音拖垮整卡
            errors.append(f"导入异常：{type(exc).__name__}: {exc}")
            logger.exception("导入录音 %s 异常", rec.stem)

        # 首选转写文件（wav 优先）及其 SHA-256，用于登记去重索引
        primary = None
        if copied:
            primary = self._pick_primary(copied)
        primary_src, primary_dst, primary_sha, primary_size = (
            primary if primary else (None, None, "", 0))
        if primary_sha and not duplicate_any:
            try:
                local_rel = primary_dst.relative_to(
                    self.output_dir).as_posix()
            except ValueError:
                local_rel = primary_dst.name
            self.history.mark_seen(primary_sha, name=primary_src.name,
                                   size=primary_size, local=local_rel)

        if duplicate_any and not errors:
            del_errors: List[str] = []
            # 重复导入：源文件仍在卡上说明上次删除失败；按配置补删
            if self.cfg.can_delete and copied:
                deleted, del_errors = self._delete_sources(rec, copied)
                summary["deleted"] += len(deleted)
            with self._lock:
                self._state["stats"]["duplicates"] += 1
                if del_errors:
                    # 删除失败：不标记已处理，下轮继续尝试补删
                    self._state["stats"]["failed"] += 1
                else:
                    self._handled.add(handled_key)
            self.history.update_record(
                rec_id,
                status="delete_failed" if del_errors else "duplicate",
                elapsed_ms=int((time.time() - t0) * 1000),
                local=[str(t) for (_s, t, _sha, _z) in copied],
                **({"deleted": deleted, "delete_errors": del_errors}
                   if del_errors else {}))
            summary["duplicates"] += 1
            if del_errors:
                summary["failed"] += 1
                self._error(f"{rec.stem} 删除失败：{del_errors[0]}")
            self._emit({"type": "usb", "event": "import_duplicate",
                        "stem": rec.stem})
            return

        if errors or not copied:
            with self._lock:
                self._state["stats"]["failed"] += 1
                attempts = (failure or {}).get("attempts", 0) + 1
                delay = min(self.cfg.retry_max_delay,
                            self.cfg.retry_base_delay * (2 ** (attempts - 1)))
                self._failed_imports[quick] = {
                    "attempts": attempts,
                    "next_at": time.time() + delay,
                    "error": errors[0] if errors else "无文件可导入",
                }
            self.history.update_record(
                rec_id, status="failed",
                error="；".join(errors) or "无文件可导入",
                elapsed_ms=int((time.time() - t0) * 1000),
                local=[str(t) for (_s, t, _sha, _z) in copied])
            summary["failed"] += 1
            self._error(f"{rec.stem} 导入失败：{errors[0] if errors else '无文件可导入'}")
            self._emit({"type": "usb", "event": "import_failed",
                        "stem": rec.stem,
                        "error": errors[0] if errors else "无文件可导入"})
            return

        # ---- 成功：记录 + 可选删除 ----
        deleted: List[str] = []
        if self.cfg.can_delete:
            deleted, del_errors = self._delete_sources(rec, copied)
            errors.extend(del_errors)
        elif self.cfg.auto_delete and self.cfg.dry_run:
            logger.info("安全模式开启：跳过删除卡上文件（%s）", rec.stem)
            self._emit({"type": "usb", "event": "delete_skipped_dry_run",
                        "stem": rec.stem})

        local_files = []
        for (_s, t, _sha, _z) in copied:
            try:
                local_files.append(t.relative_to(self.output_dir).as_posix())
            except ValueError:
                local_files.append(t.name)

        elapsed_ms = int((time.time() - t0) * 1000)
        if errors:
            with self._lock:
                self._state["stats"]["failed"] += 1
            self.history.update_record(
                rec_id, status="delete_failed", error="；".join(errors),
                local=local_files, deleted=deleted, elapsed_ms=elapsed_ms)
            summary["failed"] += 1
            self._error(f"{rec.stem} 导入完成但删除失败：{errors[0]}")
        else:
            with self._lock:
                self._state["stats"]["imported"] += 1
                self._state["stats"]["deleted"] += len(deleted)
                self._state["last_import"] = {
                    "at": _now_ms(), "stem": rec.stem,
                    "local": local_files, "deleted": deleted,
                    "elapsed_ms": elapsed_ms,
                }
                self._failed_imports.pop(quick, None)
                self._handled.add(handled_key)
            self.history.update_record(
                rec_id, status="ok", local=local_files, deleted=deleted,
                elapsed_ms=elapsed_ms)
            summary["imported"].append(local_files[0] if local_files
                                       else rec.stem)
            summary["deleted"] += len(deleted)
            self._emit({"type": "usb", "event": "import_done",
                        "stem": rec.stem, "local": local_files,
                        "deleted": deleted, "elapsed_ms": elapsed_ms,
                        "dry_run": bool(self.cfg.dry_run)})
            logger.info("导入成功 %s → %s（删除 %d 个源文件，耗时 %dms）",
                        rec.stem, local_files, len(deleted), elapsed_ms)

        # ---- 自动转写 ----
        if self.cfg.auto_transcribe and primary_dst is not None:
            self._enqueue_transcribe(
                primary_dst, sha=primary_sha, size=primary_size,
                stem=rec.stem,
                meta={"imported_from": primary_src.name,
                      "drive": str(primary_src.anchor or drive),
                      "duration_s": wav_duration(primary_dst)})

    @staticmethod
    def _pick_primary(copied: List[Tuple[Path, Path, str, int]]
                      ) -> Tuple[Path, Path, str, int]:
        """在已复制文件里挑转写首选（wav 优先，opus 最后）。"""
        if not copied:
            raise ImportErrorBase("没有复制成功的文件")
        order = {".wav": 0, ".flac": 1, ".m4a": 2, ".mp3": 3, ".ogg": 4,
                 ".amr": 5, ".opus": 6}
        return sorted(copied,
                      key=lambda t: order.get(t[1].suffix.lower(), 99))[0]

    def _delete_sources(self, rec: CardRecording,
                        copied: List[Tuple[Path, Path, str, int]]
                        ) -> Tuple[List[str], List[str]]:
        """删除卡上源文件（逐文件二次校验）。返回 (已删, 错误)。

        安全模式（``dry_run``）下直接返回空列表，绝不删除任何卡上文件。
        """
        if self.cfg.dry_run or not self.cfg.auto_delete:
            return [], []
        deleted: List[str] = []
        errors: List[str] = []
        for src, _dst, sha, size in copied:
            try:
                delete_verified_source(src, sha, expected_size=size)
                deleted.append(src.name)
                logger.info("已删除卡上文件：%s", src)
            except VerifyError as exc:
                errors.append(str(exc))
                logger.error("已拒绝删除（校验不通过）：%s", exc)
                self._emit({"type": "usb", "event": "delete_refused",
                            "file": src.name, "error": str(exc)})
            except OSError as exc:
                errors.append(str(exc))
                logger.error("删除卡上文件失败：%s", exc)
                self._emit({"type": "usb", "event": "delete_failed",
                            "file": src.name, "error": str(exc)})
        return deleted, errors

    # ------------------------------------------------------------ 转写队列

    def pending_count(self) -> int:
        with self._lock:
            return len(self._pending)

    def _enqueue_transcribe(self, audio_path: Path, *, sha: str, size: int,
                            stem: str, meta: Optional[dict] = None) -> str:
        item_id = uuid.uuid4().hex[:12]
        item = {
            "id": item_id,
            "audio": str(audio_path),
            "stem": stem,
            "sha256": sha,
            "size": size,
            "attempts": 0,
            "next_at": 0.0,
            "meta": dict(meta or {}),
            "created_at": _now_ms(),
        }
        with self._lock:
            self._pending[item_id] = item
        self._wake.set()
        logger.info("转写任务入队：%s（队列 %d）", audio_path.name,
                    self.pending_count())
        self._emit({"type": "usb", "event": "transcribe_queued",
                    "name": audio_path.name, "pending": self.pending_count()})
        return item_id

    def _transcribe_loop(self) -> None:
        while not self._stop.is_set():
            try:
                item = self._next_ready_item()
                if item is None:
                    self._wake.wait(timeout=1.0)
                    self._wake.clear()
                    continue
                self._run_transcribe(item)
            except Exception as exc:  # 任何异常都不应终止线程
                logger.exception("转写线程异常：%s", exc)
                self._error(f"转写线程异常：{type(exc).__name__}: {exc}")
                self._stop.wait(timeout=1.0)

    def _next_ready_item(self) -> Optional[dict]:
        now = time.time()
        with self._lock:
            ready = [it for it in self._pending.values()
                     if it.get("next_at", 0) <= now]
            if not ready:
                return None
            ready.sort(key=lambda it: (it.get("next_at", 0),
                                       it.get("created_at", 0)))
            return dict(ready[0])

    def _run_transcribe(self, item: dict) -> None:
        """持有按文件锁执行整段“识别 + 落盘”，与手动转写互斥。"""
        audio = Path(item["audio"])
        with transcript_lock(audio):
            self._run_transcribe_locked(item, audio)

    def _run_transcribe_locked(self, item: dict, audio: Path) -> None:
        item_id = item["id"]
        if not audio.is_file():
            with self._lock:
                self._pending.pop(item_id, None)
            self._error(f"待转写文件不存在：{audio}")
            self.history.add_record({
                "kind": "transcribe", "stem": item.get("stem") or audio.stem,
                "file": audio.name, "status": "failed",
                "error": "本地音频文件不存在",
            })
            self._emit({"type": "usb", "event": "transcribe_failed",
                        "name": audio.name, "error": "本地音频文件不存在"})
            return

        with self._lock:
            cfg = self.cfg
        if cfg.asr_base_url != self._asr_client.base_url:
            self._asr_client.base_url = cfg.asr_base_url
            self._asr_client.timeout = cfg.asr_timeout

        # 手动重试入队时可能没带 sha256/size，这里按需补齐（用于 .meta.json）
        sha = str(item.get("sha256") or "")
        size = int(item.get("size") or 0)
        if not sha or not size:
            try:
                size = size or audio.stat().st_size
                sha = sha or sha256_file(audio)
                with self._lock:
                    if item["id"] in self._pending:
                        self._pending[item["id"]]["sha256"] = sha
                        self._pending[item["id"]]["size"] = size
            except OSError as exc:
                logger.warning("计算音频指纹失败（不影响转写）：%s", exc)

        attempts = int(item.get("attempts", 0))
        self._emit({"type": "usb", "event": "transcribe_start",
                    "name": audio.name, "attempt": attempts + 1})
        t0 = time.time()
        rec = self.history.add_record({
            "kind": "transcribe", "stem": item.get("stem") or audio.stem,
            "file": audio.name, "status": "running",
            "attempts": attempts + 1,
        })
        try:
            result = self._asr_client.transcribe(audio)
            text = (result.get("text") or "").strip()
            elapsed_ms = int((time.time() - t0) * 1000)
            model = "local-asr:" + (result.get("raw", {}).get("model") or
                                    "server")
            if not text:
                self._finish_empty(item, rec["id"], elapsed_ms,
                                   no_speech=bool(result.get("no_speech")))
                return
            meta = dict(item.get("meta") or {})
            meta.update({
                "sha256": item.get("sha256"),
                "size": item.get("size"),
                "model": model,
                "language": "auto",
                "elapsed_ms": elapsed_ms,
                "attempts": attempts + 1,
                "asr_base_url": cfg.asr_base_url,
                "status": "ok",
            })
            txt = write_transcript_files(audio, self.output_dir, text, meta)
            self._complete_item(item, rec["id"], txt, len(text), elapsed_ms,
                                "ok", model)
        except AsrError as exc:
            self._on_transcribe_failure(item, rec["id"], exc, attempts)
        except Exception as exc:  # 落盘/未知错误
            self._on_transcribe_failure(
                item, rec["id"],
                AsrBadResponse(f"{type(exc).__name__}: {exc}"), attempts,
                fatal=True)

    def _finish_empty(self, item: dict, rec_id: str, elapsed_ms: int,
                      no_speech: bool = False) -> None:
        audio = Path(item["audio"])
        with self._lock:
            self._pending.pop(item["id"], None)
            # empty_result（含静音）不是失败：单独计数，避免“错误数”虚高
            self._state["stats"]["empty"] = (
                int(self._state["stats"].get("empty", 0)) + 1)
        reason = "检测到静音/无人声（no_speech）" if no_speech else "ASR 返回空文本"
        meta = dict(item.get("meta") or {})
        meta.update({"sha256": item.get("sha256"), "size": item.get("size"),
                     "elapsed_ms": elapsed_ms, "status": "empty_result",
                     "no_speech": bool(no_speech), "error": reason})
        _write_failure_meta(audio, self.output_dir, meta)
        self.history.update_record(rec_id, status="empty_result",
                                   error=reason,
                                   elapsed_ms=elapsed_ms)
        self._error(f"{audio.name} 转写结果为空（empty_result）：{reason}")
        self._emit({"type": "usb", "event": "transcribe_empty",
                    "name": audio.name, "no_speech": bool(no_speech)})

    def _on_transcribe_failure(self, item: dict, rec_id: str,
                               exc: AsrError, attempts: int,
                               fatal: bool = False) -> None:
        audio = Path(item["audio"])
        cfg = self.cfg
        retryable = not fatal and self._is_retryable(exc)
        next_attempts = attempts + 1
        if retryable and next_attempts <= cfg.max_retries:
            delay = min(cfg.retry_max_delay,
                        cfg.retry_base_delay * (2 ** (next_attempts - 1)))
            with self._lock:
                if item["id"] in self._pending:
                    self._pending[item["id"]]["attempts"] = next_attempts
                    self._pending[item["id"]]["next_at"] = time.time() + delay
            self.history.update_record(
                rec_id, status="pending", error=str(exc),
                attempts=next_attempts,
                next_retry_in_s=round(delay, 1))
            logger.warning("转写失败（%s），%ss 后第 %d 次重试：%s",
                           exc.kind, round(delay, 1), next_attempts, exc)
            self._emit({"type": "usb", "event": "transcribe_retry",
                        "name": audio.name, "error": str(exc),
                        "retry_in_s": round(delay, 1),
                        "attempt": next_attempts})
            return

        # ---- 重试用尽：尝试进程内降级 ----
        if cfg.fallback_local_asr and not fatal:
            try:
                self._emit({"type": "usb", "event": "transcribe_fallback",
                            "name": audio.name})
                logger.info("回退到进程内 ASR：%s", audio.name)
                t0 = time.time()
                text = (local_asr_transcribe(audio) or "").strip()
                elapsed_ms = int((time.time() - t0) * 1000)
                if not text:
                    self._finish_empty(item, rec_id, elapsed_ms)
                    return
                meta = dict(item.get("meta") or {})
                meta.update({"sha256": item.get("sha256"),
                             "size": item.get("size"),
                             "model": "builtin:sensevoice",
                             "language": "auto",
                             "elapsed_ms": elapsed_ms,
                             "attempts": next_attempts,
                             "status": "ok_fallback"})
                txt = write_transcript_files(audio, self.output_dir, text,
                                             meta)
                self._complete_item(item, rec_id, txt, len(text),
                                    elapsed_ms, "ok_fallback",
                                    "builtin:sensevoice")
                return
            except Exception as exc2:
                logger.error("进程内 ASR 降级也失败：%s", exc2)
                exc = AsrUnavailable(f"{exc}；降级失败：{exc2}")

        with self._lock:
            self._pending.pop(item["id"], None)
            self._state["stats"]["failed"] += 1
        meta = dict(item.get("meta") or {})
        meta.update({"sha256": item.get("sha256"), "size": item.get("size"),
                     "attempts": next_attempts, "status": "failed",
                     "error": str(exc), "asr_base_url": cfg.asr_base_url})
        _write_failure_meta(audio, self.output_dir, meta)
        self.history.update_record(rec_id, status="failed", error=str(exc),
                                   attempts=next_attempts)
        self._error(f"{audio.name} 转写失败（已保留音频待转写）：{exc}")
        self._emit({"type": "usb", "event": "transcribe_failed",
                    "name": audio.name, "error": str(exc)})

    @staticmethod
    def _is_retryable(exc: AsrError) -> bool:
        if isinstance(exc, AsrUnavailable):
            return True
        if isinstance(exc, AsrHttpError):
            return exc.status in (408, 425, 429) or exc.status >= 500
        if isinstance(exc, AsrBadResponse):
            return True
        return False

    def _complete_item(self, item: dict, rec_id: str, txt: Path, chars: int,
                       elapsed_ms: int, status: str, model: str) -> None:
        audio = Path(item["audio"])
        with self._lock:
            self._pending.pop(item["id"], None)
            self._state["stats"]["transcribed"] += 1
        try:
            rel_txt = txt.relative_to(self.output_dir).as_posix()
        except ValueError:
            rel_txt = txt.name
        self.history.update_record(rec_id, status=status, txt=rel_txt,
                                   chars=chars, model=model,
                                   elapsed_ms=elapsed_ms)
        logger.info("转写完成 %s → %s（%d 字，%dms）", audio.name,
                    rel_txt, chars, elapsed_ms)
        self._emit({"type": "usb", "event": "transcribe_done",
                    "name": audio.name, "txt": rel_txt, "chars": chars,
                    "elapsed_ms": elapsed_ms, "status": status})

    # ------------------------------------------------------------ 手动干预

    def retry_failed(self) -> dict:
        """立即重试失败项：清空导入退避 + 把失败/待转写音频重新入队。"""
        with self._lock:
            cleared = len(self._failed_imports)
            self._failed_imports.clear()
            running_ids = set(self._pending)
        requeued = 0
        # 历史里最新状态为 failed / pending 的转写任务（同一文件只入队一次）
        wanted: Dict[str, dict] = {}
        for rec in self.history.history(limit=self.cfg.history_limit):
            if rec.get("kind") != "transcribe":
                continue
            if rec.get("status") not in ("failed", "pending"):
                continue
            stem = rec.get("stem") or ""
            audio = self._find_audio_for_stem(stem)
            if audio is None:
                continue
            key = str(audio)
            if key in wanted:
                continue
            wanted[key] = {"audio": audio, "stem": stem}
        for key, info in wanted.items():
            if any(it.get("audio") == key for it in self._pending.values()):
                continue
            self._enqueue_transcribe(info["audio"], sha="", size=0,
                                     stem=info["stem"])
            requeued += 1
        self._wake.set()
        logger.info("手动重试：清空 %d 条导入退避，重排 %d 条转写",
                    cleared, requeued)
        return {"cleared_import_failures": cleared,
                "requeued_transcribe": requeued}

    def _find_audio_for_stem(self, stem: str) -> Optional[Path]:
        if not stem:
            return None
        try:
            for p in self.output_dir.rglob("*"):
                if not p.is_file():
                    continue
                if p.suffix.lower() not in AUDIO_EXTS:
                    continue
                if p.stem == stem:
                    return p
        except OSError:
            return None
        return None

    # ------------------------------------------------------------ 轮询线程

    def _poll_loop(self) -> None:
        while not self._stop.is_set():
            try:
                if self.cfg.enabled:
                    self.scan_once()
            except Exception as exc:  # 轮询永不死
                logger.exception("USB 轮询异常：%s", exc)
                self._error(f"USB 轮询异常：{type(exc).__name__}: {exc}")
            interval = max(0.5, float(self.cfg.poll_interval))
            self._wake.wait(timeout=interval)
            self._wake.clear()
            # 退出前再检查一次停止标志
            if self._stop.is_set():
                break
