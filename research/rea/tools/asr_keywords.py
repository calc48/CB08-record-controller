#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Targeted Chinese/English keyword search over full DEX string pool for offline ASR / transcription evidence."""
import re, sys, os
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

BASE = r"D:\project\dsh\research\rea\evidence"
strings = [l for l in open(os.path.join(BASE, "dex-all-strings.txt"), encoding="utf-8", errors="replace").read().split("\n") if l]
print("pool=%d" % len(strings))
out = open(os.path.join(BASE, "dex-asr-keywords.txt"), "w", encoding="utf-8", errors="replace")
buf = []
def w(s=""):
    out.write(s + "\n")
    buf.append(s)

groups = [
    ("离线/端侧/本地", r"(离线|端侧|本地|offline|ondevice|on\-device|localModel|local_model)"),
    ("录音笔/纪要/转写", r"(录音笔|纪要|转写|转文字|transcri|voiceRecorder|RecordingPen|meetingMinutes)"),
    ("ASR 识别", r"(ASR|asr|识别|recognize|recognition|语音转|speechToText|speech_to_text)"),
    ("RTF/模拟", r"(RTF|rtf|模拟)"),
    ("上传/流式/分段", r"(上传|流式|分片|断点|upload|streaming|chunkOffset|resume)"),
    ("Opus/编码/采样率", r"(opus|Opus|OPUS|采样率|sampleRate|16000|silk|Silk)"),
    ("模型下载", r"(模型|model.*download|download.*model|weight)"),
]
for title, pat in groups:
    rx = re.compile(pat)
    w("\n" + "=" * 95)
    w("GROUP: %s   (%s)" % (title, pat))
    seen = set()
    for s in strings:
        if s in seen:
            continue
        if rx.search(s) and len(s) <= 400:
            seen.add(s)
            w("  " + repr(s))
    w("[count] %d" % len(seen))

# specifically: any string containing both asr/offline and 离/端
w("\n" + "=" * 95)
w("COMBINED: strings mentioning 离线/端侧 + ASR/识别/转写")
rx1 = re.compile(r"(离线|端侧)")
rx2 = re.compile(r"(ASR|识别|转写|语音)")
for s in strings:
    if rx1.search(s) and rx2.search(s) and len(s) <= 500:
        w("  " + repr(s))

w("\n" + "=" * 95)
w("COMBINED: strings mentioning 录音笔 / 纪要")
for s in strings:
    if re.search(r"(录音笔|纪要|会议)", s) and len(s) <= 500:
        w("  " + repr(s))
out.close()
print("wrote", os.path.join(BASE, "dex-asr-keywords.txt"))
