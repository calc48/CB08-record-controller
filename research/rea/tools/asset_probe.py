#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Inspect APK asset binaries: headers, r/ tree, TFLite/flatbuffer detection."""
import zipfile, os, struct, collections, hashlib

APK = r"D:\Downloads\Ghost Downloader\Programs\wxkb_1422_32.apk"
z = zipfile.ZipFile(APK)
infos = {i.filename: i for i in z.infolist()}

print("=== r/ tree: dirs ===")
dirs = collections.Counter()
for n in infos:
    if n.startswith("r/"):
        d = "/".join(n.split("/")[:3])
        dirs[d] += 1
for d, c in sorted(dirs.items(), key=lambda x: -x[1])[:40]:
    print("%6d  %s" % (c, d))

print("\n=== r/ files >= 20KB ===")
for n, i in sorted(infos.items(), key=lambda x: -x[1].file_size):
    if n.startswith("r/") and i.file_size >= 20000:
        print("%10d  %s" % (i.file_size, n))

print("\n=== r/ all file names (first 120) ===")
for n in sorted(k for k in infos if k.startswith("r/"))[:120]:
    print("  ", n)

def head(n, k=64):
    with z.open(n) as f:
        return f.read(k)

print("\n=== header probes ===")
cands = ["assets/config/beta/stt.bin", "assets/config/beta/tts.bin", "assets/config/beta/lmcn.bin",
         "assets/config/beta/ap.bin", "assets/config/beta/md.bin", "assets/config/beta/sd.bin",
         "r/s/model_251222_epoch_2_1317396_0_pt.bin", "r/s/cms_40dim_chi.bin",
         "assets/config/beta/akv.bin", "assets/config/beta/ae.bin"]
for n in cands:
    if n in infos:
        b = head(n)
        print("%-52s size=%9d head=%s ascii=%r" % (
            n, infos[n].file_size, b[:24].hex(), bytes(c for c in b[:48] if 32 <= c < 127)))

print("\n=== TFLite (TFL3) / flatbuffer scan across ALL entries ===")
hits = []
for n, i in infos.items():
    if i.file_size < 256 or i.file_size > 200 * 1024 * 1024:
        continue
    try:
        b = head(n, 64)
    except Exception:
        continue
    if len(b) >= 8 and b[4:8] == b"TFL3":
        hits.append((n, i.file_size, "TFL3"))
    elif b[4:8] == b"TFL1" or b[4:8] == b"TFL2":
        hits.append((n, i.file_size, b[4:8].decode()))
    elif b[:4] == b"\x4f\x4e\x4e\x58" or b[:4] == b"ONNX":
        hits.append((n, i.file_size, "ONNX"))
    elif b[:4] == b"GGUF":
        hits.append((n, i.file_size, "GGUF"))
    elif b[:8] == b"\x89HDF\r\n\x1a\n":
        hits.append((n, i.file_size, "HDF5/h5"))
    elif b[:2] == b"\x80\x02" or b[:2] == b"PK":
        pass
    elif b[:6] == b"ncnn\0" or b[:4] == b"\x00\x00\x00\x00" and False:
        pass
for n, s, k in hits:
    print("%10d  %-6s %s" % (s, k, n))
if not hits:
    print("(no TFL3/ONNX/GGUF/HDF5 magic found in entry headers)")

print("\n=== assets/config/beta full list with sizes ===")
tot = 0
for n, i in sorted(infos.items()):
    if n.startswith("assets/config/"):
        print("%10d  %s" % (i.file_size, n))
        tot += i.file_size
print("assets/config total: %d bytes (%.1f MB)" % (tot, tot / 1048576.0))

print("\n=== any file whose name hints speech/asr/voice/model ===")
import re
pat = re.compile(r"(asr|speech|voice|recog|stt|whisper|vad|wav|pcm|opus|silk|model|infer|nn)", re.I)
for n, i in sorted(infos.items()):
    if pat.search(n):
        print("%10d  %s" % (i.file_size, n))
