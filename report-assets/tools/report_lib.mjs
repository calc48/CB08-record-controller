import fs from 'node:fs/promises';
import path from 'node:path';

const ASSET_DIR = 'D:/project/dsh/report-assets';
const NAVY = '#0B1F33';
const PRIMARY = '#14507A';
const TEAL = '#18A7B8';
const BRIGHT_TEAL = '#18B6C9';
const BODY = '#1D2B3A';
const MUTED = '#5B6B7B';
const LIGHT_MUTED = '#6B7C8F';
const RULE = '#DCE4EC';

const BODY_FONT = { ff: 'Times New Roman', eastAsiaFontFamily: '宋体' };
const HEAD_FONT = { ff: 'Microsoft YaHei', eastAsiaFontFamily: '微软雅黑' };
const EN_FONT = { ff: 'Times New Roman', eastAsiaFontFamily: '宋体' };

const TEXT_BODY = { ...BODY_FONT, fs: 12, cl: { rgb: BODY }, bl: 0 };
const TEXT_HEAD = { ...HEAD_FONT, fs: 20, cl: { rgb: NAVY }, bl: 1 };
const TEXT_SECTION = { ...HEAD_FONT, fs: 14.5, cl: { rgb: PRIMARY }, bl: 1 };
const TEXT_SUBSECTION = { ...HEAD_FONT, fs: 12.5, cl: { rgb: NAVY }, bl: 1 };
const TEXT_CAPTION = { ...HEAD_FONT, fs: 9.8, cl: { rgb: NAVY }, bl: 1 };
const TEXT_NOTE = { ...HEAD_FONT, fs: 8.6, cl: { rgb: LIGHT_MUTED }, bl: 0 };

function para(style) {
  return {
    horizontalAlign: 4,
    indentFirstLine: { v: 32 },
    lineSpacing: 1.55,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 4 },
    widowControl: 1,
    textStyle: { ...TEXT_BODY },
    ...style,
  };
}

function countWords(s) {
  return (s.match(/[\u4e00-\u9fff]/g) || []).length;
}

export async function resetAndHeader(doc) {
  // setup header / footer and different first page
  doc.setHeaderFooterOptions({ useFirstPageHeaderFooter: 1 });
  const sec = doc.getSections()[0];
  const hId = sec.getHeaderId();
  const fId = sec.getFooterId();
  const hp = doc.getParagraphs(hId)[0];
  hp.setText('AI+录音卡本地优先全栈套件  /  毕业实习报告');
  hp.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 2 },
    borderBottom: { color: { rgb: RULE }, width: 0.75, dashStyle: 1, padding: 3 },
    textStyle: { ...HEAD_FONT, fs: 8.5, cl: { rgb: LIGHT_MUTED }, bl: 0 },
  });
  const fp = doc.getParagraphs(fId)[0];
  fp.setText('AI+录音卡本地优先全栈套件  ·  毕业实习报告  ·  2026.12');
  fp.setStyle({
    horizontalAlign: 2,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 0 },
    textStyle: { ...HEAD_FONT, fs: 8.2, cl: { rgb: '#7E8FA1' }, bl: 0 },
  });
}

function firstParagraphOrNew(doc) {
  const ps = doc.getParagraphs();
  return ps.length ? ps[0] : doc.appendParagraph('');
}

