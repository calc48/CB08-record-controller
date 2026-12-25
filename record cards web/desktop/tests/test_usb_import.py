"""USB 自动导入流水线测试。

覆盖：
    * 文件名清洗 / 配置解析与钳制 / 磁盘枚举（不依赖真卡）
    * 录音卡识别与按 basename 分组
    * 复制校验（大小 + SHA-256）、原子改名、同名不覆盖、断点续传
    * 复制中断保留 .part、删除前二次校验（源被改动则拒绝删除）
    * 本地 ASR HTTP 客户端：成功 / 空文本 / 非 JSON / HTTP 错误 / 服务不可达
    * 假录音卡 + mock ASR 的完整链路：发现 → 复制校验 → 删卡 → 转写 → 同名 txt
    * 去重（auto_delete 关闭时重复导入）、失败退避与手动重试、转写指数退避
    * 后台线程 start/stop 无僵尸线程
    * Web API（fastapi 未安装时跳过）
"""

import hashlib
import json
import os
import shutil
import sys
import tempfile
import threading
import time
import unittest
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from recorder import usb_import as U  # noqa: E402


# ---------------------------------------------------------------------------
# 测试辅助
# ---------------------------------------------------------------------------


def make_wav(path: Path, seconds: float = 0.4, rate: int = 16000,
             value: int = 0) -> Path:
    """生成合法 PCM 16k/16bit/单声道 WAV。"""
    path.parent.mkdir(parents=True, exist_ok=True)
    frames = int(rate * seconds)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(b"\x00\x00" * frames if value == 0
                      else (value.to_bytes(2, "little", signed=True) * frames))
    return path


def sha256_of(path: Path) -> str:
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def make_fake_card(root: Path, recordings=("noteA", "noteB")) -> Path:
    """构造假录音卡：<root>/record/<stem>.wav + .opus。"""
    rec_dir = Path(root) / "record"
    rec_dir.mkdir(parents=True, exist_ok=True)
    for i, stem in enumerate(recordings):
        make_wav(rec_dir / f"{stem}.wav", seconds=0.2,
                 value=(i + 1) * 1000)
        (rec_dir / f"{stem}.opus").write_bytes(
            f"opus-bytes-{stem}".encode() * 10)
    return Path(root)


class MockAsrServer:
    """可编排响应的 mock ASR 服务（实现固定契约）。"""

    def __init__(self):
        self.requests = []          # 收到的文件名
        self.script = []            # 依次消费的响应：(status, body_bytes)
        self.default = (200, json.dumps({"text": "默认转写结果"},
                                        ensure_ascii=False).encode())
        self.health_ok = True
        self.required_token = None
        self.auth_headers = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):  # 静音
                pass

            def _send(self, status, payload):
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

            def do_GET(self):
                if self.path == "/health" and outer.health_ok:
                    self._send(200, b'{"status":"ok"}')
                else:
                    self._send(503, b'{"error":"down"}')

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                body = self.rfile.read(length) if length else b""
                # 从 multipart 里粗取 filename
                name = ""
                marker = b'filename="'
                idx = body.find(marker)
                if idx >= 0:
                    end = body.find(b'"', idx + len(marker))
                    name = body[idx + len(marker):end].decode("utf-8", "replace")
                token = self.headers.get("X-ASR-Token")
                outer.auth_headers.append(token)
                if outer.required_token is not None and token != outer.required_token:
                    self._send(401, json.dumps({
                        "error": {"message": "缺少或错误的 X-ASR-Token 头",
                                  "code": "unauthorized"}},
                        ensure_ascii=False).encode())
                    return
                outer.requests.append(name)
                status, payload = (outer.script.pop(0) if outer.script
                                   else outer.default)
                self._send(status, payload)

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.httpd.server_address[1]
        self.url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.httpd.serve_forever,
                                       daemon=True)
        self.thread.start()

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()


def free_port() -> int:
    import socket
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def drain_transcribe(svc: U.UsbImportService, timeout: float = 8.0) -> None:
    """同步驱动转写队列（不启动后台线程，测试确定性更好）。"""
    deadline = time.time() + timeout
    while time.time() < deadline:
        item = svc._next_ready_item()
        if item is None:
            if svc.pending_count() == 0:
                return
            time.sleep(0.05)
            continue
        svc._run_transcribe(item)
    raise AssertionError("转写队列未在超时内清空")


# ---------------------------------------------------------------------------
# 基础单元测试
# ---------------------------------------------------------------------------


