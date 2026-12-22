"""USB 录音卡自动导入 —— 端到端自检脚本（不依赖真卡 / 不依赖真 ASR 服务）。

模拟一张“假录音卡”（<card>/record/ 下若干 wav+opus），配一个 mock ASR HTTP
服务（实现固定契约 ``POST /v1/audio/transcriptions``），跑完整链路：

    发现 → 复制到本地 → 大小+SHA256 校验 → 删除卡上文件
         → 调用 ASR → 写同名 .txt（+ .meta.json / .transcript.json）

用法（在 desktop/ 目录下）::

    <venv>\\python.exe tools/usb_selftest.py
    <venv>\\python.exe tools/usb_selftest.py --card D:\\project\\dsh\\_fakecard --out D:\\temp\\usbout
    <venv>\\python.exe tools/usb_selftest.py --keep       # 保留临时输出便于人工检查

退出码：0 = 全部断言通过；1 = 有失败项。
"""

import argparse
import hashlib
import json
import sys
import tempfile
import threading
import time
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

DESKTOP = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(DESKTOP))

from recorder import usb_import as U  # noqa: E402


MOCK_TEXT = "这是 mock ASR 返回的转写文本。"


# ---------------------------------------------------------------------------
# mock ASR 服务
# ---------------------------------------------------------------------------


class _AsrHandler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def _send(self, status: int, payload: bytes):
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        if self.path == "/health":
            self._send(200, b'{"status":"ok"}')
        else:
            self._send(404, b'{"error":"not found"}')

    def do_POST(self):
        if self.path != "/v1/audio/transcriptions":
            self._send(404, b'{"error":"not found"}')
            return
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else b""
        name = ""
        marker = b'filename="'
        idx = body.find(marker)
        if idx >= 0:
            end = body.find(b'"', idx + len(marker))
            name = body[idx + len(marker):end].decode("utf-8", "replace")
        self.server.requests.append(name)
        self._send(200, json.dumps({"text": MOCK_TEXT},
                                   ensure_ascii=False).encode("utf-8"))


class MockAsr:
    def __init__(self):
        self.requests = []
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), _AsrHandler)
        self.httpd.requests = self.requests
        self.port = self.httpd.server_address[1]
        self.url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.httpd.serve_forever,
                                       daemon=True)
        self.thread.start()

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()


# ---------------------------------------------------------------------------
# 假录音卡
# ---------------------------------------------------------------------------


def _make_wav(path: Path, seconds: float = 0.4, value: int = 0) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    rate = 16000
    frames = int(rate * seconds)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        data = (value.to_bytes(2, "little", signed=True) * frames
                if value else b"\x00\x00" * frames)
        w.writeframes(data)
    return path


def make_fake_card(card: Path) -> dict:
    """建假卡并返回 {相对路径: sha256}。"""
    rec = card / "record"
    rec.mkdir(parents=True, exist_ok=True)
    sources = {}
    for i, stem in enumerate(("note20261023-224003", "会议 记录 第二段")):
        wav = _make_wav(rec / f"{stem}.wav", seconds=0.3,
                        value=(i + 1) * 2000)
        opus = rec / f"{stem}.opus"
        opus.write_bytes(f"fake-opus-{i}".encode() * 32)
        sources[wav] = _sha(wav)
        sources[opus] = _sha(opus)
    return sources


