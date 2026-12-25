from pathlib import Path
import json, re

ROOT = Path(__file__).resolve().parent.parent
CONTENT = ROOT / "content"
FILES = ["ch1.md", "ch2.md", "ch3.md", "ch4.md", "ch5.md", "ch6.md", "ch7.md", "back.md"]

blocks = []
for fn in FILES:
    lines = (CONTENT / fn).read_text(encoding="utf-8").splitlines()
    i = 0
    while i < len(lines):
        raw = lines[i].rstrip()
        s = raw.strip()
        if not s:
            i += 1
            continue
        if s.startswith("{{TABLE"):
            meta = {}
            rows = []
            i += 1
            while i < len(lines) and lines[i].strip() != "}}":
                t = lines[i].strip()
                if t.startswith("|"):
                    cells = [c.strip() for c in t.strip("|").split("|")]
                    rows.append(cells)
                elif ":" in t:
                    k, v = t.split(":", 1)
                    meta[k.strip()] = v.strip()
                i += 1
            if not rows:
                raise ValueError(f"empty table in {fn}")
            ncols = len(rows[0])
            for r in rows:
                if len(r) != ncols:
                    raise ValueError(f"table column mismatch in {fn}: {r}")
            widths = [float(x) for x in meta.get("widths", "").split(",") if x.strip()]
            if len(widths) != ncols:
                raise ValueError(f"widths mismatch in {fn}: {len(widths)} vs {ncols}")
            blocks.append({
                "type": "table", "caption": meta.get("caption", ""),
                "headers": rows[0], "rows": rows[1:], "widths": widths,
                "note": meta.get("note", ""), "source": fn,
            })
            i += 1
            continue
        if s.startswith("{{FIG"):
            meta = {}
            i += 1
            while i < len(lines) and lines[i].strip() != "}}":
                t = lines[i].strip()
                if ":" in t:
                    k, v = t.split(":", 1)
                    meta[k.strip()] = v.strip()
                i += 1
            blocks.append({
                "type": "figure", "path": meta["path"], "width": float(meta.get("width", 580)),
                "caption": meta.get("caption", ""), "note": meta.get("note", ""),
            })
            i += 1
            continue
        if s.startswith("### "):
            blocks.append({"type": "subsection", "title": s[4:].strip(), "source": fn})
            i += 1
            continue
        if s.startswith("## "):
            blocks.append({"type": "section", "title": s[3:].strip(), "source": fn})
            i += 1
            continue
        if s.startswith("# "):
            body = s[2:].strip()
            if "|" in body:
                title, kicker = [x.strip() for x in body.split("|", 1)]
            else:
                title, kicker = body, ""
            blocks.append({"type": "chapter", "title": title, "kicker": kicker, "source": fn})
            i += 1
            continue
        if re.match(r"^\[\d+\]", s):
            blocks.append({"type": "ref", "text": s, "source": fn})
            i += 1
            continue
        # plain body paragraph: assume one paragraph per line
        blocks.append({"type": "body", "text": s, "source": fn})
        i += 1

def _strip_code_marks(obj):
    if isinstance(obj, str):
        return obj.replace("`", "")
    if isinstance(obj, list):
        return [_strip_code_marks(x) for x in obj]
    if isinstance(obj, dict):
        return {k: (v if k in ("type", "path", "source") else _strip_code_marks(v)) for k, v in obj.items()}
    return obj

blocks = _strip_code_marks(blocks)

(ROOT / "blocks.json").write_text(json.dumps(blocks, ensure_ascii=False, indent=1), encoding="utf-8")
toc = [{"level": 1, "title": b["title"]} for b in blocks if b["type"] == "chapter"]
toc += []  # inserted in document order below
ordered = []
for b in blocks:
    if b["type"] == "chapter":
        ordered.append({"level": 1, "title": b["title"]})
    elif b["type"] == "section":
        ordered.append({"level": 2, "title": b["title"]})
(ROOT / "toc_entries.json").write_text(json.dumps(ordered, ensure_ascii=False, indent=1), encoding="utf-8")

def cjk_count(s):
    return len(re.findall(r"[\u4e00-\u9fff]", s))

all_text = []
for fn in FILES:
    all_text.append((CONTENT / fn).read_text(encoding="utf-8"))
chars = cjk_count("\n".join(all_text))
print(f"blocks={len(blocks)} tables={sum(1 for b in blocks if b['type']=='table')} figures={sum(1 for b in blocks if b['type']=='figure')} toc={len(ordered)}")
print(f"CJK characters in chapters+backmatter: {chars}")
print(f"chapter titles: {[b['title'] for b in blocks if b['type']=='chapter']}")