export async function buildFront(doc, meta, tocEntries, pageMap = {}) {
  await resetAndHeader(doc);
  const p0 = firstParagraphOrNew(doc);
  p0.setText(meta.kicker);
  p0.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 26 },
    spaceAfter: { v: 30 },
    textStyle: { ...HEAD_FONT, fs: 9.2, bl: 1, cl: { rgb: TEAL } },
  });

  let p = doc.appendParagraph(meta.label);
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 0.95,
    spacingRule: 0,
    spaceBefore: { v: 6 },
    spaceAfter: { v: 14 },
    keepNext: 1,
    textStyle: { ...HEAD_FONT, fs: 36, bl: 1, cl: { rgb: NAVY } },
  });

  // teal rule under the report label
  p = doc.appendParagraph(' ');
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 26 },
    borderBottom: { color: { rgb: BRIGHT_TEAL }, width: 2.2, dashStyle: 1, padding: 2 },
    textStyle: { ...HEAD_FONT, fs: 1, cl: { rgb: '#FFFFFF' } },
  });

  p = doc.appendParagraph(meta.title1);
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.08,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 2 },
    keepNext: 1,
    textStyle: { ...HEAD_FONT, fs: 29, bl: 1, cl: { rgb: NAVY } },
  });
  p = doc.appendParagraph(meta.title2);
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.08,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 16 },
    keepNext: 1,
    textStyle: { ...HEAD_FONT, fs: 29, bl: 1, cl: { rgb: NAVY } },
  });
  p = doc.appendParagraph(meta.subtitle);
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.35,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 12 },
    textStyle: { ...HEAD_FONT, fs: 13.8, bl: 0, cl: { rgb: PRIMARY } },
  });
  p = doc.appendParagraph(meta.tagline);
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.5,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 0 },
    textStyle: { ...HEAD_FONT, fs: 11.2, bl: 0, cl: { rgb: MUTED } },
  });

  // spacer that keeps the identity block in the lower part of the cover
  p = doc.appendParagraph(' ');
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 96 },
    spaceAfter: { v: 0 },
    textStyle: { ...HEAD_FONT, fs: 8, cl: { rgb: '#FFFFFF' } },
  });

  // identity table: label + value, borderless, generous row height
  const rows = meta.fields.map(([k, v]) => [k, v]);
  const tbl = doc.insertTableFromData(rows, {
    width: 500,
    columnWidths: [116, 384],
    rowHeights: [33, 33, 33, 33, 33, 33],
    cellMargin: { top: { v: 4 }, bottom: { v: 4 }, start: { v: 0 }, end: { v: 8 } },
  });
  if (!tbl) throw new Error('cover info table insert failed');
  // fill cell styles via content offsets
  let allParas = doc.getParagraphs();
  for (let r = 0; r < rows.length; r++) {
    for (let c = 0; c < 2; c++) {
      const cr = tbl.getCellContentRange(r, c);
      if (!cr) continue;
      const cellParas = allParas.filter((q) => {
        const info = q.getInfo();
        return info.startOffset >= cr.startOffset && info.startOffset < cr.endOffset;
      });
      for (const cp of cellParas) {
        cp.setStyle({
          horizontalAlign: 1,
          indentFirstLine: { v: 0 },
          lineSpacing: 1.15,
          spacingRule: 0,
          spaceBefore: { v: 0 },
          spaceAfter: { v: 0 },
          textStyle: {
            ...HEAD_FONT,
            fs: c === 0 ? 10.2 : 10.8,
            bl: 0,
            cl: { rgb: c === 0 ? '#7E8FA1' : NAVY },
          },
        });
      }
    }
  }
  // hide table borders
  tbl.setTableBorder({ preset: 'none', color: '#FFFFFF', width: 0 });

  p = doc.appendParagraph('数据截至 2026 年 12 月 25 日  ｜  除特别注明外，均为项目实测或内部验收记录');
  p.setStyle({
    horizontalAlign: 2,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.3,
    spacingRule: 0,
    spaceBefore: { v: 24 },
    spaceAfter: { v: 0 },
    textStyle: { ...HEAD_FONT, fs: 8.2, bl: 0, cl: { rgb: '#7E8FA1' } },
  });

  // ---------- 摘要 ----------
  p = doc.appendParagraph('摘　要');
  // Put the cover in its own section so that the running header/footer never
  // appears on page 1, without depending on renderer support for "different first page".
  const frontStart = p.getInfo().startOffset;
  const coverSection = doc.insertSectionBreak(frontStart, { nextSectionType: 3 });
  if (!coverSection) throw new Error('cover section break insert failed');
  doc.setHeaderFooterOptions({ useFirstPageHeaderFooter: 0 });
  const afterBreak = doc.getSections();
  afterBreak[afterBreak.length - 1].setHeaderFooterOptions({ useFirstPageHeaderFooter: 0 });
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 2 },
    pageBreakBefore: 0,
    keepNext: 1,
    textStyle: { ...HEAD_FONT, fs: 23, bl: 1, cl: { rgb: NAVY } },
  });
  p = doc.appendParagraph('ABSTRACT');
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 20 },
    keepNext: 1,
    textStyle: { ...HEAD_FONT, fs: 9.2, bl: 1, cl: { rgb: TEAL } },
  });
  for (const t of meta.abstractCN) {
    p = doc.appendParagraph(t);
    p.setStyle(para({ spaceAfter: { v: 7 } }));
  }
  p = doc.appendParagraph('关键词：' + meta.keywordsCN);
  p.setStyle(para({
    indentFirstLine: { v: 0 },
    spaceBefore: { v: 10 },
    spaceAfter: { v: 0 },
    textStyle: { ...TEXT_BODY, fs: 11.2, bl: 1, cl: { rgb: PRIMARY } },
  }));

  // ---------- Abstract (English) ----------
  p = doc.appendParagraph('Abstract');
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 2 },
    pageBreakBefore: 1,
    keepNext: 1,
    textStyle: { ...EN_FONT, fs: 23, bl: 1, cl: { rgb: NAVY } },
  });
  p = doc.appendParagraph('RESEARCH SUMMARY');
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 20 },
    keepNext: 1,
    textStyle: { ...HEAD_FONT, fs: 9.2, bl: 1, cl: { rgb: TEAL } },
  });
  for (const t of meta.abstractEN) {
    p = doc.appendParagraph(t);
    p.setStyle({
      horizontalAlign: 4,
      indentFirstLine: { v: 30 },
      lineSpacing: 1.55,
      spacingRule: 0,
      spaceBefore: { v: 0 },
      spaceAfter: { v: 7 },
      widowControl: 1,
      textStyle: { ...EN_FONT, fs: 11.5, cl: { rgb: BODY }, bl: 0 },
    });
  }
  p = doc.appendParagraph('Keywords: ' + meta.keywordsEN);
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.5,
    spacingRule: 0,
    spaceBefore: { v: 10 },
    spaceAfter: { v: 0 },
    textStyle: { ...EN_FONT, fs: 11.2, bl: 1, cl: { rgb: PRIMARY } },
  });

  // ---------- 目录 ----------
  p = doc.appendParagraph('CONTENTS');
  p.setStyle({
    horizontalAlign: 2,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 2 },
    pageBreakBefore: 1,
    keepNext: 1,
    textStyle: { ...HEAD_FONT, fs: 9.2, bl: 1, cl: { rgb: TEAL } },
  });
  p = doc.appendParagraph('目　录');
  p.setStyle({
    horizontalAlign: 2,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 16 },
    keepNext: 1,
    textStyle: { ...HEAD_FONT, fs: 25, bl: 1, cl: { rgb: NAVY } },
  });

  const state = { toc: [], pageMap, generatedAt: new Date().toISOString() };
  // front matter entries (abstract pages are reported separately; pages read from map)
  const frontEntries = [
    { level: 1, title: '摘　要', page: pageMap['摘　要'] ?? '00', front: true },
    { level: 1, title: 'Abstract', page: pageMap['Abstract'] ?? '00', front: true },
  ];
  for (const e of frontEntries) {
    p = addTocParagraph(doc, e);
    state.toc.push({ title: e.title, id: p.getId(), front: true });
  }
  for (const e of tocEntries) {
    const ee = { ...e, page: pageMap[e.title] ?? '00' };
    p = addTocParagraph(doc, ee);
    state.toc.push({ title: e.title, id: p.getId(), level: e.level });
  }
  await fs.writeFile(path.join(ASSET_DIR, 'toc_state.json'), JSON.stringify(state, null, 1), 'utf-8');
  return { paragraphs: doc.getParagraphs().length, tables: doc.getTables().length, toc: state.toc.length };
}

