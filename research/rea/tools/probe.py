#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Probe a URL: report status, final URL, content-type, length, first bytes."""
import sys
sys.path.insert(0, r"D:\project\dsh\research\rea\tools")
from dl import get, UA_PC, UA_ANDROID

def probe(url, ref=None, ua=UA_PC, n=300):
    try:
        body, final, hdrs = get(url, referer=ref, ua=ua, timeout=40, retries=1)
        print("URL   :", url)
        print("FINAL :", final)
        print("STATUS: 200 (urllib)")
        print("CTYPE :", hdrs.get("Content-Type"))
        print("CLEN  :", hdrs.get("Content-Length"), "actual:", len(body))
        head = body[:n]
        print("HEAD  :", repr(head[:400]))
        magic = body[:4]
        print("MAGIC :", magic, "is_zip_apk=", magic[:2] == b"PK")
        print("-" * 70)
    except Exception as e:
        print("URL   :", url)
        print("ERR   :", repr(e)[:300])
        print("-" * 70)

if __name__ == "__main__":
    urls = sys.argv[1:]
    for u in urls:
        if "|" in u:
            url, ref = u.split("|", 1)
        else:
            url, ref = u, None
        probe(url, ref)
