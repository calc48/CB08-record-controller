import json
j=json.load(open('evidence/sj-next-data.json',encoding='utf-8'))
it=j['props']['pageProps']['dynamicCardResponse']['data']['components'][1]['data']['itemData'][0]
print(json.dumps(it,ensure_ascii=False,indent=1)[:6000])
