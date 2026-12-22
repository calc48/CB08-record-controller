#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Robust HTTPS fetch/download with cert verification disabled (schannel workaround)."""
import ssl, sys, re, io, time
import urllib.request, urllib.error, urllib.parse

CTX = ssl.create_default_context()
CTX.check_hostname = False
CTX.verify_mode = ssl.CERT_NONE

UA_PC = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
         "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
UA_ANDROID = ("Mozilla/5.0 (Linux; Android 14; 23127PN0CC Build/UKQ1.230804.001) "
              "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")

def opener():
    h = urllib.request.HTTPSHandler(context=CTX)
    op = urllib.request.build_opener(h)
    op.addheaders = []
    return op

def get(url, referer=None, ua=UA_PC, timeout=60, retries=2, data=None, headers=None):
    last = None
    for i in range(retries + 1):
        try:
            req = urllib.request.Request(url, data=data)
            req.add_header("User-Agent", ua)
            req.add_header("Accept", "*/*")
            req.add_header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            if referer:
                req.add_header("Referer", referer)
            if headers:
                for k, v in headers.items():
                    req.add_header(k, v)
            r = opener().open(req, timeout=timeout)
            return r.read(), r.geturl(), dict(r.headers)
        except Exception as e:
            last = e
            sys.stderr.write("[get] try %d failed: %s %r\n" % (i, url, e))
            time.sleep(1.5)
    raise last

def download(url, outpath, referer=None, ua=UA_PC, timeout=120, headers=None,
             max_bytes=None, prog_every=4 * 1024 * 1024):
    req = urllib.request.Request(url)
    req.add_header("User-Agent", ua)
    req.add_header("Accept", "*/*")
    if referer:
        req.add_header("Referer", referer)
    if headers:
        for k, v in headers.items():
            req.add_header(k, v)
    r = opener().open(req, timeout=timeout)
    final = r.geturl()
    hdrs = dict(r.headers)
    total = 0
    nextprog = prog_every
    with open(outpath, "wb") as f:
        while True:
            chunk = r.read(256 * 1024)
            if not chunk:
                break
            f.write(chunk)
            total += len(chunk)
            if max_bytes and total >= max_bytes:
                break
            if total >= nextprog:
                sys.stderr.write("[dl] %d bytes (%.1f MB)\n" % (total, total / 1048576.0))
                nextprog += prog_every
    return total, final, hdrs

def hexdump_head(path, n=16):
    with open(path, "rb") as f:
        b = f.read(n)
    return b, b.hex()

if __name__ == "__main__":
    cmd = sys.argv[1]
    if cmd == "get":
        url = sys.argv[2]
        out = sys.argv[3] if len(sys.argv) > 3 else None
        ref = sys.argv[4] if len(sys.argv) > 4 else None
        ua = UA_ANDROID if (len(sys.argv) > 5 and sys.argv[5] == "android") else UA_PC
        body, final, hdrs = get(url, referer=ref, ua=ua)
        sys.stderr.write("[get] final=%s len=%d type=%s\n" % (final, len(body), hdrs.get("Content-Type")))
        if out:
            with open(out, "wb") as f:
                f.write(body)
        else:
            sys.stdout.buffer.write(body)
    elif cmd == "dl":
        url = sys.argv[2]
        out = sys.argv[3]
        ref = sys.argv[4] if len(sys.argv) > 4 and sys.argv[4] != "-" else None
        total, final, hdrs = download(url, out, referer=ref)
        sys.stderr.write("[dl] final=%s bytes=%d type=%s\n" % (final, total, hdrs.get("Content-Type")))
        b, h = hexdump_head(out)
        print("HEAD16=%s MAGIC=%r" % (h, b[:4]))
