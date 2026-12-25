import sys, re, json
from pathlib import Path
sys.path.insert(0, r"D:\project\dsh\report-assets\pylibs")
from pypdf import PdfReader

ROOT = Path(r"D:\project\dsh\report-assets")
pdf = Path(sys.argv[1])
out_json = ROOT / "page_map.json"
toc = json.loads((ROOT / "toc_entries.json").read_text(encoding="utf-8"))
meta = json.loads((ROOT / "meta.json").read_text(encoding="utf-8"))

r = PdfReader(str(pdf))
texts = []
for p in r.pages:
    t = p.extract_text() or ""
    texts.append(t)

def norm(s):
    return re.sub(r"\s+", "", s).replace("\u3000", "")

norms = [norm(t) for t in texts]

# Front matter
page_map = {}
for key in ["摘　要", "Abstract"]:
    nk = norm(key)
    for i, t in enumerate(norms, 1):
        if nk in t:
            page_map[key] = i
            break

# Chapters / sections: search after the two TOC pages (pages 4-5), i.e. from page 6.
missing = []
for e in toc:
    key = e["title"]
    nk = norm(key)
    found = None
    for i in range(5, len(norms)):  # 0-based page 6
        if nk in norms[i]:
            found = i + 1
            break
    if found is None:
        # fall back to any page
        for i, t in enumerate(norms, 1):
            if nk in t:
                found = i
                break
    if found is None:
        missing.append(key)
    else:
        page_map[key] = found

# diagnostics
stats = []
for i, t in enumerate(texts, 1):
    compact = re.sub(r"\s+", "", t)
    # remove repeating running header/footer for content count estimate
    body = compact.replace(norm("AI+录音卡本地优先全栈套件 / 毕业实习报告"), "")
    body = body.replace(norm("AI+录音卡本地优先全栈套件 · 毕业实习报告 · 2026.12"), "")
    stats.append({"page": i, "chars": len(body), "head": compact[:70]})
low = [s for s in stats if s["chars"] < 260]
out = {"pdf": str(pdf), "pages": len(texts), "page_map": page_map, "missing": missing, "low_pages": low}
out_json.write_text(json.dumps(out, ensure_ascii=False, indent=1), encoding="utf-8")
print("ok", len(texts), "mapped", len(page_map), "missing", len(missing), "low", len(low))
