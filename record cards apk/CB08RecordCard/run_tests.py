#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""协议层回归测试：用《录音笔 BLE 通讯协议》7.3 节的真机帧校验
CRC-16/XMODEM、帧构造、分片重组、端序与文件列表解析。

不需要 Android 环境，纯 JVM 运行。
"""
import subprocess
import sys
from pathlib import Path

JDK = Path("C:/Program Files/Microsoft/jdk-25.0.2.10-hotspot/bin")
PROJ = Path(__file__).resolve().parent
SRC = PROJ / "java/com/cb08/recordcard"
TEST = PROJ / "test"
OUT = PROJ / ".work/test-out"

PURE = ["Protocol.java", "FrameParser.java", "FileEntry.java"]


def dec(raw):
    """按 UTF-8 → GBK 顺序解码（Java 在中文 Windows 控制台会输出 GBK）。"""
    if raw is None:
        return ""
    for enc in ("utf-8", "gbk"):
        try:
            return raw.decode(enc)
        except (UnicodeDecodeError, LookupError):
            pass
    return raw.decode("utf-8", "replace")


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    sources = [str(SRC / f) for f in PURE] + [str(TEST / "ProtoRegressionTest.java")]
    r = subprocess.run(
        [str(JDK / "javac.exe"), "-encoding", "UTF-8", "-nowarn", "-d", str(OUT)] + sources,
        capture_output=True)
    if r.returncode != 0:
        print(dec(r.stdout), dec(r.stderr))
        raise SystemExit("编译失败")
    r = subprocess.run(
        [str(JDK / "java.exe"), "-cp", str(OUT), "ProtoRegressionTest"],
        capture_output=True)
    print(dec(r.stdout), end="")
    if r.stderr:
        print(dec(r.stderr), file=sys.stderr)
    raise SystemExit(r.returncode)


if __name__ == "__main__":
    main()
