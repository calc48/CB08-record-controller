p=r"D:\project\dsh\research\rea\tools\mine_report.py"
s=open(p,encoding="utf-8").read()
s=s.replace('out = open(os.path.join(BASE, "dex-sections.txt"), "w", encoding="utf-8")',
            'out = open(os.path.join(BASE, "dex-sections.txt"), "w", encoding="utf-8", errors="replace")')
s=s.replace('strings = [l for l in open(os.path.join(BASE, "dex-all-strings.txt"), encoding="utf-8").read().split("\\n") if l]',
            'strings = [l for l in open(os.path.join(BASE, "dex-all-strings.txt"), encoding="utf-8", errors="replace").read().split("\\n") if l]')
open(p,"w",encoding="utf-8").write(s)
print("patched")
