import zipfile,re,sys
sys.stdout.reconfigure(encoding="utf-8",errors="replace")
z=zipfile.ZipFile(r"D:\Downloads\Ghost Downloader\Programs\wxkb_1422_32.apk")
libs=["lib/arm64-v8a/libflurry_jni.so","lib/arm64-v8a/libwcwss.so","lib/arm64-v8a/libvoiceopus.so","lib/arm64-v8a/libwechatvoicesilk.so","lib/arm64-v8a/libNNVadEmbedJNI.so","lib/arm64-v8a/libwxhld.so"]
pat=re.compile(rb"[\x20-\x7e]{5,}")
kw=re.compile(rb"(lvcsr|vad|asr|offline|voice|opus|silk|websocket|wss|trpc|\.qq\.com|wetype|model|grammar|decode)",re.I)
for L in libs:
    try: b=z.read(L)
    except Exception as e:
        print(L,"ERR",e); continue
    print("\n"+"="*80)
    print("LIB:",L,"size",len(b))
    seen=set(); hits=[]
    for m in pat.finditer(b):
        s=m.group(0)
        if kw.search(s) and len(s)<120:
            if s in seen: continue
            seen.add(s); hits.append(s.decode("latin-1"))
    for s in hits[:70]:
        print("   ",s)
    print("   [total hits]",len(hits))
