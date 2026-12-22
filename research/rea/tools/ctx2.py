import re
h=open('evidence/mi-details.html',encoding='utf-8',errors='replace').read()
for pat in ['allowDownload','miverify','rKey','rEnv','securityList','whiteList','1529163','version']:
    print('### ',pat)
    for m in re.finditer(pat,h):
        i=m.start()
        seg=h[max(0,i-200):i+300]
        print(repr(seg))
        print('---')
