"""设备层（Recorder）异步逻辑测试。
用 FakeTransport 模拟 CB08 应答，端到端验证：
    - 请求/应答匹配（电量）
    - 多帧文件列表组装 + CMD=18 收尾 / 无 18 空闲收尾
    - 下载会话：2-3 → 2-4×N → 2-5 code0 写盘
    - 候选名回退：优先 .opus（设备实际存储格式），code=1 时自动改试 .wav
    - 删除应答与旧固件无应答兼容
"""
import asyncio
import struct
import sys
import tempfile
import unittest
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from recorder import protocol as P
from recorder.device import Recorder
class FakeTransport:
    """替代 BleTransport：把上行帧交给 handler，handler 返回应答帧列表。"""
    def __init__(self, recorder: Recorder, handler) -> None:
        self._recorder = recorder
        self._handler = handler
        self._seq = 0
        self.is_connected = True
        self.atomic_frames = []  # 记录被要求整帧单写的帧
    async def write_frame(self, frame: bytes, *, atomic: bool = False):
        if atomic:
            self.atomic_frames.append(frame)
        data = frame[6:]
        type_, cmd, body = data[0], data[1], data[2:]
        for resp_data in self._handler(type_, cmd, body) or []:
            self._seq = (self._seq + 1) & 0xFF
            resp = P.build_frame(self._seq, resp_data)
            # 模拟 BLE 通知分片：每 20B 一段
            for i in range(0, len(resp), 20):
                self._recorder._feed_main(resp[i:i + 20])
    async def disconnect(self):
        self.is_connected = False
def make_recorder(handler, tmpdir) -> Recorder:
    rec = Recorder(output_dir=Path(tmpdir))
    rec.transport = FakeTransport(rec, handler)
    rec._loop = asyncio.get_event_loop()
    return rec
def entry_bytes(duration, size, name):
    return struct.pack(">II", duration, size) + \
        name.encode().ljust(20, b"\x00")
