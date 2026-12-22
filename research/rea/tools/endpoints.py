#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Find API endpoints / TRPC service names / voice-transport evidence from DEX strings."""
import re, os, sys
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass
BASE = r"D:\project\dsh\research\rea\evidence"
strings = [l for l in open(os.path.join(BASE, "dex-all-strings.txt"), encoding="utf-8", errors="replace").read().split("\n") if l]
classes = [l for l in open(os.path.join(BASE, "dex-all-classes.txt"), encoding="utf-8", errors="replace").read().split("\n") if l]
out = open(os.path.join(BASE, "dex-endpoints.txt"), "w", encoding="utf-8", errors="replace")
def w(s=""):
    out.write(s + "\n")

def group(title, pat, src=strings, maxlen=300, flags=0):
    rx = re.compile(pat, flags)
    w("\n" + "=" * 95)
    w("GROUP: %s   pattern=%s" % (title, pat))
    n = 0
    seen = set()
    for s in src:
        if s in seen: continue
        if rx.search(s) and len(s) <= maxlen:
            seen.add(s); w("  " + repr(s)); n += 1
    w("[count] %d" % n)

group("TRPC service names", r"trpc\.[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+", maxlen=200)
group("CGI / api paths", r"(/cgi-bin/|/cgi/|/api/|/mm/|/ime/|/voice/|/asr/)")
group("wetype/wxqcloud endpoints", r"(wetype|wxqcloud|wxkeyboard|wxim|hld)", maxlen=200)
group("websocket scheme/class", r"(websocket|WebSocket|wss://|ws://|OkHttp|RealWebSocket|/stream)", maxlen=200)
group("audio capture api", r"(AudioRecord|MediaRecorder|MediaCodec|AudioFormat|OPUS|OpusEncoder|samplingRate|SAMPLERATE)", maxlen=200)
group("upload / part / resumable", r"(upload|Upload|multipart|partNumber|resume|offset|Range)", maxlen=200)
group("model/resource download", r"(offlineVoice|rescenter|res_?center|resourceCenter|OfflineVoice)", maxlen=220)

# classes with meaningful names (non-obfuscated single-letter)
w("\n" + "=" * 95)
w("CLASSES: voice / recorder / offline / asr (non-trivial names)")
rx = re.compile(r"(voice|Voice|recorder|Recorder|asr|Asr|ASR|offline|Offline|transcri|Transcri)")
for c in classes:
    if rx.search(c) and not re.search(r"/([A-Za-z]|\$[A-Za-z])[0-9]*;$", c):
        w("  " + c)
out.close()
print("wrote dex-endpoints.txt")
