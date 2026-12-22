# -*- coding: utf-8 -*-
"""Markdown -> DOCX 转换器（中文报告排版）。

复用 `record cards apk/report-build/docx_helpers.py` 的中文排版能力：
封面、目录域、页眉页脚、标题层级、表格、代码块、图片、超链接、行内加粗/行内代码。

用法：
    python md2docx.py <input.md> <output.docx> [--title 标题] [--subtitle 副标题]

Markdown 支持子集：
    标题 #..#### / 段落 / 无序列表 - * / 有序列表 1. / 表格 |a|b| /
    围栏代码 ``` / 图片 ![alt](path) / 引用 > / 分隔线 ---
    行内：**加粗** `代码` [文字](url)
"""
import argparse
import os
import re
import sys

from docx.enum.text import WD_ALIGN_PARAGRAPH
from docx.oxml import OxmlElement
from docx.oxml.ns import qn
from docx.shared import Cm, Pt, RGBColor

HERE = os.path.dirname(os.path.abspath(__file__))
HELPERS = r"D:\project\dsh\record cards apk\report-build"
sys.path.insert(0, HELPERS)
import docx_helpers as H  # noqa: E402

LINK_COLOR = RGBColor(0x1F, 0x4E, 0x79)
CODE_FILL = "F2F2F2"


# --------------------------------------------------------------- 行内解析
INLINE = re.compile(r"(\*\*.+?\*\*|`[^`]+`|\[[^\]]+\]\([^)]+\))")


def add_hyperlink(paragraph, url, text, size=10.5):
    part = paragraph.part
    r_id = part.relate_to(
        url,
        "http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink",
        is_external=True,
    )
    hl = OxmlElement("w:hyperlink")
    hl.set(qn("r:id"), r_id)
    new_run = OxmlElement("w:r")
    rpr = OxmlElement("w:rPr")
    color = OxmlElement("w:color")
    color.set(qn("w:val"), "1F4E79")
    rpr.append(color)
    u = OxmlElement("w:u")
    u.set(qn("w:val"), "single")
    rpr.append(u)
    sz = OxmlElement("w:sz")
    sz.set(qn("w:val"), str(int(size * 2)))
    rpr.append(sz)
    new_run.append(rpr)
    t = OxmlElement("w:t")
    t.text = text
    t.set(qn("xml:space"), "preserve")
    new_run.append(t)
    hl.append(new_run)
    paragraph._p.append(hl)


def add_inline(paragraph, text, size=10.5, bold=False, color=None):
    """把含 **加粗** / `代码` / [文本](url) 的字符串写入段落。"""
    pos = 0
    for m in INLINE.finditer(text):
        if m.start() > pos:
            r = paragraph.add_run(text[pos:m.start()])
            H.set_run_font(r, H.BODY_FONT, size, bold=bold, color=color)
        token = m.group(0)
        if token.startswith("**"):
            add_inline(paragraph, token[2:-2], size=size, bold=True, color=color)
        elif token.startswith("`"):
            r = paragraph.add_run(token[1:-1])
            H.set_run_font(r, "Consolas", size - 0.5, color=RGBColor(0xB0, 0x30, 0x30))
        else:
            label, url = re.match(r"\[([^\]]+)\]\(([^)]+)\)", token).groups()
            add_hyperlink(paragraph, url, label, size)
        pos = m.end()
    if pos < len(text):
        r = paragraph.add_run(text[pos:])
        H.set_run_font(r, H.BODY_FONT, size, bold=bold, color=color)


def strip_inline(text):
    text = re.sub(r"\*\*(.+?)\*\*", r"\1", text)
    text = re.sub(r"`([^`]+)`", r"\1", text)
    text = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", text)
    return text.strip()


