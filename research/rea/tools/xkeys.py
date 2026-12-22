import re,sys
sys.stdout.reconfigure(encoding="utf-8",errors="replace")
strings=open(r"D:\project\dsh\research\rea\evidence\dex-all-strings.txt",encoding="utf-8",errors="replace").read().split("\n")
def show(title,pat,maxlen=200):
    rx=re.compile(pat); seen=set(); res=[]
    for s in strings:
        if s in seen: continue
        if rx.search(s) and len(s)<=maxlen:
            seen.add(s); res.append(s)
    print("\n### %s  (n=%d)"%(title,len(res)))
    for s in sorted(res): print("   ",repr(s))
show("voice_transmission_* (pipeline telemetry)","voice_transmission")
show("asr_* / voice_* metric keys","^(asr_|voice_)")
show("wxqcloud hosts / wetype service host","(wxqcloud|_wetype_|wetype\\.qq|ime\\.wetype)")
show("live / stream / socket keys","(live_|_live|stream|Stream|websocket|ws_|_ws)")
