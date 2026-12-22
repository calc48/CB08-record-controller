import re,sys
h=open('evidence/mi-details.html',encoding='utf-8',errors='replace').read()
print('LEN',len(h))
for m in re.finditer('downloadBtnClick',h):
    i=m.start()
    print('=== ctx@%d ==='%i)
    print(h[max(0,i-1200):i+1800])
