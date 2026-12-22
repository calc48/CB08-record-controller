#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Identify bundled model files: index.json, TFLite flatbuffer strings, model headers."""
import zipfile, re, struct, json

APK = r"D:\Downloads\Ghost Downloader\Programs\wxkb_1422_32.apk"
z = zipfile.ZipFile(APK)

print("================ assets/config/beta/index.json ================")
try:
    b = z.read("assets/config/beta/index.json")
    txt = b.decode("utf-8", "replace")
    print(txt[:8000])
except Exception as e:
    print("ERR", e)

print("\n================ other index.json / *.json small in assets/config ================")
for n in z.namelist():
    if n.startswith("assets/config/") and n.endswith(".json") and n != "assets/config/beta/index.json":
        print("---", n, z.getinfo(n).file_size)

def fb_strings(data, limit=400):
    """Extract printable runs (>=4 bytes, ASCII or UTF-8-ish) from a flatbuffer blob - non-definitive but useful."""
    out = []
    for m in re.finditer(rb"[ -~]{4,}", data):
        out.append(m.group(0).decode("latin-1"))
        if len(out) >= limit:
            break
    return out

print("\n================ TFL3 wltm.bin: printable strings ================")
b = z.read("assets/config/beta/wltm.bin")
print("size", len(b), "magic@0", b[:8].hex())
strs = fb_strings(b, 500)
print("string count", len(strs))
seen = []
for s in strs:
    if s not in seen:
        seen.append(s)
print("unique:", len(seen))
for s in seen[:200]:
    print("  ", s)

print("\n================ r/s/model_251222_epoch_2_1317396_0_pt.bin ================")
b2 = z.read("r/s/model_251222_epoch_2_1317396_0_pt.bin")
print("size", len(b2))
print("first 64 bytes hex:", b2[:64].hex())
print("strings:")
for s in fb_strings(b2, 80)[:60]:
    print("  ", s)
# interpret header as int32 little endian
ints = struct.unpack("<16i", b2[:64])
print("int32[0:16]:", ints)
floats = struct.unpack("<16f", b2[24:24+64])
print("float32@24:", ["%.4f" % f for f in floats])

print("\n================ r/s/cms_40dim_chi.bin ================")
b3 = z.read("r/s/cms_40dim_chi.bin")
print("size", len(b3), "hex:", b3.hex())
n = struct.unpack("<I", b3[:4])[0]
print("count int32 =", n, "remaining bytes =", len(b3) - 4)
if (len(b3) - 4) % 4 == 0:
    print("floats:", ["%.4f" % f for f in struct.unpack("<%df" % ((len(b3)-4)//4), b3[4:])])

print("\n================ which assets have TFL3 at offset 4 (full scan, larger threshold) ================")
for n in z.namelist():
    i = z.getinfo(n)
    if i.file_size < 1000:
        continue
    with z.open(n) as f:
        head = f.read(8)
    if head[4:8] == b"TFL3":
        print("TFL3", i.file_size, n)
