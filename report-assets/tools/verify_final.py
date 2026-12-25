import sys, re, json
from pathlib import Path
sys.path.insert(0, r"D:\project\dsh\report-assets\pylibs")
from pypdf import PdfReader

ROOT = Path(r"D:\project\dsh\report-assets")
pdf = ROOT / "final-preview.pdf"
toc = json.loads((ROOT / "toc_entries.json").read_text(encoding="utf-8"))
meta = json.loads((ROOT / "meta.json").read_text(encoding="utf-8"))
old = json.loads((ROOT / "page_map.json").read_text(encoding="utf-8"))["page_map"]

r = PdfReader(str(pdf))
texts = [p.extract_text() or "" for p in r.pages]

def norm(s):
    return re.sub(r"\s+", "", s).replace("\u3000", "")

norms = [norm(t) for t in texts]

# Rebuild actual heading map from the final PDF.
actual = {}
for key in ["摘　要", "Abstract"]:
    nk = norm(key)
    for i, t in enumerate(norms, 1):
        if nk in t:
            actual[key] = i
            break
missing = []
for e in toc:
    nk = norm(e["title"])
    found = None
    for i in range(5, len(norms)):
        if nk in norms[i]:
            found = i + 1
            break
    if found is None:
        for i, t in enumerate(norms, 1):
            if nk in t:
                found = i
                break
    if found is None:
        missing.append(e["title"])
    else:
        actual[e["title"]] = found

mismatches = []
for k, v in actual.items():
    if old.get(k) != v:
        mismatches.append({"title": k, "toc_page": old.get(k), "actual": v})

toc_text = "\n".join(texts[3:5])
(ROOT / "toc_text.txt").write_text(toc_text, encoding="utf-8")

# Check TOC displays the page numbers we intended, one entry per line.
displayed = {}
for line in toc_text.splitlines():
    m = re.match(r"^(.*?)\s*\.{3,}\s*(\d+)\s*$", line.strip())
    if m:
        displayed[norm(m.group(1))] = int(m.group(2))
missing_in_toc = []
wrong_toc = []
for e in toc + [{"title": "摘　要"}, {"title": "Abstract"}]:
    key = e["title"]
    nk = norm(key)
    exp = actual.get(key, old.get(key))
    if nk not in displayed:
        missing_in_toc.append(key)
    elif displayed[nk] != exp:
        wrong_toc.append({"title": key, "expected": exp, "displayed": displayed[nk]})

all_text = "\n".join(texts)
backticks = all_text.count("`")
placeholder = all_text.count("00")
# CJK count of the complete PDF text (includes TOC duplication, headings, tables, refs).
cjk = len(re.findall(r"[\u4e00-\u9fff]", all_text))

out = {
    "pdf": str(pdf), "pages": len(texts),
    "mapped": len(actual), "missing_headings": missing,
    "toc_entries_parsed": len(displayed),
    "toc_mismatches_vs_previous": mismatches,
    "missing_in_toc_text": missing_in_toc,
    "wrong_toc_numbers": wrong_toc,
    "backticks_in_pdf": backticks,
    "double_zero_literal_occurrences": placeholder,
    "total_cjk_chars_in_pdf": cjk,
}
(ROOT / "final-verification.json").write_text(json.dumps(out, ensure_ascii=False, indent=1), encoding="utf-8")
print("done", len(texts), len(actual), len(mismatches), len(missing_in_toc), len(wrong_toc))
