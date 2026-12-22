"""BLE 传输层纯逻辑回归测试（不访问真实设备）。"""
import json
import sys
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from recorder.ble import BleTransport  # noqa: E402


class _DeprecatedBool:
    """模拟 bleak 0.22 的 _DeprecatedIsConnectedReturn：真值在 _value 里。"""

    def __init__(self, value):
        self._value = value

    def __bool__(self):
        return bool(self._value)


class TestIsConnected(unittest.TestCase):
    def test_no_client_is_false(self):
        t = BleTransport()
        self.assertIs(t.is_connected, False)

    def test_bleak_wrapper_is_coerced_to_native_bool(self):
        """bleak 0.22 的包装对象必须被转成原生 bool，否则 JSON 会变成 {"_value": true}。"""
        t = BleTransport()
        t._client = mock.Mock()
        t._client.is_connected = _DeprecatedBool(True)
        value = t.is_connected
        self.assertIs(value, True)
        self.assertEqual(json.dumps({"connected": value}), '{"connected": true}')

    def test_bleak_wrapper_false_is_coerced(self):
        t = BleTransport()
        t._client = mock.Mock()
        t._client.is_connected = _DeprecatedBool(False)
        self.assertIs(t.is_connected, False)
        self.assertEqual(json.dumps({"connected": t.is_connected}),
                         '{"connected": false}')

    def test_exception_in_property_returns_false(self):
        t = BleTransport()
        t._client = mock.Mock()

        class _Broken:
            @property
            def is_connected(self):
                raise RuntimeError("boom")

        t._client = _Broken()
        self.assertIs(t.is_connected, False)


if __name__ == "__main__":
    unittest.main(verbosity=2)
