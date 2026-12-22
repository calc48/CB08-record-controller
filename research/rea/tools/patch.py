import io,sys
p=r"D:\project\dsh\research\rea\tools\dex_mine.py"
s=open(p,encoding="utf-8").read()
s=s.replace('import struct, sys, re, json, os, collections',
 'import struct, sys, re, json, os, collections\ntry:\n    sys.stdout.reconfigure(encoding="utf-8", errors="replace")\nexcept Exception:\n    pass')
old='for u in sorted(urls):\n    print(u)'
new='URLS=sorted(urls)'
s=s.replace(old,new)
s=s.replace('for h, c in hosts.most_common(200):\n    print("%4d  %s" % (c, h))',
 'HOSTS=hosts.most_common(300)')
s=s.replace('for d in domains:\n    print(d)','DOMAINS=domains')
s=s.replace('for c in hits:\n    print(c)','HITS=hits')
s=s.replace('""""""','')
# replace keyword print block tail
s=s.replace('        seen.add(s)\n        print(repr(s))','        seen.add(s)\nKW=sorted(seen)')
s=s.replace('print("[count]", len(seen))','')
s=s.replace('print("[count]", len(hits))','')
open(p,"w",encoding="utf-8").write(s)
print("patched")