class TestRecorder(unittest.IsolatedAsyncioTestCase):
    async def test_battery_request_response(self):
        def handler(type_, cmd, body):
            if (type_, cmd) == (P.TYPE_CONTROL, P.CTRL_GET_BATTERY):
                return [bytes([P.TYPE_CONTROL, P.CTRL_BATTERY_RESP, 85])]
        with tempfile.TemporaryDirectory() as tmp:
            rec = make_recorder(handler, tmp)
            rec._loop = asyncio.get_running_loop()
            self.assertEqual(await rec.get_battery(), 85)
    async def test_file_list_multi_frame_with_done(self):
        def handler(type_, cmd, body):
            if (type_, cmd) == (P.TYPE_FILE, P.FILE_LIST_REQ):
                f1 = bytes([P.TYPE_FILE, P.FILE_LIST_DATA]) + \
                    struct.pack(">I", 1) + \
                    entry_bytes(75, 38444, "note20260710-162938.")
                f2 = bytes([P.TYPE_FILE, P.FILE_LIST_DATA]) + \
                    struct.pack(">I", 1) + \
                    entry_bytes(10, 5000, "note20260711-090000.")
                done = bytes([P.TYPE_FILE, P.FILE_LIST_DONE, 0])
                return [f1, f2, done]
        with tempfile.TemporaryDirectory() as tmp:
            rec = make_recorder(handler, tmp)
            rec._loop = asyncio.get_running_loop()
            files = await rec.get_file_list(timeout=3)
            self.assertEqual([f.name for f in files],
                             ["note20260710-162938.", "note20260711-090000."])
    async def test_file_list_idle_fallback_without_done(self):
        """旧固件不发 CMD=18：空闲 1.2s 后返回已累积列表。"""
        def handler(type_, cmd, body):
            if (type_, cmd) == (P.TYPE_FILE, P.FILE_LIST_REQ):
                return [bytes([P.TYPE_FILE, P.FILE_LIST_DATA]) +
                        struct.pack(">I", 1) +
                        entry_bytes(5, 100, "a.")]
        with tempfile.TemporaryDirectory() as tmp:
            rec = make_recorder(handler, tmp)
            rec._loop = asyncio.get_running_loop()
            files = await rec.get_file_list(timeout=5)
            self.assertEqual(len(files), 1)
    async def test_download_opus_first_and_atomic_write(self):
        """设备实际存 .opus：优先请求 .opus，写盘用同名 .opus，2-2 整帧单写 36B。"""
        payload = b"OpusHead" + b"x" * 40
        def handler(type_, cmd, body):
            if (type_, cmd) == (P.TYPE_FILE, P.FILE_IMPORT_REQ):
                name = body[4:].split(b"\x00", 1)[0].decode()
                start = bytes([P.TYPE_FILE, P.FILE_IMPORT_START]) + \
                    name.encode()
                chunks = [bytes([P.TYPE_FILE, P.FILE_DATA]) + payload[i:i+16]
                          for i in range(0, len(payload), 16)]
                end = bytes([P.TYPE_FILE, P.FILE_IMPORT_END,
                             P.IMPORT_END_OK])
                return [start] + chunks + [end]
        with tempfile.TemporaryDirectory() as tmp:
            rec = make_recorder(handler, tmp)
            rec._loop = asyncio.get_running_loop()
            entry = P.FileEntry(duration=1, size=len(payload),
                                name="note20260710-162938.")
            result = await rec.download(entry)
            self.assertEqual(result.filename, "note20260710-162938.opus")
            self.assertEqual(result.data, payload)
            self.assertFalse(result.is_wav)
            self.assertTrue(result.path.exists())
            self.assertEqual(result.path.read_bytes(), payload)
            # 2-2 请求帧必须走整帧单写路径且为 36B
            self.assertEqual(len(rec.transport.atomic_frames), 1)
            self.assertEqual(len(rec.transport.atomic_frames[0]), 36)
    async def test_download_candidate_fallback(self):
        """.opus 返回 code=1（不存在）后自动改试 .wav。"""
        requested = []
        payload = b"RIFF" + struct.pack("<I", 36) + b"WAVE" + b"x" * 32
        def handler(type_, cmd, body):
            if (type_, cmd) == (P.TYPE_FILE, P.FILE_IMPORT_REQ):
                name = body[4:].split(b"\x00", 1)[0].decode()
                requested.append(name)
                if name.endswith(".opus"):
                    return [bytes([P.TYPE_FILE, P.FILE_IMPORT_END,
                                   P.IMPORT_END_NOT_FOUND])]
                start = bytes([P.TYPE_FILE, P.FILE_IMPORT_START]) + \
                    name.encode()
                data = bytes([P.TYPE_FILE, P.FILE_DATA]) + payload
                end = bytes([P.TYPE_FILE, P.FILE_IMPORT_END,
                             P.IMPORT_END_OK])
                return [start, data, end]
        with tempfile.TemporaryDirectory() as tmp:
            rec = make_recorder(handler, tmp)
            rec._loop = asyncio.get_running_loop()
            entry = P.FileEntry(duration=1, size=len(payload), name="a.")
            result = await rec.download(entry)
            self.assertEqual(requested, ["a.opus", "a.wav"])
            self.assertEqual(result.data, payload)
            self.assertEqual(result.filename, "a.wav")
    async def test_download_resume_no_fallback(self):
        """offset>0 续传时 code=1 不应换候选名，直接报错。"""
        requested = []
        def handler(type_, cmd, body):
            if (type_, cmd) == (P.TYPE_FILE, P.FILE_IMPORT_REQ):
                requested.append(body[4:].split(b"\x00", 1)[0].decode())
                return [bytes([P.TYPE_FILE, P.FILE_IMPORT_END,
                               P.IMPORT_END_NOT_FOUND])]
        with tempfile.TemporaryDirectory() as tmp:
            rec = make_recorder(handler, tmp)
            rec._loop = asyncio.get_running_loop()
            entry = P.FileEntry(duration=1, size=32, name="a.")
            from recorder.device import FileNotFoundOnDevice
            with self.assertRaises(FileNotFoundOnDevice):
                await rec.download(entry, offset=1024)
            self.assertEqual(requested, ["a.opus"])  # 只试一个名字
    async def test_segment_download_frame(self):
        captured = {}
        def handler(type_, cmd, body):
            if (type_, cmd) == (P.TYPE_FILE, P.FILE_IMPORT_SEG):
                captured["start"], captured["end"] = \
                    struct.unpack_from("<II", body, 0)
                return [bytes([P.TYPE_FILE, P.FILE_IMPORT_START]) + b"a.wav",
                        bytes([P.TYPE_FILE, P.FILE_DATA]) + b"seg",
                        bytes([P.TYPE_FILE, P.FILE_IMPORT_END,
                               P.IMPORT_END_OK])]
        with tempfile.TemporaryDirectory() as tmp:
            rec = make_recorder(handler, tmp)
            rec._loop = asyncio.get_running_loop()
            entry = P.FileEntry(duration=1, size=3, name="a.")
            result = await rec.download_segment(entry, 100, 200)
            self.assertEqual((captured["start"], captured["end"]), (100, 200))
            self.assertEqual(result.data, b"seg")
    async def test_delete_with_and_without_response(self):
        def handler(type_, cmd, body):
            if (type_, cmd) == (P.TYPE_FILE, P.FILE_DELETE_ONE):
                self.assertEqual(len(body), 28)  # 28B 原始条目
                return [bytes([P.TYPE_FILE, P.FILE_DELETE_ONE_RESP, 0])]
            if (type_, cmd) == (P.TYPE_FILE, P.FILE_DELETE_ALL):
                return []  # 旧固件不回应答
        with tempfile.TemporaryDirectory() as tmp:
            rec = make_recorder(handler, tmp)
            rec._loop = asyncio.get_running_loop()
            entry = P.FileEntry(duration=1, size=1, name="a.",
                                raw=b"\x00" * 28)
            self.assertEqual(await rec.delete_file(entry), 0)
            self.assertIsNone(await rec.delete_all())  # 超时按已发送处理
if __name__ == "__main__":
    unittest.main(verbosity=2)

