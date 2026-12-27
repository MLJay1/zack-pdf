"""Makes PDFs with different internal structures into app/build/parser-pdfs for PdfFileTest."""
import os, subprocess
import pymupdf

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "app", "build", "parser-pdfs")
os.makedirs(OUT, exist_ok=True)
path = lambda name: os.path.join(OUT, name + ".pdf")

doc = pymupdf.open()
for n in range(12):
    page = doc.new_page(width=595 if n % 2 else 842, height=842 if n % 2 else 595)
    page.insert_text((50, 80), f"Marker-{n + 1}", fontsize=24)
    if n == 3:
        pix = pymupdf.Pixmap(pymupdf.csRGB, 64, 64, os.urandom(64 * 64 * 3), False)
        page.insert_image(pymupdf.Rect(50, 100, 200, 250), stream=pix.tobytes("png"))
    if n == 4:
        page.set_rotation(90)
    if n in (1, 5):
        w = pymupdf.Widget()
        w.field_name, w.field_type, w.field_value = f"field{n}", pymupdf.PDF_WIDGET_TYPE_TEXT, f"value{n}"
        w.rect = pymupdf.Rect(50, 300, 250, 330)
        page.add_widget(w)
for n in (0, 1):
    doc[n].insert_link({"kind": pymupdf.LINK_GOTO, "page": n + 6, "from": pymupdf.Rect(50, 60, 200, 90), "to": pymupdf.Point(0, 0)})
doc[2].add_highlight_annot(pymupdf.Rect(50, 60, 200, 90))
doc.set_toc([[1, "Intro (one)", 1], [2, "Größe \u4e2d\u6587 – test", 3], [3, "Deep \\ slash", 4], [1, "End", 12]])
doc.save(path("plain"))
qpdf = lambda *a: subprocess.run(["qpdf", *a], check=True)
qpdf("--object-streams=generate", path("plain"), path("objstm"))
qpdf("--linearize", path("plain"), path("linear"))
qpdf("--linearize", "--object-streams=generate", path("plain"), path("linear_objstm"))
qpdf("--encrypt", "u", "o", "256", "--", path("plain"), path("protected"))
data = open(path("plain"), "rb").read()
open(path("junk_before"), "wb").write(b"junk line\n" * 3 + data)
open(path("broken_index"), "wb").write(data[: data.rfind(b"startxref")] + b"startxref\n12345\n%%EOF")
data = open(path("objstm"), "rb").read()
open(path("broken_objstm"), "wb").write(data[: data.rfind(b"startxref")] + b"startxref\n7\n%%EOF")
import shutil
shutil.copy(path("objstm"), path("updated"))
d = pymupdf.open(path("updated")); d[7].insert_text((50, 200), "Added-later"); d.saveIncr(); d.close()
print(sorted(os.listdir(OUT)))