function addTocParagraph(doc, e) {
  const p = doc.appendParagraph(e.title + '\t' + e.page);
  const isTop = e.level === 1;
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    indentStart: { v: isTop ? 0 : 22 },
    lineSpacing: 1.08,
    spacingRule: 0,
    spaceBefore: { v: isTop ? 4 : 0 },
    spaceAfter: { v: 0 },
    keepNext: 0,
    tabStops: [{ offset: 586, alignment: 3, leader: 2 }],
    textStyle: {
      ...HEAD_FONT,
      fs: isTop ? 11.2 : 10.0,
      bl: isTop ? 1 : 0,
      cl: { rgb: isTop ? NAVY : '#405568' },
    },
  });
  return p;
}

export async function updateToc(doc, pageMap) {
  const state = JSON.parse(await fs.readFile(path.join(ASSET_DIR, 'toc_state.json'), 'utf-8'));
  const all = doc.getParagraphs();
  const byId = new Map(all.map((p) => [p.getId(), p]));
  let updated = 0;
  for (const e of state.toc) {
    const p = byId.get(e.id);
    if (!p) continue;
    const page = pageMap[e.title] ?? '00';
    const isTop = e.level === 1;
    p.setText(e.title + '\t' + page);
    p.setStyle({
      horizontalAlign: 1,
      indentFirstLine: { v: 0 },
      indentStart: { v: isTop ? 0 : 22 },
      lineSpacing: 1.08,
      spacingRule: 0,
      spaceBefore: { v: isTop ? 4 : 0 },
      spaceAfter: { v: 0 },
      keepNext: 0,
      tabStops: [{ offset: 586, alignment: 3, leader: 2 }],
      textStyle: {
        ...HEAD_FONT,
        fs: isTop ? 11.2 : 10.0,
        bl: isTop ? 1 : 0,
        cl: { rgb: isTop ? NAVY : '#405568' },
      },
    });
    updated++;
  }
  state.pageMap = pageMap;
  await fs.writeFile(path.join(ASSET_DIR, 'toc_state.json'), JSON.stringify(state, null, 1), 'utf-8');
  return { updated };
}