class TestRecordControl(unittest.IsolatedAsyncioTestCase):
    """录音控制（TYPE=3）命令码回归。

    2026-11-25 修正：动作类请求码是 2/4/6/8（设备若回包用同一 CMD）；
    旧版误用 1/3/5/7 请求，设备完全不理，界面一度被误判为"固件不支持"。
    """

    def test_action_command_codes(self):
        self.assertEqual(P.KEY_REC_START, 2)
        self.assertEqual(P.KEY_REC_SAVE, 4)
        self.assertEqual(P.KEY_REC_PAUSE, 6)
        self.assertEqual(P.KEY_REC_RESUME, 8)
        # 动作的请求 CMD 与应答 CMD 相同
        self.assertEqual(P.KEY_REC_START_RESP, P.KEY_REC_START)
        self.assertEqual(P.KEY_REC_SAVE_RESP, P.KEY_REC_SAVE)
        self.assertEqual(P.KEY_REC_PAUSE_RESP, P.KEY_REC_PAUSE)
        self.assertEqual(P.KEY_REC_RESUME_RESP, P.KEY_REC_RESUME)
        # 查询类请求/应答仍是两套编号
        self.assertEqual((P.KEY_GET_STATE, P.KEY_STATE_RESP), (19, 20))
        self.assertEqual((P.KEY_GET_TIME, P.KEY_TIME_RESP), (21, 22))
        self.assertEqual((P.KEY_GET_FILENAME, P.KEY_FILENAME_RESP), (23, 24))
        self.assertEqual((P.KEY_GET_GAIN, P.KEY_GAIN_RESP), (25, 26))
        self.assertEqual((P.KEY_SET_GAIN, P.KEY_SET_GAIN_RESP), (27, 28))

    async def test_start_sends_cmd_2_and_parses_ack(self):
        seen = []

        def handler(type_, cmd, body):
            seen.append((type_, cmd))
            if (type_, cmd) == (P.TYPE_KEY, P.KEY_REC_START):
                return [bytes([P.TYPE_KEY, P.KEY_REC_START, P.RESULT_OK])]
            return []

        with tempfile.TemporaryDirectory() as tmp:
            rec = make_recorder(handler, tmp)
            rec._loop = asyncio.get_running_loop()
            acked, result = await rec.record_start()
        self.assertIn((P.TYPE_KEY, P.KEY_REC_START), seen)
        self.assertTrue(acked)
        self.assertEqual(result, P.RESULT_OK)

    async def test_action_without_ack_is_treated_as_sent(self):
        """V1.0.0 动作命令常不回包：不能抛超时，返回 (False, None)。"""
        def handler(type_, cmd, body):
            return []

        with tempfile.TemporaryDirectory() as tmp:
            rec = make_recorder(handler, tmp)
            rec._loop = asyncio.get_running_loop()
            acked, result = await rec._rec_action(
                P.KEY_REC_PAUSE, P.KEY_REC_PAUSE_RESP, wait=0.05)
        self.assertFalse(acked)
        self.assertIsNone(result)

    async def test_snapshot_skips_filename_when_idle(self):
        seen = []

        def handler(type_, cmd, body):
            seen.append(cmd)
            if (type_, cmd) == (P.TYPE_KEY, P.KEY_GET_STATE):
                return [bytes([P.TYPE_KEY, P.KEY_STATE_RESP, 2])]  # 未录音
            if (type_, cmd) == (P.TYPE_KEY, P.KEY_GET_TIME):
                return [bytes([P.TYPE_KEY, P.KEY_TIME_RESP, 0, 0, 0, 0, 0, 0])]
            return []

        with tempfile.TemporaryDirectory() as tmp:
            rec = make_recorder(handler, tmp)
            rec._loop = asyncio.get_running_loop()
            snap = await rec.record_snapshot()
        self.assertEqual(snap["state"], 2)
        self.assertEqual(snap["duration"], 0)
        self.assertNotIn(P.KEY_GET_FILENAME, seen)

    async def test_snapshot_queries_filename_when_recording(self):
        seen = []

        def handler(type_, cmd, body):
            seen.append(cmd)
            if (type_, cmd) == (P.TYPE_KEY, P.KEY_GET_STATE):
                return [bytes([P.TYPE_KEY, P.KEY_STATE_RESP, 1])]  # 录音中
            if (type_, cmd) == (P.TYPE_KEY, P.KEY_GET_TIME):
                return [bytes([P.TYPE_KEY, P.KEY_TIME_RESP, 3, 0, 0, 0, 0, 0])]
            if (type_, cmd) == (P.TYPE_KEY, P.KEY_GET_FILENAME):
                return [bytes([P.TYPE_KEY, P.KEY_FILENAME_RESP]) +
                        "note20261125-235039.opus".encode()]
            return []

        with tempfile.TemporaryDirectory() as tmp:
            rec = make_recorder(handler, tmp)
            rec._loop = asyncio.get_running_loop()
            snap = await rec.record_snapshot()
        self.assertEqual(snap["state"], 1)
        self.assertEqual(snap["duration"], 3)
        self.assertEqual(snap["name"], "note20261125-235039.opus")
        self.assertIn(P.KEY_GET_FILENAME, seen)