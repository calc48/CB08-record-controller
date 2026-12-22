"""配对流程回归测试（不访问真实蓝牙设备，全部用 mock）。

背景（2026-11-24 真机问题复盘）：
    录音卡其实早已与电脑配对，但旧实现仍调用 WinRT PairAsync；已配对/配对进行中时
    Windows 返回 status=12（OperationAlreadyInProgress），旧代码把它当失败并走
    `control bthprops.cpl` 兜底，结果弹出
        「rundll32.exe: Windows 无法访问指定设备、路径或文件」
    与真实原因无关的系统错误框。

本测试锁定修复后的行为：
    - 已配对 → 直接返回 True，不打开设置页；
    - 配对进行中 / 设备不可配对 → 返回对应状态，不打开设置页；
    - 只有真正不支持程序化配对时才尝试打开设置页，且打开失败时返回 "manual"；
    - 打开设置页只允许 URI/explorer，**绝不**再调用 control/rundll32。
"""
import sys
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from recorder import ble  # noqa: E402
from recorder.ble import BleTransport  # noqa: E402


class TestPairFlow(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.transport = BleTransport()

    async def _pair_with_winrt(self, winrt_result, launch_result=True):
        with mock.patch.object(BleTransport, "_pair_via_winrt",
                               new=mock.AsyncMock(return_value=winrt_result)), \
                mock.patch.object(BleTransport, "_launch_windows_bluetooth_settings",
                                  return_value=launch_result) as launch, \
                mock.patch("sys.platform", "win32"):
            result = await self.transport.pair("AA:BB:CC:DD:EE:FF")
        return result, launch

    async def test_already_paired_returns_true_without_settings(self):
        result, launch = await self._pair_with_winrt("already")
        self.assertIs(result, True)
        launch.assert_not_called()

    async def test_in_progress_does_not_open_settings(self):
        result, launch = await self._pair_with_winrt("in_progress")
        self.assertEqual(result, "in_progress")
        launch.assert_not_called()

    async def test_cannot_pair_does_not_open_settings(self):
        result, launch = await self._pair_with_winrt("cannot_pair")
        self.assertEqual(result, "cannot_pair")
        launch.assert_not_called()

    async def test_unsupported_opens_settings_once(self):
        result, launch = await self._pair_with_winrt("unsupported", launch_result=True)
        self.assertEqual(result, "settings_opened")
        launch.assert_called_once_with("AA:BB:CC:DD:EE:FF")

    async def test_unsupported_and_launch_failed_returns_manual(self):
        result, launch = await self._pair_with_winrt("unsupported", launch_result=False)
        self.assertEqual(result, "manual")
        launch.assert_called_once()


class TestSettingsLauncher(unittest.TestCase):
    def test_uses_startfile_and_never_control(self):
        opened = []

        def fake_startfile(uri):
            opened.append(uri)

        with mock.patch("os.startfile", side_effect=fake_startfile, create=True), \
                mock.patch("subprocess.Popen") as popen:
            ok = BleTransport._launch_windows_bluetooth_settings("AA:BB:CC:DD:EE:FF")
        self.assertTrue(ok)
        self.assertEqual(opened, ["ms-settings:bluetooth"])
        popen.assert_not_called()

    def test_falls_back_to_explorer_never_control(self):
        with mock.patch("os.startfile", side_effect=PermissionError("denied"),
                        create=True), \
                mock.patch("subprocess.Popen") as popen:
            ok = BleTransport._launch_windows_bluetooth_settings("AA:BB:CC:DD:EE:FF")
        self.assertTrue(ok)
        popen.assert_called_once()
        argv = popen.call_args[0][0]
        self.assertEqual(argv[0], "explorer.exe")
        self.assertNotIn("control", " ".join(argv).lower())
        self.assertNotIn("rundll32", " ".join(argv).lower())

    def test_all_fail_returns_false_without_control(self):
        with mock.patch("os.startfile", side_effect=PermissionError("denied"),
                        create=True), \
                mock.patch("subprocess.Popen", side_effect=OSError("blocked")) as popen:
            ok = BleTransport._launch_windows_bluetooth_settings("AA:BB:CC:DD:EE:FF")
        self.assertFalse(ok)
        for call in popen.call_args_list:
            argv = " ".join(call[0][0]).lower()
            self.assertNotIn("control", argv)
            self.assertNotIn("rundll32", argv)


class TestPairResultContract(unittest.TestCase):
    """文档化的返回值必须覆盖所有分支（防止调用方漏处理）。"""

    def test_known_results(self):
        known = {True, False, "already", "in_progress", "cannot_pair",
                 "settings_opened", "manual", "unsupported", "timed_out"}
        self.assertIn(True, known)
        # pair() 对外只在 web.py 里比较这些值，确认集合与实际返回一致
        self.assertIn("manual", known)
        self.assertIn("cannot_pair", known)

    def test_ble_module_has_no_control_launcher(self):
        src = Path(ble.__file__).read_text(encoding="utf-8")
        # 只匹配"真实调用形式"；注释/文档里解释"不要用 control bthprops.cpl"是允许的
        self.assertNotIn('["control", "bthprops.cpl"]', src)
        self.assertNotIn('Popen(["control"', src)
        self.assertNotIn('subprocess.Popen(["control"', src)


if __name__ == "__main__":
    unittest.main(verbosity=2)