class TestHelpers(unittest.TestCase):
    def test_sanitize_filename(self):
        self.assertEqual(U.sanitize_filename("会议 记录 01.wav"),
                         "会议 记录 01.wav")
        self.assertEqual(U.sanitize_filename('a/b\\c:d*e?f"g<h>i|j.wav'),
                         "a_b_c_d_e_f_g_h_i_j.wav")
        self.assertEqual(U.sanitize_filename("trailing. . "),
                         "trailing")
        self.assertEqual(U.sanitize_filename("CON.wav"), "_CON.wav")
        self.assertEqual(U.sanitize_filename(""), "unnamed")
        long_name = "长" * 300 + ".wav"
        got = U.sanitize_filename(long_name)
        self.assertLessEqual(len(got), 190)
        self.assertTrue(got.endswith(".wav"))

    def test_config_roundtrip_and_clamp(self):
        self.assertEqual(U.UsbConfig().poll_interval, 30.0)
        cfg = U.UsbConfig.from_dict({
            "enabled": "false", "auto_delete": 0, "auto_transcribe": "on",
            "dry_run": "true",
            "asr_base_url": "http://192.168.1.9:18080/",
            "poll_interval": 0.01,      # 低于下限 → 钳到 0.5
            "asr_timeout": 1e9,         # 高于上限 → 钳到 3600
            "max_retries": 999,         # 钳到 20
            "history_limit": 1,         # 钳到 20
            "archive_dir_format": "../../evil",  # 非法 → 默认
            "watch_dir": "  D:\\tmp\\fakecard  ",
            "unknown_key": 1,
        })
        self.assertFalse(cfg.enabled)
        self.assertFalse(cfg.auto_delete)
        self.assertTrue(cfg.auto_transcribe)
        self.assertTrue(cfg.dry_run)
        self.assertFalse(cfg.can_delete)
        self.assertEqual(cfg.asr_base_url, "http://192.168.1.9:18080")
        self.assertEqual(cfg.watch_dir, "D:\\tmp\\fakecard")   # 去空白
        self.assertGreaterEqual(cfg.poll_interval, 0.5)
        self.assertLessEqual(cfg.asr_timeout, 3600)
        self.assertEqual(cfg.max_retries, 20)
        self.assertEqual(cfg.history_limit, 20)
        self.assertEqual(cfg.archive_dir_format, "%Y-%m-%d")

        with tempfile.TemporaryDirectory() as tmp:
            U.save_config(Path(tmp), cfg)
            loaded = U.load_config(Path(tmp))
            self.assertEqual(loaded.as_dict(), cfg.as_dict())
            # 带 UTF-8 BOM 的配置（Windows 记事本/PowerShell 常见）必须能读
            cfg_path = U.config_path(Path(tmp))
            cfg_path.write_text(
                json.dumps({"enabled": True, "auto_delete": False,
                            "auto_transcribe": False,
                            "poll_interval": 2.5}, ensure_ascii=False),
                encoding="utf-8-sig")
            bom_loaded = U.load_config(Path(tmp))
            self.assertTrue(bom_loaded.enabled)
            self.assertFalse(bom_loaded.auto_delete)   # 关键：不能被 BOM 打回默认
            self.assertEqual(bom_loaded.poll_interval, 2.5)

            # 损坏的配置文件 → 安全默认值（禁止自动删卡），而不是删卡默认值
            # 任何异常配置都不得让“删除类开关”为 true（发布级防护断言）
            bad_configs = ("{not json", "", "[]", "null", '{"enabled": 1',
                           "\x00\x01\x02", "true", '{"auto_delete": "garbage"',
                           "{\"enabled\": true,} ")
            for bad in bad_configs:
                cfg_path.write_text(bad, encoding="utf-8")
                # 同时断言：解析失败必须记录 ERROR（不静默）
                with self.assertLogs("recorder.usb_import", level="ERROR"):
                    safe = U.load_config(Path(tmp))
                self.assertFalse(safe.auto_delete,
                                 f"异常配置不得开启 auto_delete: {bad!r}")
                self.assertFalse(safe.can_delete,
                                 f"异常配置不得允许删除: {bad!r}")
                self.assertFalse(safe.enabled,
                                 f"异常配置不得自动启动: {bad!r}")
                self.assertTrue(safe.dry_run,
                                f"异常配置必须进入安全模式: {bad!r}")

    def test_list_removable_drives_never_raises(self):
        drives = U.list_removable_drives()
        self.assertIsInstance(drives, list)
        self.assertTrue(all(isinstance(d, Path) for d in drives))
        if not U.is_supported():
            self.assertEqual(drives, [])

    def test_wav_duration(self):
        with tempfile.TemporaryDirectory() as tmp:
            wav = make_wav(Path(tmp) / "a.wav", seconds=0.5)
            self.assertAlmostEqual(U.wav_duration(wav), 0.5, places=2)
            bad = Path(tmp) / "bad.wav"
            bad.write_bytes(b"not a wav")
            self.assertIsNone(U.wav_duration(bad))


