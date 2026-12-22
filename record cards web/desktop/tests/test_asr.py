"""asr 模块测试（不依赖 funasr 实际安装/模型下载）。"""
import sys
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from recorder import asr


class TestAsr(unittest.TestCase):
    def test_language_codes(self):
        self.assertIn("auto", asr.LANGUAGES)
        self.assertIn("zh", asr.LANGUAGES)

    def test_models_registered(self):
        self.assertIn("sensevoice", asr.MODELS)
        self.assertIn("paraformer", asr.MODELS)
        self.assertIn("zh", asr.MODELS["sensevoice"]["languages"])
        self.assertIn("yue", asr.MODELS["sensevoice"]["languages"])
        # Paraformer 不支持粤语，只保留 auto/zh/en
        self.assertEqual(asr.MODELS["paraformer"]["languages"], ("auto", "zh", "en"))

    def test_invalid_model_raises(self):
        with self.assertRaises(ValueError):
            asr.transcribe_file_sync(Path("fake.wav"), model="nope")

    def test_missing_dependency_raises_clear_error(self):
        """funasr-onnx 不可导入时应抛出带 requirements-asr.txt 指引的 AsrNotAvailable。"""
        self.assertFalse(asr.is_loaded())
        # sys.modules 里置 None 会让 `from funasr_onnx import ...` 抛 ImportError，
        # 从而稳定命中“缺依赖”分支，不受本机是否已安装依赖影响。
        with mock.patch.dict(sys.modules, {"funasr_onnx": None}):
            with self.assertRaises(asr.AsrNotAvailable) as ctx:
                asr._get_model("sensevoice", "onnx", None)
        msg = str(ctx.exception)
        self.assertIn("requirements-asr.txt", msg)
        # 不得再出现作者本地路径或已失效的镜像
        self.assertNotIn("编程项目开发", msg)
        self.assertNotIn("mirror.sjtu", msg)

    def test_cache_dir_override_env(self):
        """RECORDER_ASR_CACHE 指向可写目录时应被采用。"""
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "asr-cache"
            with mock.patch.dict("os.environ",
                                 {"RECORDER_ASR_CACHE": str(target)}):
                asr._model_cache_dir = None
                try:
                    self.assertEqual(Path(asr._get_model_cache_dir()).resolve(),
                                     target.resolve())
                finally:
                    asr._model_cache_dir = None

    def test_unwritable_cache_raises_actionable_error(self):
        """缓存目录不可写时应抛 AsrNotAvailable（可操作提示），而不是裸 OSError。

        需要完全隔离真实环境：本机仓库里可能已有 local-asr 模型缓存，
        「复用已有缓存」逻辑会正常命中，那样就不会走到报错分支。
        """
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            bad = Path(tmp) / "bad_file"
            bad.write_text("x", encoding="utf-8")
            with mock.patch.object(asr, "_cache_candidates",
                                   return_value=[str(bad)]), \
                    mock.patch.object(asr, "_get_model_cache_dir",
                                      return_value=str(bad)), \
                    mock.patch("os.makedirs", side_effect=PermissionError(
                        "[WinError 5] 拒绝访问")):
                with self.assertRaises(asr.AsrNotAvailable) as ctx:
                    asr._download_model(asr.MODELS["sensevoice"]["id"])
        msg = str(ctx.exception)
        self.assertIn("RECORDER_ASR_CACHE", msg)
        self.assertIn("模型缓存目录", msg)


if __name__ == "__main__":
    unittest.main(verbosity=2)


class TestAsrCacheFallback(unittest.TestCase):
    """模型缓存目录不可写时的自动回退（收编 WinError 5 场景）。"""

    def setUp(self):
        asr._model_cache_dir = None

    def tearDown(self):
        asr._model_cache_dir = None

    def test_dir_writable_false_for_file(self):
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            f = Path(tmp) / "not_a_dir"
            f.write_text("x", encoding="utf-8")
            self.assertFalse(asr._dir_writable(str(f)))

    def test_dir_writable_true_for_creatable_path(self):
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "a" / "b" / "c"
            self.assertTrue(asr._dir_writable(str(target)))
            self.assertTrue(target.is_dir())

    def test_pick_cache_dir_skips_unwritable_candidate(self):
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            bad = Path(tmp) / "as_file"
            bad.write_text("x", encoding="utf-8")
            good = Path(tmp) / "good"
            self.assertEqual(asr._pick_cache_dir([str(bad), str(good)]),
                             str(good))

    def test_cache_candidates_env_first(self):
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict("os.environ", {"RECORDER_ASR_CACHE": tmp}):
                cands = asr._cache_candidates()
            self.assertEqual(cands[0], str(Path(tmp).resolve()))

    def test_get_cache_dir_skips_unwritable_override(self):
        """环境变量指向不可写路径时，不能直接用它，应回退到可写候选。"""
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            bad = Path(tmp) / "bad_file"
            bad.write_text("x", encoding="utf-8")
            with mock.patch.dict("os.environ", {"RECORDER_ASR_CACHE": str(bad)}), \
                    mock.patch.object(asr, "_cache_candidates",
                                      return_value=[str(bad), tmp]):
                chosen = asr._get_model_cache_dir()
        self.assertEqual(chosen, tmp)
        self.assertTrue(asr._dir_writable(chosen))

    def test_cache_candidates_include_repo_local_models_when_present(self):
        """仓库内 local-asr/models 存在时应作为候选（复用已下载模型）。"""
        here = Path(asr.__file__).resolve()
        repo_models = here.parents[3] / "local-asr" / "models"
        cands = [Path(c) for c in asr._cache_candidates()]
        if repo_models.is_dir():
            self.assertTrue(any(c.resolve() == repo_models.resolve() for c in cands))


if __name__ == "__main__":
    unittest.main(verbosity=2)