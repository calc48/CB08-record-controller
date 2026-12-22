import re, json
h=open('evidence/sj-detail.html',encoding='utf-8',errors='replace').read()
print('LEN',len(h))
for pat in [r'[^"\\\s]{0,160}\.apk[^"\\\s]{0,120}', r'"apkUrl"[^,]{0,300}', r'"versionName"[^,]{0,120}', r'"versionCode"[^,]{0,80}', r'"fileSize"[^,]{0,80}', r'"pkgName"[^,]{0,120}']:
    print('### PAT',pat)
    seen=set()
    for m in re.finditer(pat,h):
        v=m.group(0)
        if v in seen: continue
        seen.add(v)
        print(v[:400])
    print('---')
