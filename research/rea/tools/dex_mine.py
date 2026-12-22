#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Parse DEX files: class descriptors, string pool, network/speech keyword mining."""
import struct, sys, re, json, os, collections
try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

APK = r"D:\Downloads\Ghost Downloader\Programs\wxkb_1422_32.apk"
OUT = r"D:\project\dsh\research\rea\evidence"
DEXES = ["classes.dex", "classes2.dex", "classes3.dex", "classes4.dex"]
import zipfile
z = zipfile.ZipFile(APK)

def uleb128(b, pos):
    result = 0
    shift = 0
    while True:
        byte = b[pos]
        pos += 1
        result |= (byte & 0x7F) << shift
        if not (byte & 0x80):
            break
        shift += 7
    return result, pos

def parse_dex(name):
    data = z.read(name)
    if data[:4] != b"dex\n":
        return None
    string_ids_size, string_ids_off = struct.unpack_from("<II", data, 0x38)
    type_ids_size, type_ids_off = struct.unpack_from("<II", data, 0x40)
    class_defs_size, class_defs_off = struct.unpack_from("<II", data, 0x60)
    strings = []
    for i in range(string_ids_size):
        off = struct.unpack_from("<I", data, string_ids_off + 4 * i)[0]
        _, p = uleb128(data, off)
        e = data.index(b"\x00", p)
        strings.append(data[p:e].decode("utf-8", "replace"))
    types = []
    for i in range(type_ids_size):
        idx = struct.unpack_from("<I", data, type_ids_off + 4 * i)[0]
        types.append(strings[idx])
    classes = []
    for i in range(class_defs_size):
        cls_idx = struct.unpack_from("<I", data, class_defs_off + 32 * i)[0]
        classes.append(types[cls_idx])
    return {"name": name, "strings": strings, "types": types, "classes": classes}

parsed = []
for d in DEXES:
    try:
        r = parse_dex(d)
        if r:
            parsed.append(r)
            print("[dex] %-14s strings=%7d types=%7d classes=%6d" % (d, len(r["strings"]), len(r["types"]), len(r["classes"])))
    except Exception as e:
        print("[dex] %s ERR %r" % (d, e))

all_strings = []
all_classes = []
for r in parsed:
    all_strings.extend(r["strings"])
    all_classes.extend(r["classes"])
print("TOTAL strings=%d classes=%d" % (len(all_strings), len(all_classes)))
uniq_strings = sorted(set(all_strings))
uniq_classes = sorted(set(all_classes))

os.makedirs(OUT, exist_ok=True)
with open(os.path.join(OUT, "dex-all-strings.txt"), "w", encoding="utf-8") as f:
    f.write("\n".join(uniq_strings))
with open(os.path.join(OUT, "dex-all-classes.txt"), "w", encoding="utf-8") as f:
    f.write("\n".join(uniq_classes))
print("[wrote] dex-all-strings.txt (%d uniq)" % len(uniq_strings))
print("[wrote] dex-all-classes.txt (%d uniq)" % len(uniq_classes))

# ---- 1. URLs / endpoints ----
print("\n================ URL-like strings ================")
url_re = re.compile(r"(https?|wss?|ftp)://[^\s\"'<>]{4,300}")
hosts = collections.Counter()
urls = set()
for s in uniq_strings:
    for m in url_re.finditer(s):
        u = m.group(0)
        urls.add(u)
        hm = re.match(r"[a-z]+://([^/:]+)", u)
        if hm:
            hosts[hm.group(1)] += 1
URLS=sorted(urls)
print("\n---- hosts ----")
HOSTS=hosts.most_common(300)

# ---- 2. bare domain strings ----
print("\n================ bare domain-like strings ================")
dom_re = re.compile(r"^[a-z0-9]([a-z0-9\-]{0,62}\.)+(com|cn|net|org|qq|io|tv|cc|top|xyz|info)(\.[a-z]{2})?$")
domains = sorted({s for s in uniq_strings if dom_re.match(s)})
DOMAINS=domains

# ---- 3. speech / recorder classes ----
print("\n================ classes matching voice/record/asr/speech ================")
kw = re.compile(r"(voicerecorder|VoiceRecord|asr|speech|recogni|transcri|audio|microphone|recorder|opus|silk|pcm|websocket|wss)", re.I)
hits = [c for c in uniq_classes if kw.search(c)]
HITS=hits


# ---- 4. protocol / stream keywords in strings ----
print("\n================ keyword-mined strings ================")
kw2 = re.compile(r"(websocket|wss://|ws://|chunk|segment|stream|opus|silk|amr|aac|pcm|sample_?rate|16000|44100|vad|endpoint|asr|transcri|recogni|speech|partial|interim|punctuat)", re.I)
seen = set()
for s in uniq_strings:
    if kw2.search(s) and len(s) < 300:
        if s in seen:
            continue
        seen.add(s)
KW=sorted(seen)

