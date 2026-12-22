#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Report sections from dumped DEX strings/classes."""
import re, collections, sys, os
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

BASE = r"D:\project\dsh\research\rea\evidence"
strings = [l for l in open(os.path.join(BASE, "dex-all-strings.txt"), encoding="utf-8", errors="replace").read().split("\n") if l]
classes = [l for l in open(os.path.join(BASE, "dex-all-classes.txt"), encoding="utf-8").read().split("\n") if l]
print("strings=%d classes=%d" % (len(strings), len(classes)))

out = open(os.path.join(BASE, "dex-sections.txt"), "w", encoding="utf-8", errors="replace")
def w(*a):
    s = " ".join(str(x) for x in a)
    out.write(s + "\n")
    print(s)

w("=" * 90)
w("SECTION 1: URL-like strings")
url_re = re.compile(r"(https?|wss?|ftp)://[^\s\"'<>]{4,400}")
urls = set(); hosts = collections.Counter()
for s in strings:
    for m in url_re.finditer(s):
        u = m.group(0); urls.add(u)
        hm = re.match(r"[a-z]+://([^/:]+)", u)
        if hm: hosts[hm.group(1)] += 1
for u in sorted(urls): w("  ", u)
w("-- hosts --")
for h, c in hosts.most_common(400): w("  %4d  %s" % (c, h))

w("\n" + "=" * 90)
w("SECTION 2: bare domain-like strings")
dom_re = re.compile(r"^[a-z0-9][a-z0-9\-]{0,62}(\.[a-z0-9\-]{1,62}){1,4}$")
tld_re = re.compile(r"\.(com|cn|net|org|io|tv|cc|top|xyz|info|qq|me|co)$")
ds = set()
for s in strings:
    if len(s) > 90: continue
    if dom_re.match(s) and tld_re.search(s) and " " not in s:
        ds.add(s)
for d in sorted(ds): w("  ", d)

w("\n" + "=" * 90)
w("SECTION 3: classes matching voice/record/asr/speech/audio")
kw = re.compile(r"(voicerecorder|VoiceRecord|/asr|speech|recogni|transcri|Microphone|Recorder|Opus|Silk|WebSocket|/wss|AudioRecord|MediaCodec)", re.I)
hits = [c for c in classes if kw.search(c)]
for c in hits: w("  ", c)
w("[count]", len(hits))

w("\n" + "=" * 90)
w("SECTION 4: keyword-mined strings (protocol/audio/asr)")
kw2 = re.compile(r"(websocket|wss\b|chunk|segment|stream|opus|silk|amr|aac|pcm|sample|\b16000\b|\b44100\b|vad|asr|transcri|recogni|speech|partial|interim|punctuat|recorder)", re.I)
seen = []
sset = set()
for s in strings:
    if kw2.search(s) and len(s) < 260 and s not in sset:
        sset.add(s); seen.append(s)
for s in sorted(seen): w("  ", repr(s))
w("[count]", len(seen))
out.close()
print("[wrote] evidence/dex-sections.txt")