# --------------------------------------------------------------- 块解析
def parse_blocks(text):
    lines = text.replace("\r\n", "\n").split("\n")
    blocks = []
    i = 0
    n = len(lines)
    while i < n:
        line = lines[i]
        s = line.strip()
        if not s:
            i += 1
            continue
        if s.startswith("```"):
            lang = s[3:].strip()
            i += 1
            buf = []
            while i < n and not lines[i].strip().startswith("```"):
                buf.append(lines[i])
                i += 1
            i += 1
            blocks.append(("code", lang, "\n".join(buf)))
            continue
        if re.match(r"^(-{3,}|\*{3,}|_{3,})$", s):
            blocks.append(("hr",))
            i += 1
            continue
        m = re.match(r"^(#{1,6})\s+(.*)$", s)
        if m:
            blocks.append(("h", len(m.group(1)), m.group(2).strip()))
            i += 1
            continue
        if s.startswith("|"):
            rows = []
            while i < n and lines[i].strip().startswith("|"):
                raw = lines[i].strip()
                cells = [c.strip() for c in raw.strip("|").split("|")]
                if not re.match(r"^[-: ]+$", "".join(cells)):
                    rows.append(cells)
                i += 1
            if rows:
                blocks.append(("table", rows))
            continue
        if s.startswith(">"):
            buf = []
            while i < n and lines[i].strip().startswith(">"):
                buf.append(lines[i].strip().lstrip(">").strip())
                i += 1
            blocks.append(("quote", " ".join(x for x in buf if x)))
            continue
        m = re.match(r"^!\[([^\]]*)\]\(([^)]+)\)\s*$", s)
        if m:
            blocks.append(("image", m.group(2), m.group(1)))
            i += 1
            continue
        if re.match(r"^[-*+]\s+", s):
            items = []
            while i < n and re.match(r"^[-*+]\s+", lines[i].strip()):
                items.append(re.sub(r"^[-*+]\s+", "", lines[i].strip()))
                i += 1
            blocks.append(("ul", items))
            continue
        if re.match(r"^\d+[.)]\s+", s):
            items = []
            while i < n and re.match(r"^\d+[.)]\s+", lines[i].strip()):
                items.append(re.sub(r"^\d+[.)]\s+", "", lines[i].strip()))
                i += 1
            blocks.append(("ol", items))
            continue
        buf = []
        while i < n:
            cur = lines[i]
            cs = cur.strip()
            if (not cs or cs.startswith(("```", "|", ">"))
                    or re.match(r"^#{1,6}\s", cs)
                    or re.match(r"^(-{3,}|\*{3,}|_{3,})$", cs)
                    or re.match(r"^[-*+]\s+", cs)
                    or re.match(r"^\d+[.)]\s+", cs)
                    or re.match(r"^!\[[^\]]*\]\([^)]+\)\s*$", cs)):
                break
            buf.append(cs)
            i += 1
        if buf:
            blocks.append(("p", " ".join(buf)))
    return blocks


# --------------------------------------------------------------- 渲染
def code_block(doc, content):
    for line in content.split("\n") or [""]:
        p = doc.add_paragraph()
        p.paragraph_format.space_after = Pt(0)
        p.paragraph_format.space_before = Pt(0)
        p.paragraph_format.left_indent = Cm(0.6)
        r = p.add_run(line if line else " ")
        H.set_run_font(r, "Consolas", 8.5, color=RGBColor(0x33, 0x33, 0x33))
        shd = OxmlElement("w:shd")
        shd.set(qn("w:val"), "clear")
        shd.set(qn("w:color"), "auto")
        shd.set(qn("w:fill"), CODE_FILL)
        p._p.get_or_add_pPr().append(shd)
    doc.add_paragraph().paragraph_format.space_after = Pt(2)


def render_table(doc, rows):
    header = [strip_inline(c) for c in rows[0]]
    body = [[strip_inline(c) for c in r] for r in rows[1:]]
    ncol = max(len(r) for r in rows)
    if len(header) < ncol:
        header += [""] * (ncol - len(header))
    body = [r + [""] * (ncol - len(r)) for r in body]
    total = 16.4
    widths = [total / ncol] * ncol
    if ncol == 2:
        widths = [5.0, 11.4]
    elif ncol == 3:
        widths = [3.6, 6.4, 6.4]
    H.table(doc, header, body, widths=widths, font_size=8.5)


def pick_image(path, base_dir):
    """统一转成真正 PNG（部分截图扩展名是 .png 但内容是 webp），并限制最大宽度。"""
    cand = path if os.path.isabs(path) else os.path.join(base_dir, path)
    if not os.path.exists(cand):
        return None
    try:
        from PIL import Image
        im = Image.open(cand)
        im.load()
        if im.mode not in ("RGB", "L"):
            im = im.convert("RGB")
        outdir = os.path.join(base_dir, "report-build", "img-normalized")
        os.makedirs(outdir, exist_ok=True)
        out = os.path.join(outdir, os.path.splitext(os.path.basename(cand))[0] + ".png")
        if im.width > 1000:
            im = im.resize((1000, int(im.height * 1000 / im.width)), Image.LANCZOS)
        im.save(out, "PNG", optimize=True)
        return out
    except Exception:
        return None


