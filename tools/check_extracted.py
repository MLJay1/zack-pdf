"""Checks what PdfFileTest extracted (pages 2, 4, 5, 8) with qpdf and by comparing the drawn pages."""
import os, subprocess, sys
import pymupdf

DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "app", "build", "parser-pdfs")
bad = 0
for name in sorted(os.listdir(os.path.join(DIR, "out"))):
    out = os.path.join(DIR, "out", name)
    q = subprocess.run(["qpdf", "--check", out], capture_output=True, text=True)
    a, b = pymupdf.open(os.path.join(DIR, name)), pymupdf.open(out)
    same = all(a[s].get_pixmap(dpi=60).samples == b[d].get_pixmap(dpi=60).samples and a[s].get_text() == b[d].get_text() for d, s in enumerate((1, 3, 4, 7)))
    leak = [n for n in (1, 3, 6, 12) if any(f"Marker-{n}\n" in p.get_text() for p in b)]
    fields = [w.field_name + "=" + w.field_value for p in b for w in p.widgets()]
    ok = q.returncode == 0 and same and not leak and fields == ["field1=value1"] and b.page_count == 4
    bad += not ok
    print(f"{'ok ' if ok else 'BAD'} {name:20} qpdf={q.returncode} same={same} fields={fields} size={os.path.getsize(out)}/{os.path.getsize(os.path.join(DIR, name))}", "" if q.returncode == 0 else q.stdout[-300:] + q.stderr[-300:])
sys.exit(bad)
