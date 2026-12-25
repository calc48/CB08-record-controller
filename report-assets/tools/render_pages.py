import sys, os, json
from pathlib import Path
sys.path.insert(0, r"D:\project\dsh\report-assets\pylibs")
import pymupdf

pdf = Path(sys.argv[1])
outdir = Path(sys.argv[2])
outdir.mkdir(parents=True, exist_ok=True)
pages = sys.argv[3:] if len(sys.argv) > 3 else []
doc = pymupdf.open(str(pdf))
print(f"pages={doc.page_count}")
if not pages:
    pages = [str(i) for i in range(1, doc.page_count + 1)]
for p in pages:
    if "-" in p:
        a, b = p.split("-"); rng = range(int(a), int(b) + 1)
    else:
        rng = [int(p)]
    for n in rng:
        if n < 1 or n > doc.page_count:
            print(f"skip {n} out of range")
            continue
        page = doc[n - 1]
        pix = page.get_pixmap(matrix=pymupdf.Matrix(1.45, 1.45), alpha=False)
        fp = outdir / f"page-{n:02d}.png"
        pix.save(str(fp))
        text = page.get_text("text").strip().replace("\n", " | ")
        print(f"{fp.name} {pix.width}x{pix.height} :: {text[:160]}")
