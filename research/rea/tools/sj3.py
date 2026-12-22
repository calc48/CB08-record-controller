import re, json
h=open('evidence/sj-detail.html',encoding='utf-8',errors='replace').read()
m=re.search(r'<script id="__NEXT_DATA__"[^>]*>(.*?)</script>',h,re.S)
print('found next data:', bool(m))
if m:
    j=json.loads(m.group(1))
    s=json.dumps(j,ensure_ascii=False)
    print('json len',len(s))
    open('evidence/sj-next-data.json','w',encoding='utf-8').write(json.dumps(j,ensure_ascii=False,indent=1))
    # find interesting keys
    def walk(o,path=''):
        if isinstance(o,dict):
            for k,v in o.items():
                p=path+'.'+k
                if isinstance(v,(dict,list)): walk(v,p)
                else:
                    lk=k.lower()
                    if any(t in lk for t in ['apk','url','version','size','md5','sha','package','pkgname']):
                        sv=str(v)
                        if len(sv)<300 and sv.strip(): print(p,'=',sv)
        elif isinstance(o,list):
            for i,v in enumerate(o[:50]): walk(v,path+'[%d]'%i)
    walk(j)