function addRichBody(doc, text, style) {
  const parts = text.split('**');
  // Keep both normal and emphasised segments in the visible text.  The odd
  // parts are located in this reconstructed plain text and then styled bold.
  const plain = parts.join('');
  const p = doc.appendParagraph(plain);
  p.setStyle(style);
  let cursor = 0;
  const info = p.getInfo();
  for (let i = 1; i < parts.length; i += 2) {
    const seg = parts[i];
    if (!seg) continue;
    const pos = plain.indexOf(seg, cursor);
    if (pos >= 0) {
      const r = doc.getTextRange(info.startOffset + pos, info.startOffset + pos + seg.length);
      r.setTextStyle({ bl: 1, cl: { rgb: PRIMARY } });
      cursor = pos + seg.length;
    }
  }
  return p;
}

function addChapter(doc, b) {
  let p = doc.appendParagraph(b.kicker || '');
  if (b.kicker) {
    p.setStyle({
      horizontalAlign: 1,
      indentFirstLine: { v: 0 },
      lineSpacing: 1.0,
      spacingRule: 0,
      spaceBefore: { v: 4 },
      spaceAfter: { v: 4 },
      pageBreakBefore: 1,
      keepNext: 1,
      keepLines: 1,
      outlineLevel: 0,
      textStyle: { ...HEAD_FONT, fs: 9.2, bl: 1, cl: { rgb: TEAL } },
    });
  }
  p = doc.appendParagraph(b.title);
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.15,
    spacingRule: 0,
    spaceBefore: b.kicker ? { v: 0 } : { v: 4 },
    spaceAfter: { v: 6 },
    pageBreakBefore: b.kicker ? 0 : 1,
    keepNext: 1,
    keepLines: 1,
    outlineLevel: 0,
    textStyle: { ...HEAD_FONT, fs: 21.5, bl: 1, cl: { rgb: NAVY } },
  });
  // short accent rule
  p = doc.appendParagraph(' ');
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 0 },
    spaceAfter: { v: 10 },
    borderBottom: { color: { rgb: BRIGHT_TEAL }, width: 2, dashStyle: 1, padding: 1 },
    keepNext: 1,
    textStyle: { ...HEAD_FONT, fs: 1, cl: { rgb: '#FFFFFF' } },
  });
}

