#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Recorder-focused string evidence: transport, upload, storage, webview assets."""
import re, os, sys, json, zipfile
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass
BASE = r"D:\project\dsh\research\rea\evidence"
APK = r"D:\Downloads\Ghost Downloader\Programs\wxkb_1422_32.apk"
strings = [l for l in open(os.path.join(BASE, "dex-all-strings.txt"), encoding="utf-8", errors="replace").read().split("\n") if l]
out = open(os.path.join(BASE, "dex-recorder-evidence.txt"), "w", encoding="utf-8", errors="replace")
def w(s=""):
    out.write(s + "\n")

def grp(title, pat, maxlen=260):
    rx = re.compile(pat)
    w("\n" + "=" * 92); w("## " + title + "   [" + pat + "]")
    n = 0; seen = set()
    for s in strings:
        if s in seen: continue
        if rx.search(s) and len(s) <= maxlen:
            seen.add(s); w("  " + repr(s)); n += 1
    w("[count] %d" % n)

grp("webview / assets voice-recorder", r"(appassets\.androidplatform\.net|voice-recorder|voice_recorder|jsbridge|appservice)")
grp("transport: grpc / websocket / okhttp", r"(grpc|Grpc|GRPC|WebSocket|websocket|okhttp|OkHttp|Socket|socket|Channel|channel)")
grp("audio format / capture", r"(AudioRecord|MediaRecorder|MediaCodec|pcm|PCM|sampleRate|sample_rate|16000|44100|48000|frameSize|frame_size|chunk)")
grp("upload / transfer / handoff", r"(upload|Upload|handoff|Handoff|transmit|Transmit|voice_transmission)")
grp("recorder storage / db", r"(voiceRecorderFileDirPath|recorder.*(db|path|dir)|Room|room|sqlite|MMKV|mmkv)")
grp("vr_ UI ids (recorder feature surface)", r"^(vr_|.*vr_live|.*vr_detail|.*vr_sheet|voice_recorder)", maxlen=200)
grp("deeplink wetype://", r"wetype://")
grp("asr/voice host hints", r"(wxqcloud|wetype\.|/asr|asr_|voice_?api|trpc\.)", maxlen=200)

w("\n" + "=" * 92)
w("## APK entries containing 'voice' (assets/lib) ")
z = zipfile.ZipFile(APK)
for i in z.infolist():
    if "voice" in i.filename.lower():
        w("  %10d  %s" % (i.file_size, i.filename))
out.close()
print("wrote dex-recorder-evidence.txt")
