import zipfile,re,sys
sys.stdout.reconfigure(encoding="utf-8",errors="replace")
z=zipfile.ZipFile(r"D:\Downloads\Ghost Downloader\Programs\wxkb_1422_32.apk")
b=z.read("lib/arm64-v8a/libwxhld.so")
print("size",len(b))
pat=re.compile(rb"[\x20-\x7e]{5,}")
kw=re.compile(rb"(asr|ASR|lvcsr|offline|decoder|decode|lm_|model|grammar|recog|punctuat|smart|nnvad|fbank|pinyin|voice)",re.I)
seen=set();hits=[]
for m in pat.finditer(b):
    s=m.group(0)
    if kw.search(s) and len(s)<140 and s not in seen:
        seen.add(s);hits.append(s.decode("latin-1"))
print("hits",len(hits))
for s in hits[:140]: print("  ",s)