class TestCardDiscovery(unittest.TestCase):
    def test_is_recording_card(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.assertFalse(U.is_recording_card(root))
            (root / "record").mkdir()
            self.assertTrue(U.is_recording_card(root))
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            make_wav(root / "loose.wav")
            self.assertTrue(U.is_recording_card(root))

    def test_enumerate_groups_by_basename(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_fake_card(Path(tmp), recordings=("noteA", "noteB"))
            rec_dir = root / "record"
            (rec_dir / "System Volume Information").mkdir()
            (rec_dir / "System Volume Information" / "x.wav").write_bytes(b"-")
            (rec_dir / "ignore.part").write_text("partial file")
            (rec_dir / "ignore.tmp").write_text("tmp")
            recs = U.enumerate_recordings(root)
            self.assertEqual([r.stem for r in recs], ["noteA", "noteB"])
            note_a = recs[0]
            self.assertEqual(sorted(p.suffix for p in note_a.files),
                             [".opus", ".wav"])
            self.assertEqual(note_a.primary.suffix, ".wav")
            self.assertGreater(note_a.total_size, 0)

    def test_enumerate_root_when_no_record_dir(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            make_wav(root / "one.wav")
            (root / "one.opus").write_bytes(b"x" * 10)
            recs = U.enumerate_recordings(root)
            self.assertEqual(len(recs), 1)
            self.assertEqual(recs[0].stem, "one")
            self.assertEqual(len(recs[0].files), 2)

    def test_card_media_root(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.assertEqual(U.card_media_root(root), root)
            (root / "record").mkdir()
            self.assertEqual(U.card_media_root(root), root / "record")


class TestCopyVerify(unittest.TestCase):
    def test_copy_ok_and_atomic(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = make_wav(Path(tmp) / "src" / "录音 一.wav")
            dst_dir = Path(tmp) / "out"
            target, sha, dup = U.copy_with_verify(src, dst_dir)
            self.assertFalse(dup)
            self.assertEqual(target.parent, dst_dir)
            self.assertEqual(sha, sha256_of(src))
            self.assertEqual(sha256_of(target), sha)
            self.assertFalse(target.with_name(target.name + ".part").exists())

    def test_copy_dedup_same_content(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = make_wav(Path(tmp) / "src" / "a.wav")
            dst_dir = Path(tmp) / "out"
            t1, sha1, dup1 = U.copy_with_verify(src, dst_dir)
            t2, sha2, dup2 = U.copy_with_verify(src, dst_dir)
            self.assertFalse(dup1)
            self.assertTrue(dup2)
            self.assertEqual(t1, t2)
            self.assertEqual(sha1, sha2)
            self.assertEqual(len(list(dst_dir.iterdir())), 1)

    def test_copy_name_collision_uses_suffix(self):
        with tempfile.TemporaryDirectory() as tmp:
            dst_dir = Path(tmp) / "out"
            dst_dir.mkdir()
            (dst_dir / "a.wav").write_bytes(b"different content")
            src = make_wav(Path(tmp) / "src" / "a.wav")
            target, _sha, dup = U.copy_with_verify(src, dst_dir)
            self.assertFalse(dup)
            self.assertEqual(target.name, "a(1).wav")
            self.assertEqual(sha256_of(target), sha256_of(src))

    def test_verify_failure_keeps_source_and_part(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = make_wav(Path(tmp) / "src" / "a.wav")
            dst_dir = Path(tmp) / "out"
            with mock.patch.object(U, "sha256_file",
                                   return_value="0" * 64):
                with self.assertRaises(U.VerifyError):
                    U.copy_with_verify(src, dst_dir)
            self.assertTrue(src.is_file())
            self.assertTrue((dst_dir / "a.wav.part").is_file())

    def test_copy_interrupted_keeps_part_and_source(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = make_wav(Path(tmp) / "src" / "a.wav", seconds=0.2)
            dst_dir = Path(tmp) / "out"
            # 让校验阶段读取 .part 抛 IOError → CopyInterrupted 带 part_path
            real = U.sha256_file

            def boom(path, **kw):
                if str(path).endswith(".part"):
                    raise OSError("模拟拔卡")
                return real(path, **kw)

            with mock.patch.object(U, "sha256_file", side_effect=boom):
                with self.assertRaises(U.CopyInterrupted) as ctx:
                    U.copy_with_verify(src, dst_dir)
            self.assertTrue(src.is_file())
            self.assertIsNotNone(ctx.exception.part_path)
            self.assertTrue(ctx.exception.part_path.is_file())

    def test_resume_from_existing_part(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = make_wav(Path(tmp) / "src" / "a.wav", seconds=0.5)
            data = src.read_bytes()
            dst_dir = Path(tmp) / "out"
            dst_dir.mkdir()
            part = dst_dir / "a.wav.part"
            part.write_bytes(data[:len(data) // 2])
            target, sha, dup = U.copy_with_verify(src, dst_dir)
            self.assertFalse(dup)
            self.assertEqual(target.read_bytes(), data)
            self.assertEqual(sha, hashlib.sha256(data).hexdigest())

    def test_delete_refuses_changed_source(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = make_wav(Path(tmp) / "a.wav")
            sha = sha256_of(src)
            size = src.stat().st_size
            with self.assertRaises(U.VerifyError):
                U.delete_verified_source(src, "0" * 64, expected_size=size)
            self.assertTrue(src.is_file())
            with self.assertRaises(U.VerifyError):
                U.delete_verified_source(src, sha, expected_size=size + 1)
            self.assertTrue(src.is_file())
            # 正常情况：校验通过才删除
            U.delete_verified_source(src, sha, expected_size=size)
            self.assertFalse(src.exists())


class TestHistoryStore(unittest.TestCase):
    def test_persist_and_query(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            store = U.HistoryStore(out, limit=5)
            rec = store.add_record({"kind": "import", "status": "ok",
                                    "stem": "a"})
            store.update_record(rec["id"], status="failed")
            store.mark_seen("abc" * 20, name="a.wav", size=10, local="x/a.wav")
            self.assertTrue(store.is_seen("abc" * 20))
            self.assertEqual(store.seen_entry("abc" * 20)["name"], "a.wav")
            hist = store.history(limit=10, kind="import")
            self.assertEqual(hist[0]["status"], "failed")

            # 重新加载后仍在
            store2 = U.HistoryStore(out, limit=5)
            self.assertTrue(store2.is_seen("abc" * 20))
            self.assertEqual(len(store2.records), 1)

            # limit 生效
            for i in range(10):
                store.add_record({"kind": "import", "status": "ok",
                                  "stem": f"s{i}"})
            self.assertLessEqual(len(store.records), 5)

    def test_concurrent_saves_do_not_lose_records_or_collide(self):
        """轮询/转写线程并发保存时，不能争抢 .tmp，也不能用旧快照覆盖新记录。"""
        with tempfile.TemporaryDirectory() as tmp, \
                self.assertNoLogs("recorder.usb_import", level="WARNING"):
            out = Path(tmp)
            store = U.HistoryStore(out, limit=200)
            barrier = threading.Barrier(4)
            errors = []
            per_thread = 15

            def worker(tag):
                try:
                    barrier.wait(3)
                    for i in range(per_thread):
                        store.add_record({"kind": "import", "status": "ok",
                                          "stem": f"{tag}-{i}"})
                except Exception as exc:  # pragma: no cover - 失败时供断言读取
                    errors.append(exc)

            threads = [threading.Thread(target=worker, args=(f"t{n}",))
                       for n in range(4)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(15)
            self.assertFalse(any(t.is_alive() for t in threads))
            self.assertEqual(errors, [])
            self.assertEqual(len(store.records), 4 * per_thread)
            loaded = U.HistoryStore(out, limit=200)
            self.assertEqual(len(loaded.records), 4 * per_thread)
            self.assertEqual(len({r["id"] for r in loaded.records}), 4 * per_thread)
            self.assertEqual(list(out.glob("*.tmp")), [])


# ---------------------------------------------------------------------------
# ASR 客户端
# ---------------------------------------------------------------------------


class TestLocalAsrClient(unittest.TestCase):
    def setUp(self):
        self.server = MockAsrServer()

    def tearDown(self):
        self.server.close()

    def test_transcribe_ok_and_health(self):
        with tempfile.TemporaryDirectory() as tmp:
            wav = make_wav(Path(tmp) / "中文 文件名.wav")
            client = U.LocalAsrClient(self.server.url, timeout=10)
            self.assertTrue(client.health())
            out = client.transcribe(wav)
            self.assertEqual(out["text"], "默认转写结果")
            self.assertEqual(self.server.requests, ["中文 文件名.wav"])

    def test_token_header_is_sent_and_clears_401(self):
        self.server.required_token = "test-asr-token"
        with tempfile.TemporaryDirectory() as tmp:
            wav = make_wav(Path(tmp) / "a.wav")
            with self.assertRaises(U.AsrHttpError) as ctx:
                U.LocalAsrClient(self.server.url).transcribe(wav)
            self.assertEqual(ctx.exception.status, 401)
            self.assertEqual(self.server.requests, [])

            client = U.LocalAsrClient(
                self.server.url, timeout=10, token="test-asr-token")
            out = client.transcribe(wav)
            self.assertEqual(out["text"], "默认转写结果")
            self.assertEqual(self.server.auth_headers, [None, "test-asr-token"])

    def test_empty_text(self):
        self.server.default = (200, b'{"text": ""}')
        with tempfile.TemporaryDirectory() as tmp:
            wav = make_wav(Path(tmp) / "a.wav")
            out = U.LocalAsrClient(self.server.url).transcribe(wav)
            self.assertEqual(out["text"], "")

    def test_no_speech_422_treated_as_empty_not_error(self):
        """服务对静音返回 422 + no_speech：是正常空结果，不能当失败抛异常。"""
        self.server.default = (422, json.dumps({
            "error": {"message": "音频是静音，未检测到人声",
                      "code": "no_speech",
                      "type": "invalid_request_error"}},
            ensure_ascii=False).encode())
        with tempfile.TemporaryDirectory() as tmp:
            wav = make_wav(Path(tmp) / "a.wav")
            out = U.LocalAsrClient(self.server.url).transcribe(wav)
            self.assertEqual(out["text"], "")
            self.assertTrue(out["no_speech"])

    def test_other_4xx_still_error(self):
        """非 no_speech 的 4xx 仍要按错误处理（不能被静音兜底吞掉）。"""
        self.server.default = (400, b'{"error":{"code":"decode_failed"}}')
        with tempfile.TemporaryDirectory() as tmp:
            wav = make_wav(Path(tmp) / "a.wav")
            with self.assertRaises(U.AsrHttpError):
                U.LocalAsrClient(self.server.url).transcribe(wav)

    def test_bad_json(self):
        self.server.default = (200, b"<html>not json</html>")
        with tempfile.TemporaryDirectory() as tmp:
            wav = make_wav(Path(tmp) / "a.wav")
            with self.assertRaises(U.AsrBadResponse):
                U.LocalAsrClient(self.server.url).transcribe(wav)

    def test_http_error_5xx(self):
        self.server.default = (500, b'{"error":"model crash"}')
        with tempfile.TemporaryDirectory() as tmp:
            wav = make_wav(Path(tmp) / "a.wav")
            with self.assertRaises(U.AsrHttpError) as ctx:
                U.LocalAsrClient(self.server.url).transcribe(wav)
            self.assertEqual(ctx.exception.status, 500)

    def test_unavailable(self):
        url = f"http://127.0.0.1:{free_port()}"
        with tempfile.TemporaryDirectory() as tmp:
            wav = make_wav(Path(tmp) / "a.wav")
            client = U.LocalAsrClient(url, timeout=1.0)
            self.assertFalse(client.health())
            with self.assertRaises(U.AsrUnavailable):
                client.transcribe(wav)


# ---------------------------------------------------------------------------
# 完整流水线（假录音卡 + mock ASR）
# ---------------------------------------------------------------------------


class TestServicePipeline(unittest.TestCase):
    def setUp(self):
        self.server = MockAsrServer()
        self._tmp = tempfile.TemporaryDirectory()
        self.base = Path(self._tmp.name)
        self.out = self.base / "downloads"
        self.card = make_fake_card(self.base / "fakecard",
                                   recordings=("noteA", "noteB"))

    def tearDown(self):
        self.server.close()
        self._tmp.cleanup()

    def make_service(self, **kwargs):
        cfg = kwargs.pop("cfg", None) or U.UsbConfig(
            auto_delete=True, auto_transcribe=True,
            archive_by_date=False, poll_interval=0.5,
            asr_base_url=self.server.url, asr_timeout=5,
            retry_base_delay=0.2, retry_max_delay=1.0, max_retries=3,
        )
        client = U.LocalAsrClient(self.server.url, timeout=5)
        events = []
        svc = U.UsbImportService(
            self.out, config=cfg,
            drive_provider=lambda: [self.card],
            asr_client=client,
            event_cb=events.append,
            **kwargs)
        svc.events = events
        return svc

    def test_apply_config_masks_preserves_and_clears_asr_token(self):
        svc = self.make_service()
        secret = "dummy-asr-token-for-test"
        safe = svc.apply_config({"asr_token": secret})
        self.assertEqual(safe["asr_token"], "")
        self.assertTrue(safe["asr_token_configured"])
        self.assertNotIn(secret, json.dumps(safe))
        self.assertEqual(svc.cfg.asr_token, secret)
        self.assertEqual(svc._asr_client.token, secret)
        saved = json.loads((self.out / ".usb_config.json")
                           .read_text(encoding="utf-8"))
        self.assertEqual(saved["asr_token"], secret)

        # 只改其他配置或密码框提交空字符串时保留旧令牌
        safe2 = svc.apply_config({"poll_interval": 45, "asr_token": ""})
        self.assertEqual(svc.cfg.asr_token, secret)
        self.assertEqual(svc._asr_client.token, secret)
        self.assertTrue(safe2["asr_token_configured"])

        # 显式清除
        safe3 = svc.apply_config({"clear_asr_token": True})
        self.assertEqual(svc.cfg.asr_token, "")
        self.assertEqual(svc._asr_client.token, "")
        self.assertFalse(safe3["asr_token_configured"])

    def test_full_pipeline_import_delete_transcribe(self):
        svc = self.make_service()
        summary = svc.scan_once()
        self.assertEqual(summary["drives"], [str(self.card)])
        self.assertEqual(len(summary["cards"]), 1)
        self.assertEqual(summary["cards"][0]["recordings"], 2)
        self.assertEqual(summary["duplicates"], 0)
        self.assertEqual(summary["failed"], 0)
        self.assertEqual(len(summary["imported"]), 2)
        self.assertEqual(summary["deleted"], 4)  # 2 组 × (wav+opus)

        # 卡上文件已全部删除
        left = [p.name for p in (self.card / "record").iterdir()]
        self.assertEqual(left, [])

        # 本地文件 + 校验
        local_wavs = sorted(self.out.glob("*.wav"))
        self.assertEqual(len(local_wavs), 2)
        for wav in local_wavs:
            self.assertFalse(wav.with_name(wav.name + ".part").exists())

        # 转写：同名 txt 内容正确
        drain_transcribe(svc)
        self.assertEqual(svc.pending_count(), 0)
        for wav in local_wavs:
            txt = wav.with_suffix(".txt")
            self.assertTrue(txt.is_file(), f"缺少 {txt}")
            self.assertEqual(txt.read_text(encoding="utf-8").strip(),
                             "默认转写结果")
            meta = json.loads(wav.with_suffix(".meta.json")
                              .read_text(encoding="utf-8"))
            self.assertEqual(meta["status"], "ok")
            self.assertEqual(meta["source"], wav.name)
            self.assertEqual(meta["sha256"], sha256_of(wav))
            self.assertFalse(txt.read_bytes().startswith(b"\xef\xbb\xbf"))
            # 兼容现有前端的 .transcript.json
            tr = json.loads(wav.with_suffix(".transcript.json")
                            .read_text(encoding="utf-8"))
            self.assertEqual(tr["text"], "默认转写结果")
            self.assertEqual(tr["txt"], txt.name)

        # 状态与历史
        status = svc.status()
        self.assertFalse(status["running"])       # 未启动线程
        self.assertEqual(status["stats"]["imported"], 2)
        self.assertEqual(status["stats"]["transcribed"], 2)
        self.assertEqual(status["stats"]["deleted"], 4)
        kinds = [r["kind"] for r in svc.history_records(limit=20)]
        self.assertIn("import", kinds)
        self.assertIn("transcribe", kinds)
        ok_imports = [r for r in svc.history_records(limit=50)
                      if r["kind"] == "import" and r["status"] == "ok"]
        self.assertEqual(len(ok_imports), 2)
        # 事件流包含关键事件
        names = [e.get("event") for e in svc.events]
        self.assertIn("card_detected", names)
        self.assertIn("import_done", names)
        self.assertIn("transcribe_done", names)

        # 第二次扫描：卡已空，不再导入
        summary2 = svc.scan_once()
        self.assertEqual(summary2["imported"], [])
        self.assertEqual(summary2["recordings"], 0)

    def test_auto_delete_off_keeps_source_and_dedupes(self):
        cfg = U.UsbConfig(auto_delete=False, auto_transcribe=False,
                          archive_by_date=False, poll_interval=0.5)
        svc = self.make_service(cfg=cfg)
        summary = svc.scan_once()
        self.assertEqual(len(summary["imported"]), 2)
        self.assertEqual(summary["deleted"], 0)
        self.assertEqual(len(list((self.card / "record").iterdir())), 4)
        files_after_first = sorted(p.name for p in self.out.iterdir())
        before = len([r for r in svc.history_records(limit=100)
                      if r["kind"] == "import"])

        # 同一进程内再扫一次：已处理成功 → 直接跳过，不重复哈希/复制
        summary2 = svc.scan_once()
        self.assertEqual(summary2["imported"], [])
        self.assertEqual(summary2["deleted"], 0)
        self.assertEqual(sorted(p.name for p in self.out.iterdir()),
                         files_after_first)
        after = len([r for r in svc.history_records(limit=100)
                     if r["kind"] == "import"])
        self.assertEqual(before, after)  # 不重复建记录
        # 卡上文件保持不动（auto_delete=False）
        self.assertEqual(len(list((self.card / "record").iterdir())), 4)

    def test_dedupe_across_drive_reinsert(self):
        """同一张卡拔插（新 service 实例）也按 SHA-256 去重。"""
        cfg = U.UsbConfig(auto_delete=False, auto_transcribe=False,
                          archive_by_date=False)
        svc = self.make_service(cfg=cfg)
        svc.scan_once()
        names = sorted(p.name for p in self.out.iterdir())

        svc2 = self.make_service(cfg=cfg)  # 模拟应用重启后重新插卡
        summary = svc2.scan_once()
        self.assertEqual(summary["duplicates"], 2)
        self.assertEqual(sorted(p.name for p in self.out.iterdir()), names)

    def test_import_failure_backoff_and_retry(self):
        svc = self.make_service(cfg=U.UsbConfig(
            auto_delete=True, auto_transcribe=False,
            archive_by_date=False, retry_base_delay=60, retry_max_delay=60))
        real_copy = U.copy_with_verify

        def failing_copy(src, dst_dir, **kw):
            raise U.VerifyError("模拟校验失败")

        with mock.patch.object(U, "copy_with_verify", side_effect=failing_copy):
            summary = svc.scan_once()
        self.assertEqual(summary["failed"], 2)
        self.assertEqual(summary["imported"], [])
        # 源文件全部保留
        self.assertEqual(len(list((self.card / "record").iterdir())), 4)

        # 退避期内：不再尝试（历史记录数不增加）
        before = len(svc.history_records(limit=100))
        with mock.patch.object(U, "copy_with_verify", side_effect=failing_copy):
            svc.scan_once()
        self.assertEqual(len(svc.history_records(limit=100)), before)

        # 手动重试清空退避后，正常复制成功
        retried = svc.retry_failed()
        self.assertEqual(retried["cleared_import_failures"], 2)
        summary2 = svc.scan_once()
        self.assertEqual(len(summary2["imported"]), 2)
        self.assertTrue(real_copy is not None)

    def test_transcribe_retry_with_backoff_then_success(self):
        self.server.script = [
            (500, b'{"error":"model loading"}'),
        ]
        self.server.default = (200, json.dumps(
            {"text": "重试后的文本"}, ensure_ascii=False).encode())
        # 用单条录音，便于精确断言状态机
        card = make_fake_card(self.base / "card1", recordings=("onlyOne",))
        svc = self.make_service()
        svc._drive_provider = lambda: [card]
        svc.scan_once()
        # 第一次转写：500 → pending 重试（不退化为 failed）
        item = svc._next_ready_item()
        self.assertIsNotNone(item)
        svc._run_transcribe(item)
        self.assertEqual(svc.pending_count(), 1)
        pend = [r for r in svc.history_records(limit=50)
                if r["kind"] == "transcribe" and r["status"] == "pending"]
        self.assertTrue(pend)
        # 等待退避后第二次成功
        time.sleep(0.3)
        drain_transcribe(svc, timeout=5)
        self.assertEqual(svc.pending_count(), 0)
        txts = list(self.out.glob("*.txt"))
        self.assertEqual(len(txts), 1)
        self.assertIn("重试后的文本", txts[0].read_text(encoding="utf-8"))

    def test_transcribe_empty_result_no_txt(self):
        self.server.default = (200, b'{"text":"   "}')
        svc = self.make_service()
        svc.scan_once()
        drain_transcribe(svc)
        txts = list(self.out.glob("*.txt"))
        self.assertEqual(txts, [])  # 不生成空 txt 冒充成功
        metas = list(self.out.glob("*.meta.json"))
        self.assertEqual(len(metas), 2)
        for m in metas:
            meta = json.loads(m.read_text(encoding="utf-8"))
            self.assertEqual(meta["status"], "empty_result")
        empty_recs = [r for r in svc.history_records(limit=50)
                      if r["kind"] == "transcribe"
                      and r["status"] == "empty_result"]
        self.assertEqual(len(empty_recs), 2)

    def test_watch_dir_used_as_card_root(self):
        """usb.watch_dir 生效：不枚举真实磁盘，只处理指定目录（无卡环境演练）。"""
        cfg = U.UsbConfig(auto_delete=False, auto_transcribe=False,
                          archive_by_date=False, watch_dir=str(self.card))
        # drive_provider 故意返回空，证明用的是 watch_dir 而不是真实盘
        svc = U.UsbImportService(
            self.out, config=cfg, drive_provider=lambda: [],
            asr_client=U.LocalAsrClient(self.server.url, timeout=5))
        summary = svc.scan_once()
        self.assertEqual(summary["drives"], [str(self.card)])
        self.assertEqual(len(summary["imported"]), 2)
        self.assertEqual(svc.status()["card_present"], True)
        # 目录不存在时安全返回空，不抛异常
        cfg.watch_dir = str(self.base / "not-exist")
        svc.apply_config(cfg.as_dict())
        self.assertEqual(svc.scan_once()["drives"], [])

    def test_no_speech_counts_as_empty_not_failed(self):
        """静音（422 no_speech）走 empty_result：不计失败、写 no_speech 元数据。"""
        self.server.default = (422, json.dumps({
            "error": {"message": "音频是静音，未检测到人声",
                      "code": "no_speech"}}, ensure_ascii=False).encode())
        svc = self.make_service()
        svc.scan_once()
        drain_transcribe(svc)
        self.assertEqual(list(self.out.glob("*.txt")), [])
        metas = list(self.out.glob("*.meta.json"))
        self.assertEqual(len(metas), 2)
        for m in metas:
            meta = json.loads(m.read_text(encoding="utf-8"))
            self.assertEqual(meta["status"], "empty_result")
            self.assertTrue(meta["no_speech"])
        empty_recs = [r for r in svc.history_records(limit=50)
                      if r["kind"] == "transcribe"
                      and r["status"] == "empty_result"]
        self.assertEqual(len(empty_recs), 2)
        stats = svc.status()["stats"]
        self.assertEqual(stats["failed"], 0)
        self.assertEqual(stats["empty"], 2)

    def test_transcribe_unavailable_goes_pending_without_crash(self):
        url = f"http://127.0.0.1:{free_port()}"
        cfg = U.UsbConfig(auto_delete=True, auto_transcribe=True,
                          archive_by_date=False, max_retries=2,
                          retry_base_delay=0.2, retry_max_delay=0.4)
        client = U.LocalAsrClient(url, timeout=0.5)
        svc = U.UsbImportService(self.out, config=cfg,
                                 drive_provider=lambda: [self.card],
                                 asr_client=client)
        svc.scan_once()
        self.assertEqual(svc.pending_count(), 2)
        # 音频已安全落盘（导入不受 ASR 影响）
        self.assertEqual(len(list(self.out.glob("*.wav"))), 2)
        # 手动驱动一次失败 → 仍在 pending 重试
        item = svc._next_ready_item()
        svc._run_transcribe(item)
        self.assertGreaterEqual(svc.pending_count(), 1)
        status = svc.status()
        self.assertGreaterEqual(status["queue"]["pending"], 1)

    def test_service_start_stop_no_zombie_threads(self):
        svc = self.make_service()
        svc.start()
        time.sleep(0.3)
        self.assertTrue(svc.is_running())
        self.assertTrue(svc.status()["listening"])
        svc.stop(timeout=5)
        self.assertFalse(svc.is_running())
        alive = [t.name for t in threading.enumerate()
                 if t.name.startswith("usb-import")]
        self.assertEqual(alive, [])

    def test_plug_unplug_state_transitions(self):
        """模拟真卡拔插：未插卡 → 插卡导入 → 拔卡 → 重插按 SHA 去重。"""
        drives = []
        svc = U.UsbImportService(
            self.out,
            config=U.UsbConfig(auto_delete=False, auto_transcribe=False,
                               archive_by_date=False, poll_interval=0.5),
            drive_provider=lambda: list(drives))
        events = []
        svc.event_cb = events.append
        svc.start()
        try:
            def wait_until(pred, timeout=8.0):
                deadline = time.time() + timeout
                while time.time() < deadline:
                    if pred():
                        return True
                    time.sleep(0.05)
                return False

            self.assertTrue(wait_until(
                lambda: svc.status()["last_scan_at"] > 0
                and not svc.status()["card_present"]))
            # 插卡
            drives.append(self.card)
            self.assertTrue(wait_until(
                lambda: svc.status()["card_present"]
                and svc.status()["recordings"] == 2))
            self.assertEqual(svc.status()["drive"], str(self.card))
            self.assertTrue(wait_until(
                lambda: len(list(self.out.glob("*.wav"))) == 2))
            ev_names = [e.get("event") for e in events]
            self.assertIn("drive_insert", ev_names)
            self.assertIn("card_detected", ev_names)
            # 拔卡
            drives.clear()
            self.assertTrue(wait_until(
                lambda: not svc.status()["card_present"]))
            self.assertIsNone(svc.status()["drive"])
            ev_names = [e.get("event") for e in events]
            self.assertIn("drive_remove", ev_names)
            self.assertIn("card_absent", ev_names)
            # 重插：卡上文件仍在（auto_delete=False），应命中已导入而不复制副本
            names_before = sorted(p.name for p in self.out.iterdir())
            drives.append(self.card)
            self.assertTrue(wait_until(
                lambda: svc.status()["stats"]["duplicates"] >= 2))
            self.assertEqual(sorted(p.name for p in self.out.iterdir()),
                             names_before)
            self.assertEqual(len(list((self.card / "record").iterdir())), 4)
        finally:
            svc.stop(timeout=5)

    def test_dry_run_never_deletes(self):
        """安全模式：即使 auto_delete=True 也绝不删除卡上文件。"""
        cfg = U.UsbConfig(auto_delete=True, dry_run=True,
                          auto_transcribe=False, archive_by_date=False,
                          poll_interval=0.5)
        self.assertFalse(cfg.can_delete)
        svc = self.make_service(cfg=cfg)
        summary = svc.scan_once()
        self.assertEqual(len(summary["imported"]), 2)
        self.assertEqual(summary["deleted"], 0)
        self.assertEqual(len(list((self.card / "record").iterdir())), 4)
        status = svc.status()
        self.assertTrue(status["dry_run"])
        self.assertTrue(status["config"]["dry_run"])
        imports = [r for r in svc.history_records(limit=50)
                   if r["kind"] == "import"]
        self.assertTrue(imports)
        self.assertTrue(all(r.get("dry_run") is True for r in imports))
        self.assertIn("delete_skipped_dry_run",
                      [e.get("event") for e in svc.events])
        # 再扫一次仍不删（重复导入同样不删）
        summary2 = svc.scan_once()
        self.assertEqual(summary2["deleted"], 0)
        self.assertEqual(len(list((self.card / "record").iterdir())), 4)

    def test_apply_config_dry_run_roundtrip(self):
        svc = self.make_service()
        cfg = svc.apply_config({"dry_run": True, "auto_delete": True})
        self.assertTrue(cfg["dry_run"])
        self.assertTrue(cfg["auto_delete"])
        self.assertFalse(svc.cfg.can_delete)
        self.assertTrue(U.load_config(self.out).dry_run)
        # 关闭安全模式后才允许删除
        cfg2 = svc.apply_config({"dry_run": False})
        self.assertTrue(svc.cfg.can_delete)
        self.assertFalse(cfg2["dry_run"])

    def test_config_apply_and_status(self):
        svc = self.make_service()
        cfg = svc.apply_config({"enabled": False, "auto_delete": False,
                                "poll_interval": 0.01, "asr_base_url":
                                "http://127.0.0.1:19999/"})
        self.assertFalse(cfg["enabled"])
        self.assertFalse(cfg["auto_delete"])
        self.assertGreaterEqual(cfg["poll_interval"], 0.5)
        self.assertEqual(cfg["asr_base_url"], "http://127.0.0.1:19999")
        # 落盘
        loaded = U.load_config(self.out)
        self.assertFalse(loaded.enabled)
        status = svc.status()
        self.assertEqual(status["config"]["enabled"], False)
        self.assertEqual(status["output_dir"], str(self.out.resolve()))


# ---------------------------------------------------------------------------
# Web API（沿用现有 TestClient 风格）
# ---------------------------------------------------------------------------

try:
    from fastapi.testclient import TestClient
    HAS_FASTAPI = True
except ImportError:  # pragma: no cover
    HAS_FASTAPI = False


@unittest.skipUnless(HAS_FASTAPI, "未安装 fastapi/httpx")
class TestUsbWebApi(unittest.TestCase):
    def setUp(self):
        from recorder import web
        self.server = MockAsrServer()
        self._tmp = tempfile.TemporaryDirectory()
        self.base = Path(self._tmp.name)
        self.out = self.base / "downloads"
        self.card = make_fake_card(self.base / "fakecard",
                                   recordings=("noteA",))
        self.app = web.create_app(self.out)
        self.client = TestClient(self.app)
        svc = self.app.state.usb_service
        # 注入假卡 + mock ASR，避免碰到真实 E: 盘
        svc._drive_provider = lambda: [self.card]
        svc._asr_client = U.LocalAsrClient(self.server.url, timeout=5)
        svc.cfg.asr_base_url = self.server.url
        svc.cfg.archive_by_date = False
        svc.cfg.auto_delete = True
        svc.cfg.auto_transcribe = False   # API 测试不启动后台线程
        self.svc = svc

    def tearDown(self):
        try:
            self.svc.stop(timeout=2)
        except Exception:
            pass
        self.server.close()
        self._tmp.cleanup()

    def test_status_endpoint(self):
        r = self.client.get("/api/usb/status")
        self.assertEqual(r.status_code, 200)
        data = r.json()
        self.assertIn("config", data)
        self.assertIn("queue", data)
        self.assertIn("supported", data)
        self.assertEqual(data["output_dir"], str(self.out.resolve()))

    def test_config_get_and_post(self):
        r = self.client.get("/api/usb/config")
        self.assertEqual(r.status_code, 200)
        self.assertIn("asr_base_url", r.json())
        r2 = self.client.post("/api/usb/config", json={
            "auto_delete": False, "poll_interval": 7,
            "asr_base_url": self.server.url,
        })
        self.assertEqual(r2.status_code, 200)
        self.assertFalse(r2.json()["auto_delete"])
        self.assertEqual(r2.json()["poll_interval"], 7.0)
        # 非法值被钳制而不是 500
        r3 = self.client.post("/api/usb/config",
                              json={"poll_interval": -5,
                                    "asr_base_url": "not-a-url"})
        self.assertEqual(r3.status_code, 200)
        self.assertGreaterEqual(r3.json()["poll_interval"], 0.5)
        self.assertTrue(r3.json()["asr_base_url"].startswith("http://"))

    def test_asr_token_masked_and_enables_authenticated_transcription(self):
        secret = "dummy-api-asr-token"
        self.server.required_token = secret
        r = self.client.post("/api/usb/config", json={
            "asr_token": secret, "auto_transcribe": True,
            "auto_delete": False, "asr_base_url": self.server.url,
        })
        self.assertEqual(r.status_code, 200, r.text)
        cfg = r.json()
        self.assertEqual(cfg["asr_token"], "")
        self.assertTrue(cfg["asr_token_configured"])
        self.assertNotIn(secret, r.text)
        for path in ("/api/usb/config", "/api/usb/status"):
            resp = self.client.get(path)
            self.assertNotIn(secret, resp.text)
            self.assertTrue(resp.json()["asr_token_configured"] if path.endswith("config")
                            else resp.json()["config"]["asr_token_configured"])

        r2 = self.client.post("/api/usb/scan", json={})
        self.assertEqual(r2.status_code, 200, r2.text)
        self.assertEqual(len(r2.json()["imported"]), 1)
        drain_transcribe(self.svc)
        self.assertEqual(self.svc.pending_count(), 0)
        self.assertEqual(self.server.auth_headers, [secret])
        wavs = list(self.out.glob("*.wav"))
        self.assertEqual(len(wavs), 1)
        self.assertTrue(wavs[0].with_suffix(".txt").is_file())
        hist = self.client.get("/api/usb/history?limit=20").json()
        self.assertTrue(any(rec.get("kind") == "transcribe"
                            and rec.get("status") == "ok" for rec in hist))

        # 保存其他配置时，不提交 asr_token 不会把旧令牌清掉
        r3 = self.client.post("/api/usb/config", json={"poll_interval": 33})
        self.assertEqual(r3.status_code, 200)
        self.assertTrue(r3.json()["asr_token_configured"])
        self.assertEqual(self.svc._asr_client.token, secret)
        # 显式清除后才移除
        r4 = self.client.post("/api/usb/config", json={"clear_asr_token": True})
        self.assertFalse(r4.json()["asr_token_configured"])
        self.assertEqual(self.svc._asr_client.token, "")

    def test_scan_endpoint_and_history(self):
        r = self.client.post("/api/usb/scan", json={})
        self.assertEqual(r.status_code, 200)
        data = r.json()
        self.assertEqual(len(data["imported"]), 1)
        self.assertEqual(data["deleted"], 2)
        # 卡上文件已删除；本地落盘
        self.assertEqual(list((self.card / "record").iterdir()), [])
        self.assertEqual(len(list(self.out.glob("*.wav"))), 1)

        r2 = self.client.get("/api/usb/history?limit=10")
        self.assertEqual(r2.status_code, 200)
        hist = r2.json()
        self.assertTrue(any(h["kind"] == "import" and h["status"] == "ok"
                            for h in hist))

        r3 = self.client.post("/api/usb/retry", json={})
        self.assertEqual(r3.status_code, 200)
        self.assertIn("requeued_transcribe", r3.json())

    def test_scan_disabled_returns_empty(self):
        self.client.post("/api/usb/config", json={"enabled": False})
        r = self.client.post("/api/usb/scan", json={})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json()["imported"], [])
        # 未启用时不应删除卡上文件
        self.assertEqual(len(list((self.card / "record").iterdir())), 2)

    def test_dry_run_config_and_scan_never_deletes(self):
        r = self.client.post("/api/usb/config",
                             json={"dry_run": True, "auto_delete": True})
        self.assertEqual(r.status_code, 200)
        self.assertTrue(r.json()["dry_run"])
        self.assertTrue(r.json()["auto_delete"])
        self.assertTrue(self.client.get("/api/usb/config").json()["dry_run"])
        r2 = self.client.post("/api/usb/scan", json={})
        self.assertEqual(r2.status_code, 200)
        self.assertEqual(r2.json()["deleted"], 0)
        self.assertEqual(len(list((self.card / "record").iterdir())), 2)
        status = self.client.get("/api/usb/status").json()
        self.assertTrue(status["dry_run"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