def build(md_path, docx_path, title=None, subtitle=None, meta=None, section_break=True):
    with open(md_path, encoding="utf-8") as f:
        text = f.read()

    blocks = parse_blocks(text)
    first_h1 = next((b[2] for b in blocks if b[0] == "h" and b[1] == 1), None)
    doc_title = title or first_h1 or os.path.splitext(os.path.basename(md_path))[0]

    doc = H.init_document()
    meta_rows = meta or [
        ("报告名称", doc_title),
        ("文档版本", "V1.0"),
        ("编制日期", "2026-11-13"),
        ("编制", "DeepSeek Harness"),
        ("用途", "同类应用对比与改进素材收集"),
    ]
    H.add_cover(doc, doc_title, subtitle or "现有同类应用分析报告", meta_rows)

    sec = H.start_body_section(doc)
    H.setup_header_footer(doc, doc_title, sec)
    H.add_toc(doc)
    doc.add_page_break()

    base_dir = os.path.dirname(os.path.abspath(md_path))
    skip_first_h1 = True  # 首个 H1 已作为封面标题，正文不再重复

    skip_until = -1
    for idx, b in enumerate(blocks):
        if idx <= skip_until:
            continue
        kind = b[0]
        if kind == "h":
            # md 的 # 是文档标题（已被封面用掉），## 视为正文一级章节
            if b[1] == 1:
                if skip_first_h1 and b[2] == first_h1:
                    skip_first_h1 = False
                continue
            level = min(max(b[1] - 1, 1), 4)
            if level == 1 and section_break:
                H.add_page_break(doc)
            doc.add_heading(strip_inline(b[2]), level=level)
        elif kind == "p":
            p = doc.add_paragraph()
            p.paragraph_format.first_line_indent = Pt(21)
            p.paragraph_format.space_after = Pt(3)
            add_inline(p, b[1])
        elif kind == "ul":
            for item in b[1]:
                p = doc.add_paragraph(style="List Bullet")
                p.paragraph_format.space_after = Pt(1)
                add_inline(p, item)
        elif kind == "ol":
            for idx, item in enumerate(b[1], 1):
                p = doc.add_paragraph()
                p.paragraph_format.left_indent = Cm(0.75)
                p.paragraph_format.first_line_indent = Cm(-0.45)
                p.paragraph_format.space_after = Pt(1)
                add_inline(p, "%d. %s" % (idx, item))
        elif kind == "table":
            render_table(doc, b[1])
        elif kind == "code":
            code_block(doc, b[2])
        elif kind == "quote":
            p = doc.add_paragraph()
            p.paragraph_format.left_indent = Cm(0.8)
            p.paragraph_format.space_after = Pt(4)
            add_inline(p, b[1], size=10, color=H.GREY)
        elif kind == "image":
            nxt = blocks[idx + 1] if idx + 1 < len(blocks) else None
            pair = (nxt is not None and nxt[0] == "image")
            if pair:
                pair_img = pick_image(nxt[1], base_dir)
            img = pick_image(b[1], base_dir)
            if img and pair and pair_img:
                from PIL import Image as _I
                _w, _h = _I.open(img).size
                ratio = _h / max(_w, 1)
                cell_w = min(6.8, 15.0 / ratio) if ratio > 1.2 else 6.8
                H.image_grid(doc, [(img, b[2] or ""), (pair_img, nxt[2] or "")],
                             cols=2, width_cm=cell_w)
                skip_until = idx + 1
            elif img:
                from PIL import Image as _I
                try:
                    _w, _h = _I.open(img).size
                except Exception:
                    _w, _h = 1000, 600
                ratio = _h / max(_w, 1)
                if ratio > 1.2:      # 手机竖屏截图：限高约 16cm
                    width_cm = min(8.0, 16.0 / ratio)
                elif ratio > 0.75:   # 接近 4:3
                    width_cm = 12.0
                else:
                    width_cm = 14.5
                H.add_image(doc, img, width_cm=width_cm, cap=b[2] or None)
            else:
                H.note(doc, "（图片缺失：%s）" % b[1])
        elif kind == "hr":
            p = doc.add_paragraph()
            p.paragraph_format.space_after = Pt(2)

    os.makedirs(os.path.dirname(os.path.abspath(docx_path)), exist_ok=True)
    doc.save(docx_path)
    return docx_path


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("md")
    ap.add_argument("docx")
    ap.add_argument("--title")
    ap.add_argument("--subtitle")
    ap.add_argument("--no-section-break", action="store_true",
                    help="一级章节不强制分页（适合短文档，减少空白页）")
    a = ap.parse_args()
    out = build(a.md, a.docx, a.title, a.subtitle,
                section_break=not a.no_section_break)
    print("OK ->", out, os.path.getsize(out), "bytes")


if __name__ == "__main__":
    main()