def _sha(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------


def main() -> int:
    parser = argparse.ArgumentParser(description="USB 自动导入端到端自检")
    parser.add_argument("--card", default=str(
        DESKTOP.parents[1] / "_fakecard"),
        help="假录音卡目录（默认 <workspace>/_fakecard）")
    parser.add_argument("--out", default="",
                        help="本地输出目录（默认用系统临时目录）")
    parser.add_argument("--keep", action="store_true",
                        help="保留输出目录（默认用临时目录，跑完删除）")
    args = parser.parse_args()

    checks = []

    def check(name: str, ok: bool, detail: str = ""):
        checks.append((name, bool(ok), detail))
        print(f"{'PASS' if ok else 'FAIL'}  {name}"
              + (f"  —— {detail}" if detail else ""))

    card = Path(args.card).resolve()
    sources = make_fake_card(card)
    print(f"假录音卡：{card}（{len(sources)} 个文件）")

    if args.out:
        out = Path(args.out).resolve()
        out.mkdir(parents=True, exist_ok=True)
        tmp = None
    else:
        tmp = tempfile.TemporaryDirectory(prefix="usb-selftest-")
        out = Path(tmp.name) / "downloads"

    asr = MockAsr()
    print(f"mock ASR：{asr.url}（契约 POST /v1/audio/transcriptions）")
    cfg = U.UsbConfig(
        enabled=True, auto_delete=True, auto_transcribe=True,
        asr_base_url=asr.url, asr_timeout=10, poll_interval=0.5,
        archive_by_date=False, retry_base_delay=0.2, retry_max_delay=1.0,
        max_retries=3)
    events = []
    svc = U.UsbImportService(out, config=cfg,
                             drive_provider=lambda: [card],
                             asr_client=U.LocalAsrClient(asr.url, timeout=10),
                             event_cb=events.append)
    try:
        # ---- 1) 扫描 + 导入 + 删除 ----
        t0 = time.time()
        summary = svc.scan_once()
        check("识别到录音卡", len(summary["cards"]) == 1,
              f"cards={summary['cards']}")
        check("发现 2 条录音（同名 wav+opus 合并）",
              summary.get("recordings") == 2,
              f"recordings={summary.get('recordings')}")
        check("导入 2 条录音", len(summary["imported"]) == 2,
              f"imported={summary['imported']}")
        check("校验通过后删除 4 个卡上文件", summary["deleted"] == 4,
              f"deleted={summary['deleted']}")
        left = [p.name for p in (card / "record").iterdir()]
        check("卡上文件已清空", left == [], f"残留={left}")

        # ---- 2) 本地文件校验 ----
        local_audio = sorted(list(out.glob("*.wav")) + list(out.glob("*.opus")))
        check("本地落盘 4 个音频文件", len(local_audio) == 4,
              f"files={[p.name for p in local_audio]}")
        sha_ok = True
        for p in local_audio:
            old = next((s for s in sources if s.name == p.name), None)
            if old is None or _sha(p) != sources[old]:
                sha_ok = False
                break
        check("本地副本 SHA-256 与源一致", sha_ok)
        check("无残留 .part 临时文件",
              not list(out.glob("*.part")))

        # ---- 3) 后台驱动转写 + 同名 txt ----
        deadline = time.time() + 10
        while svc.pending_count() and time.time() < deadline:
            item = svc._next_ready_item()
            if item is None:
                time.sleep(0.05)
                continue
            svc._run_transcribe(item)
        check("转写队列清空", svc.pending_count() == 0,
              f"pending={svc.pending_count()}")
        txts = sorted(out.glob("*.txt"))
        check("生成 2 个同名 .txt", len(txts) == 2,
              f"txt={[p.name for p in txts]}")
        content_ok = all(t.read_text(encoding="utf-8").strip() == MOCK_TEXT
                         for t in txts) if txts else False
        check("txt 内容 = mock ASR 返回文本", content_ok)
        metas = sorted(out.glob("*.meta.json"))
        meta_ok = len(metas) == 2
        for m in metas:
            meta = json.loads(m.read_text(encoding="utf-8"))
            meta_ok = meta_ok and meta.get("status") == "ok" \
                and meta.get("sha256") and meta.get("duration_s") is not None
        check("生成 2 个 .meta.json（status=ok，含 sha256/时长）", meta_ok)
        transcripts = sorted(out.glob("*.transcript.json"))
        check("生成兼容前端的 .transcript.json", len(transcripts) == 2)
        check("mock ASR 每个音频收到 1 次请求",
              len(asr.requests) == 2, f"requests={asr.requests}")

        # ---- 4) 再次扫描：无重复导入 ----
        summary2 = svc.scan_once()
        check("二次扫描不重复导入", summary2["imported"] == []
              and summary2["recordings"] == 0,
              f"imported={summary2['imported']}")

        # ---- 5) 状态/历史 ----
        status = svc.status()
        check("状态统计正确（imported=2, transcribed=2）",
              status["stats"]["imported"] == 2
              and status["stats"]["transcribed"] == 2,
              json.dumps(status["stats"], ensure_ascii=False))
        hist = svc.history_records(limit=20)
        ok_imports = [r for r in hist
                      if r["kind"] == "import" and r["status"] == "ok"]
        check("历史含 2 条成功导入记录", len(ok_imports) == 2)
        check("事件流含 card_detected/import_done/transcribe_done",
              {"card_detected", "import_done", "transcribe_done"}
              <= {e.get("event") for e in events})
        print(f"\n总耗时 {int((time.time() - t0) * 1000)} ms，输出目录：{out}")
    finally:
        svc.stop(timeout=5)
        asr.close()
        if tmp is not None:
            if args.keep:
                print(f"（--keep）保留临时目录：{out}")
            else:
                tmp.cleanup()

    passed = sum(1 for _n, ok, _d in checks if ok)
    total = len(checks)
    print(f"\n自检结果：{passed}/{total} 通过"
          + ("，全部通过" if passed == total else "，存在失败项"))
    return 0 if passed == total else 1


if __name__ == "__main__":
    sys.exit(main())