function addSection(doc, b) {
  const p = doc.appendParagraph(b.title);
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.22,
    spacingRule: 0,
    spaceBefore: { v: 17 },
    spaceAfter: { v: 7 },
    keepNext: 1,
    keepLines: 1,
    outlineLevel: 1,
    textStyle: { ...TEXT_SECTION },
  });
}

function addSubsection(doc, b) {
  const p = doc.appendParagraph(b.title);
  p.setStyle({
    horizontalAlign: 1,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.35,
    spacingRule: 0,
    spaceBefore: { v: 9 },
    spaceAfter: { v: 3 },
    keepNext: 1,
    keepLines: 1,
    outlineLevel: 2,
    textStyle: { ...TEXT_SUBSECTION },
  });
}

async function addTable(doc, b) {
  // caption
  let p = doc.appendParagraph(b.caption);
  p.setStyle({
    horizontalAlign: 2,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.25,
    spacingRule: 0,
    spaceBefore: { v: 8 },
    spaceAfter: { v: 5 },
    keepNext: 1,
    keepLines: 1,
    textStyle: { ...TEXT_CAPTION },
  });

  const total = b.widths.reduce((a, c) => a + c, 0);
  if (Math.abs(total - 589.6) > 1.0) {
    throw new Error(`table widths sum ${total}, expected 589.6: ${b.caption}`);
  }
  const data = [b.headers, ...b.rows];
  const tbl = doc.insertTableFromData(data, {
    width: total,
    columnWidths: b.widths,
    headerRowCount: 1,
    titleRow: false,
    cellMargin: { top: { v: 5 }, bottom: { v: 5 }, start: { v: 7 }, end: { v: 7 } },
  });
  if (!tbl) throw new Error('table insert failed: ' + b.caption);
  tbl.setTableBorder({ preset: 'all', color: '#CFD9E4', width: 0.75 });
  tbl.setHeaderRowCount(1);
  tbl.pinHeaderRows(1);
  const nrows = data.length;
  const ncols = b.headers.length;
  for (let r = 0; r < nrows; r++) {
    if (r === 0) tbl.setCellBackground({ startRow: 0, endRow: 0, startColumn: 0, endColumn: ncols - 1 }, '#14507A');
    else if (r % 2 === 0) tbl.setCellBackground({ startRow: r, endRow: r, startColumn: 0, endColumn: ncols - 1 }, '#F3F7FA');
  }
  const allParas = doc.getParagraphs();
  for (let r = 0; r < nrows; r++) {
    for (let c = 0; c < ncols; c++) {
      const cr = tbl.getCellContentRange(r, c);
      if (!cr) continue;
      const cellParas = allParas.filter((q) => {
        const info = q.getInfo();
        return info.startOffset >= cr.startOffset && info.startOffset < cr.endOffset;
      });
      for (const cp of cellParas) {
        cp.setStyle({
          horizontalAlign: r === 0 ? 2 : 1,
          indentFirstLine: { v: 0 },
          lineSpacing: 1.28,
          spacingRule: 0,
          spaceBefore: { v: 0 },
          spaceAfter: { v: 0 },
          widowControl: 1,
          keepNext: r < nrows - 1 ? 1 : 0,
          textStyle: {
            ...HEAD_FONT,
            fs: 9.6,
            bl: r === 0 || (c === 0 && r > 0) ? 1 : 0,
            cl: { rgb: r === 0 ? '#FFFFFF' : (c === 0 ? NAVY : BODY) },
          },
        });
      }
    }
  }
  if (b.note) {
    p = doc.appendParagraph(b.note);
    p.setStyle({
      horizontalAlign: 1,
      indentFirstLine: { v: 0 },
      lineSpacing: 1.35,
      spacingRule: 0,
      spaceBefore: { v: 4 },
      spaceAfter: { v: 10 },
      textStyle: { ...TEXT_NOTE },
    });
  }
}

