"""转写产物的统一落盘与按文件互斥。

手动转写、USB 自动转写和“保存转写编辑”都通过本模块写文件，确保：
    * ``.txt`` / ``.transcript.json`` / ``.meta.json`` 使用同一套字段；
    * 同一音频的手动任务与 USB 后台任务不会并发覆盖结果；
    * 单个文件采用临时文件 + ``os.replace`` 原子替换，读取方不会看到半截 JSON。
"""
from __future__ import annotations

import json
import os
import tempfile
import threading
import time
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Dict, Iterator, Optional


_locks_guard = threading.Lock()
_locks: Dict[str, threading.RLock] = {}


def _lock_key(audio_path: Path) -> str:
    return os.path.normcase(os.path.abspath(os.fspath(audio_path)))


@contextmanager
def transcript_lock(audio_path: Path) -> Iterator[None]:
    """按音频文件串行化整段“识别 + 落盘”，可重入。

    锁按规范化后的绝对路径登记，同一进程内的 USB 线程与 Web 转写线程共享。
    调用方应在执行 ASR 前获取，并保持到结果写入完成，避免较早启动的慢任务
    覆盖较晚完成的重新转写结果。
    """
    key = _lock_key(Path(audio_path))
    with _locks_guard:
        lock = _locks.setdefault(key, threading.RLock())
    with lock:
        yield


def _atomic_write_text(path: Path, text: str) -> None:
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


def _atomic_write_json(path: Path, value: Dict[str, Any]) -> None:
    _atomic_write_text(path, json.dumps(value, ensure_ascii=False, indent=2) + "\n")


def _read_json(path: Path) -> Dict[str, Any]:
    if not path.is_file():
        return {}
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    return value if isinstance(value, dict) else {}


def _relative(path: Path, output_dir: Path) -> str:
    try:
        return path.resolve().relative_to(output_dir.resolve()).as_posix()
    except ValueError:
        return path.name


def _with_trailing_newline(text: str) -> str:
    return text if text.endswith("\n") else text + "\n"


def _sidecars(audio_path: Path) -> tuple[Path, Path, Path]:
    return (
        audio_path.with_suffix(".txt"),
        audio_path.with_suffix(".transcript.json"),
        audio_path.with_suffix(".meta.json"),
    )


def write_transcript(audio_path: Path, output_dir: Path, text: str, *,
                     segments: Optional[list] = None, model: str = "",
                     spk: bool = False, spk_mode: str = "off",
                     language: str = "auto",
                     meta: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    """一次性写入成功转写的 txt、前端转写元数据和流水线元数据。"""
    audio_path = Path(audio_path)
    output_dir = Path(output_dir)
    text = str(text or "")
    segments = list(segments or [])
    txt_path, tr_path, meta_path = _sidecars(audio_path)
    now_ms = int(time.time() * 1000)
    rel_audio = _relative(audio_path, output_dir)
    rel_txt = _relative(txt_path, output_dir)

    transcript: Dict[str, Any] = {
        "text": text,
        "segments": segments,
        "txt": rel_txt,
        "source": rel_audio,
        "model": str(model or ""),
        "spk": bool(spk),
        "spk_mode": str(spk_mode or "off"),
        "language": str(language or "auto"),
        "saved_at": now_ms,
    }

    meta_out = dict(meta or {})
    meta_out.setdefault("version", 1)
    meta_out.update({
        "source": rel_audio,
        "txt": rel_txt,
        "text": text,
        "text_length": len(text),
        "transcribed_at": now_ms,
        "status": str(meta_out.get("status") or "ok"),
        "model": str(model or meta_out.get("model") or ""),
        "language": str(language or "auto"),
        "spk": bool(spk),
        "spk_mode": str(spk_mode or "off"),
    })

    with transcript_lock(audio_path):
        _atomic_write_text(txt_path, _with_trailing_newline(text))
        _atomic_write_json(tr_path, transcript)
        _atomic_write_json(meta_path, meta_out)
    return transcript


def save_transcript_edit(audio_path: Path, output_dir: Path, text: str, *,
                         segments: Optional[list] = None) -> Dict[str, Any]:
    """保存用户在界面上的文本编辑，并同步两套元数据里的文本字段。"""
    audio_path = Path(audio_path)
    output_dir = Path(output_dir)
    text = str(text or "")
    txt_path, tr_path, meta_path = _sidecars(audio_path)
    now_ms = int(time.time() * 1000)
    rel_audio = _relative(audio_path, output_dir)
    rel_txt = _relative(txt_path, output_dir)

    with transcript_lock(audio_path):
        transcript = _read_json(tr_path)
        transcript.update({
            "text": text,
            "txt": rel_txt,
            "source": rel_audio,
            "edited_at": now_ms,
        })
        transcript.setdefault("segments", [])
        transcript.setdefault("model", "")
        transcript.setdefault("spk", False)
        transcript.setdefault("spk_mode", "off")
        transcript.setdefault("language", "auto")
        if isinstance(segments, list) and segments:
            transcript["segments"] = segments

        meta_out = _read_json(meta_path)
        meta_out.setdefault("version", 1)
        meta_out.update({
            "source": rel_audio,
            "txt": rel_txt,
            "text": text,
            "text_length": len(text),
            "edited_at": now_ms,
        })
        meta_out.setdefault("status", "ok")

        _atomic_write_text(txt_path, _with_trailing_newline(text))
        _atomic_write_json(tr_path, transcript)
        _atomic_write_json(meta_path, meta_out)
    return {"txt": rel_txt, "source": rel_audio, "length": len(text),
            "text": text}


def write_transcript_failure(audio_path: Path, output_dir: Path,
                             meta: Optional[Dict[str, Any]] = None) -> None:
    """只更新 ``.meta.json``；失败/空结果不生成或覆盖已有转写正文。"""
    audio_path = Path(audio_path)
    output_dir = Path(output_dir)
    txt_path, _tr_path, meta_path = _sidecars(audio_path)
    rel_audio = _relative(audio_path, output_dir)
    rel_txt = _relative(txt_path, output_dir)

    with transcript_lock(audio_path):
        meta_out = _read_json(meta_path)
        meta_out.update(dict(meta or {}))
        meta_out.setdefault("version", 1)
        meta_out["source"] = rel_audio
        meta_out["txt"] = rel_txt
        _atomic_write_json(meta_path, meta_out)
