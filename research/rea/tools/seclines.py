import io,sys,re
sys.stdout.reconfigure(encoding="utf-8",errors="replace")
p=r"D:\project\dsh\research\rea\evidence\dex-recorder-evidence.txt"
lines=open(p,encoding="utf-8",errors="replace").read().split("\n")
for i,l in enumerate(lines):
    if l.startswith("## ") or l.startswith("[count]"):
        print(i+1, l)
