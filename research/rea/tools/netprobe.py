import zipfile,re,sys
sys.stdout.reconfigure(encoding="utf-8",errors="replace")
z=zipfile.ZipFile(r"D:\Downloads\Ghost Downloader\Programs\wxkb_1422_32.apk")
libs=["lib/arm64-v8a/libime_net.so","lib/arm64-v8a/libandromeda.so","lib/arm64-v8a/libwxhld_jni.so"]
dom=re.compile(rb"(?:[a-z0-9][a-z0-9\-]{0,40}\.)+(?:qq\.com|qq\.cn|weixin\.qq\.com|tencent\.com|myqcloud\.com|qcloud\.com|weixin\.com|gtimg\.com|qpic\.cn)")
for L in libs:
    b=z.read(L)
    print("\n===",L,len(b))
    seen=set()
    for m in dom.finditer(b):
        s=m.group(0).decode("latin-1")
        if s not in seen:
            seen.add(s); print("  ",s)
    # asr / voice related
    kw=re.compile(rb"(asr|ASR|voice|VAD|vad|trpc|grpc|wss|websocket|offline|decoder)[ -~]{0,60}")
    hits=set()
    for m in re.finditer(rb"[\x20-\x7e]{6,}",b):
        s=m.group(0)
        if re.search(rb"(asr|voice|vad|trpc|websocket|wss|offline ?asr|decoder)",s,re.I) and len(s)<110:
            hits.add(s.decode("latin-1"))
    print("  -- asr/voice-ish strings:",len(hits))
    for s in sorted(hits)[:45]: print("    ",s)
