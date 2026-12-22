import re
h=open('evidence/sj-detail.html',encoding='utf-8',errors='replace').read()
print('### wetype occurrences:', len(re.findall('wetype',h)))
for m in list(re.finditer('wetype',h))[:12]:
    i=m.start(); print(repr(h[max(0,i-200):i+200])); print('---')
print('### NEXT_DATA present:', '__NEXT_DATA__' in h, ' self.__next_f:', 'self.__next_f' in h)
print('### api paths:')
for m in re.finditer(r'"(/[a-zA-Z0-9_/\-\.]*(?:api|detail|apk|download)[a-zA-Z0-9_/\-\.]*)"',h):
    print(m.group(1))
