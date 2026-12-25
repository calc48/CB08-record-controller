import sys
sys.path.insert(0, r'D:\project\dsh\report-assets\pylibs')
from pypdf import PdfReader
r=PdfReader(r'D:\project\dsh\report-assets\draft-word.pdf')
for i,p in enumerate(r.pages,1):
    t=(p.extract_text() or '').replace('\n',' ')
    print(f'{i:02d} chars={len(t):4d} :: {t[:70]}')
