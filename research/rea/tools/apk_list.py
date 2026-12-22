#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""List APK contents grouped, flag model/large binary assets. Evidence for offline-ASR question."""
import zipfile, sys, collections, os, json

APK = r"D:\Downloads\Ghost Downloader\Programs\wxkb_1422_32.apk"
out = {}
z = zipfile.ZipFile(APK)
infos = z.infolist()
print("== APK: %s" % APK)
print("== entries: %d, file size: %d" % (len(infos), os.path.getsize(APK)))

# top-level summary
top = collections.Counter()
topbytes = collections.Counter()
for i in infos:
    parts = i.filename.split("/")
    key = parts[0] if len(parts) > 1 else "(root)"
    top[key] += 1
    topbytes[key] += i.file_size
print("\n== top-level groups (count, uncompressed bytes) ==")
for k, v in topbytes.most_common():
    print("%-28s %6d files  %12d bytes (%.1f MB)" % (k, top[k], v, v / 1048576.0))

# lib/ detail
print("\n== lib/ entries ==")
libs = [i for i in infos if i.filename.startswith("lib/")]
for i in sorted(libs, key=lambda x: -x.file_size):
    print("%12d  %s" % (i.file_size, i.filename))

# assets/ largest
print("\n== assets/ entries (top 60 by size) ==")
assets = [i for i in infos if i.filename.startswith("assets/")]
print("assets total: %d files, %d bytes (%.1f MB)" % (
    len(assets), sum(i.file_size for i in assets), sum(i.file_size for i in assets) / 1048576.0))
for i in sorted(assets, key=lambda x: -x.file_size)[:60]:
    print("%12d  %s" % (i.file_size, i.filename))

# model-ish extensions anywhere
MODEL_EXT = (".onnx", ".tflite", ".gguf", ".ggml", ".bin", ".pt", ".pth", ".pb", ".param",
             ".mnn", ".ncnn", ".rknn", ".nb", ".dlc", ".ort", ".safetensors", ".mlmodel",
             ".model", ".engine", ".trt", ".wk", ".weight", ".weights", ".caffemodel")
print("\n== model-extension candidates ==")
hits = [i for i in infos if i.filename.lower().endswith(MODEL_EXT)]
for i in sorted(hits, key=lambda x: -x.file_size):
    print("%12d  %s" % (i.file_size, i.filename))
if not hits:
    print("(none)")

# big files >= 1MB in assets/res/root
print("\n== all entries >= 1MB (sorted) ==")
for i in sorted(infos, key=lambda x: -x.file_size):
    if i.file_size >= 1024 * 1024:
        print("%12d  %s" % (i.file_size, i.filename))

# dex detail
print("\n== *.dex ==")
for i in infos:
    if i.filename.endswith(".dex"):
        print("%12d  %s" % (i.file_size, i.filename))

json.dump([{"name": i.filename, "size": i.file_size, "csize": i.compress_size} for i in infos],
          open(r"D:\project\dsh\research\rea\evidence\apk-entry-list.json", "w", encoding="utf-8"),
          ensure_ascii=False, indent=0)
print("\n[wrote] evidence/apk-entry-list.json")
