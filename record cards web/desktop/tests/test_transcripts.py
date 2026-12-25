"""统一转写落盘/锁与 Markdown 生成器的回归测试。"""
import json
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from recorder import llm
from recorder.transcripts import (save_transcript_edit, transcript_lock,
                                  write_transcript, write_transcript_failure)


class TestTranscriptStore(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.out = Path(self._tmp.name)
        self.audio = self.out / "note.wav"
        self.audio.write_bytes(b"RIFF....WAVE")

    def tearDown(self):
        self._tmp.cleanup()

    def _json(self, suffix):
        return json.loads(self.audio.with_suffix(suffix).read_text(encoding="utf-8"))

    def test_write_creates_consistent_txt_transcript_and_pipeline_meta(self):
        saved = write_transcript(
            self.audio, self.out, "第一行\n第二行\n",
            segments=[{"text": "第一行"}, {"text": "第二行"}],
            model="sensevoice", spk=True, spk_mode="campplus",
            language="zh", meta={"origin": "manual", "volume_gain": "auto"},
        )
        self.assertEqual(saved["txt"], "note.txt")
        self.assertEqual(self.audio.with_suffix(".txt").read_text(encoding="utf-8"),
                         "第一行\n第二行\n")
        transcript = self._json(".transcript.json")
        meta = self._json(".meta.json")
        self.assertEqual(transcript["text"], "第一行\n第二行\n")
        self.assertEqual(transcript["model"], "sensevoice")
        self.assertTrue(transcript["spk"])
        self.assertEqual(transcript["segments"], [{"text": "第一行"}, {"text": "第二行"}])
        self.assertEqual(meta["status"], "ok")
        self.assertEqual(meta["origin"], "manual")
        self.assertEqual(meta["text"], transcript["text"])
        self.assertEqual(meta["source"], "note.wav")
        self.assertEqual(meta["txt"], "note.txt")
        self.assertFalse(list(self.out.glob("*.tmp")))

    def test_manual_rewrite_replaces_stale_usb_fields_in_meta(self):
        write_transcript(
            self.audio, self.out, "USB 旧结果", model="local-asr:server",
            meta={"origin": "usb", "sha256": "a" * 64, "attempts": 3},
        )
        write_transcript(
            self.audio, self.out, "手动新结果", model="paraformer",
            meta={"origin": "manual"},
        )
        meta = self._json(".meta.json")
        transcript = self._json(".transcript.json")
        self.assertEqual(meta["origin"], "manual")
        self.assertEqual(meta["model"], "paraformer")
        self.assertNotIn("sha256", meta)
        self.assertNotIn("attempts", meta)
        self.assertEqual(transcript["text"], "手动新结果")
        self.assertEqual(meta["text"], "手动新结果")
        self.assertEqual(self.audio.with_suffix(".txt").read_text(encoding="utf-8"),
                         "手动新结果\n")

    def test_save_edit_syncs_txt_and_both_metadata_files(self):
        write_transcript(
            self.audio, self.out, "原文", model="sensevoice", language="zh",
            meta={"origin": "usb", "sha256": "b" * 64},
        )
        result = save_transcript_edit(
            self.audio, self.out, "人工修订", segments=[{"text": "人工修订"}])
        self.assertEqual(result["length"], 4)
        transcript = self._json(".transcript.json")
        meta = self._json(".meta.json")
        self.assertEqual(self.audio.with_suffix(".txt").read_text(encoding="utf-8"),
                         "人工修订\n")
        self.assertEqual(transcript["text"], "人工修订")
        self.assertEqual(transcript["segments"], [{"text": "人工修订"}])
        self.assertEqual(transcript["model"], "sensevoice")
        self.assertEqual(meta["text"], "人工修订")
        self.assertEqual(meta["text_length"], 4)
        self.assertEqual(meta["sha256"], "b" * 64)
        self.assertIn("edited_at", meta)
        self.assertEqual(meta["text"], transcript["text"])

    def test_failure_meta_does_not_overwrite_existing_transcript(self):
        write_transcript(self.audio, self.out, "已有正文", model="sensevoice",
                         meta={"origin": "manual"})
        write_transcript_failure(
            self.audio, self.out,
            {"status": "empty_result", "error": "no_speech", "no_speech": True},
        )
        meta = self._json(".meta.json")
        transcript = self._json(".transcript.json")
        self.assertEqual(meta["status"], "empty_result")
        self.assertTrue(meta["no_speech"])
        self.assertEqual(meta["origin"], "manual")
        self.assertEqual(transcript["text"], "已有正文")
        self.assertEqual(self.audio.with_suffix(".txt").read_text(encoding="utf-8"),
                         "已有正文\n")

    def test_same_file_lock_serializes_across_threads(self):
        first_started = threading.Event()
        release_first = threading.Event()
        second_waiting = threading.Event()
        order = []

        def first():
            with transcript_lock(self.audio):
                order.append("first-start")
                first_started.set()
                release_first.wait(3)
                order.append("first-end")

        def second():
            order.append("second-wait")
            second_waiting.set()
            with transcript_lock(self.audio):
                order.append("second-start")

        t1 = threading.Thread(target=first)
        t2 = threading.Thread(target=second)
        t1.start()
        self.assertTrue(first_started.wait(2))
        t2.start()
        self.assertTrue(second_waiting.wait(2))
        time.sleep(0.1)
        self.assertEqual(order, ["first-start", "second-wait"])
        release_first.set()
        t1.join(3)
        t2.join(3)
        self.assertFalse(t1.is_alive() or t2.is_alive())
        self.assertLess(order.index("first-end"), order.index("second-start"))


class TestMarkdownBuilder(unittest.TestCase):
    def setUp(self):
        self.audio = Path("meeting.wav")
        self.transcript = {
            "text": "这是转写全文。", "model": "sensevoice", "language": "zh",
            "spk": True, "spk_mode": "campplus",
            "segments": [{"timestamp": [0, 2.5], "speaker": "张三",
                          "text": "这是转写全文。"}],
        }
        self.summary = {
            "title": "项目周会", "summary": "讨论交付计划。",
            "key_points": ["交付日期不变", {"point": "需要补测试"}],
            "decisions": ["周五发布"], "todos": [
                {"task": "补测试", "owner": "Alice", "due": "周四", "status": "进行中"}],
            "risks": ["时间紧"], "questions": ["谁验收"], "next": ["完成回归"],
            "tags": ["周会", "发布"],
        }

    def test_full_markdown_contains_summary_and_transcript(self):
        md = llm.build_markdown(self.audio, self.transcript, self.summary,
                                include_transcript=True)
        for expected in ("# 项目周会", "### 🔑 关键观点", "需要补测试",
                         "### ✅ 会议决定", "### 📋 待办事项",
                         "| 1 | 补测试 | Alice | 周四 | 进行中 |",
                         "### ⚠️ 风险注意", "时间紧", "### ❓ 遗留问题", "谁验收",
                         "### ➡️ 下一步", "完成回归", "### 🏷 标签", "#周会 #发布",
                         "## 📝 转写全文", "这是转写全文。"):
            self.assertIn(expected, md)
        self.assertIn("`[00:00-00:02]` **张三**：这是转写全文。", md)

    def test_summary_markdown_omits_transcript(self):
        md = llm.build_markdown(self.audio, self.transcript, self.summary,
                                include_transcript=False)
        self.assertIn("# 项目周会", md)
        self.assertIn("### ⚠️ 风险注意", md)
        self.assertNotIn("## 📝 转写全文", md)
        self.assertNotIn("这是转写全文。", md)

    def test_export_markdown_writes_exact_built_content(self):
        with tempfile.TemporaryDirectory() as tmp:
            audio = Path(tmp) / "meeting.wav"
            audio.write_bytes(b"RIFF....WAVE")
            expected = llm.build_markdown(audio, self.transcript, self.summary,
                                          include_transcript=True)
            path = llm.export_markdown(audio, self.transcript, self.summary)
            self.assertEqual(path, audio.with_suffix(".md"))
            self.assertEqual(path.read_text(encoding="utf-8"), expected)


if __name__ == "__main__":
    unittest.main(verbosity=2)
