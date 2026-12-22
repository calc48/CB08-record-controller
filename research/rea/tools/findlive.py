import json,sys
sys.stdout.reconfigure(encoding="utf-8",errors="replace")
e=json.load(open(r"D:\project\dsh\research\rea\evidence\apk-entry-list.json",encoding="utf-8"))
print("total entries",len(e))
for it in e:
    n=it["name"].lower()
    if ("live" in n or "voice-recorder" in n or "h5" in n or "webview" in n) and it["size"]>1000:
        print(it["size"], it["name"])