async function pngSize(buf) {
  // PNG signature + IHDR
  if (buf.length > 24 && buf[0] === 0x89 && buf[1] === 0x50) {
    return { width: buf.readUInt32BE(16), height: buf.readUInt32BE(20) };
  }
  // JPEG fallback
  if (buf[0] === 0xff && buf[1] === 0xd8) {
    let i = 2;
    while (i < buf.length) {
      if (buf[i] !== 0xff) { i++; continue; }
      const m = buf[i + 1];
      if (m >= 0xc0 && m <= 0xc3) {
        return { height: buf.readUInt16BE(i + 5), width: buf.readUInt16BE(i + 7) };
      }
      const len = buf.readUInt16BE(i + 2);
      i += 2 + len;
    }
  }
  throw new Error('unsupported image format');
}

async function addFigure(doc, b) {
  const filePath = path.join(ASSET_DIR, b.path);
  const bytes = await fs.readFile(filePath);
  const size = await pngSize(bytes);
  const w = b.width || 580;
  const h = w * size.height / size.width;
  const dataUri = 'data:image/png;base64,' + bytes.toString('base64');
  const anchor = doc.appendParagraph('');
  anchor.setStyle({
    horizontalAlign: 2,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.0,
    spacingRule: 0,
    spaceBefore: { v: 8 },
    spaceAfter: { v: 4 },
    keepNext: 1,
    keepLines: 1,
    textStyle: { ...HEAD_FONT, fs: 1 },
  });
  const start = anchor.getInfo().startOffset;
  const img = await doc.insertImage({
    source: dataUri,
    imageSourceType: 'BASE64',
    width: w,
    height: h,
    wrappingStyle: 'inline',
    textRange: { startOffset: start, endOffset: start, segmentId: '' },
  });
  if (!img) throw new Error('figure insert failed: ' + b.path);
  let p = doc.appendParagraph(b.caption);
  p.setStyle({
    horizontalAlign: 2,
    indentFirstLine: { v: 0 },
    lineSpacing: 1.25,
    spacingRule: 0,
    spaceBefore: { v: 3 },
    spaceAfter: { v: 3 },
    keepNext: b.note ? 1 : 0,
    keepLines: 1,
    textStyle: { ...TEXT_CAPTION },
  });
  if (b.note) {
    p = doc.appendParagraph(b.note);
    p.setStyle({
      horizontalAlign: 2,
      indentFirstLine: { v: 0 },
      lineSpacing: 1.35,
      spacingRule: 0,
      spaceBefore: { v: 0 },
      spaceAfter: { v: 10 },
      textStyle: { ...TEXT_NOTE },
    });
  }
  return { path: b.path, width: w, height: h };
}

export async function buildBlocks(doc, blocks) {
  let chars = 0;
  let images = 0;
  for (const b of blocks) {
    if (b.type === 'chapter') addChapter(doc, b);
    else if (b.type === 'section') addSection(doc, b);
    else if (b.type === 'subsection') addSubsection(doc, b);
    else if (b.type === 'body') {
      addRichBody(doc, b.text, para({}));
      chars += countWords(b.text);
    } else if (b.type === 'ref') {
      addRichBody(doc, b.text, para({
        indentFirstLine: { v: 0 },
        indentStart: { v: 22 },
        hanging: { v: 22 },
        lineSpacing: 1.55,
        spaceAfter: { v: 4 },
        textStyle: { ...TEXT_BODY, fs: 10.6, cl: { rgb: BODY } },
      }));
      chars += countWords(b.text);
    } else if (b.type === 'table') await addTable(doc, b);
    else if (b.type === 'figure') { await addFigure(doc, b); images++; }
    else throw new Error('unknown block type: ' + b.type);
  }
  return { cjkChars: chars, images, paragraphs: doc.getParagraphs().length, tables: doc.getTables().length };
}

export async function removeTrailingEmpty(doc) {
  // not used, reserved for cleanup
  const ps = doc.getParagraphs();
  let removed = 0;
  for (let i = ps.length - 1; i >= 0; i--) {
    if (ps[i].getText().trim() === '' && doc.getParagraphs().length > 1) {
      // only remove trailing after all content; avoid removing intentional spacers
      break;
    }
  }
  return removed;
}
