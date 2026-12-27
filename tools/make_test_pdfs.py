"""Generates the PDFs used by the speed test into test-pdfs/. Usage: python tools/make_test_pdfs.py"""
import os, random
from concurrent.futures import ProcessPoolExecutor
import pymupdf

OUT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "test-pdfs")
WORDS = "speed page render scroll zoom search select paper engine phone light quick brown fox invoice total report".split()


def text_page(doc, rng, n):
    page = doc.new_page()
    page.insert_text((50, 50), f"Page {n + 1}", fontsize=18)
    lines = [" ".join(rng.choice(WORDS) for _ in range(12)) for _ in range(48)]
    page.insert_text((50, 80), lines, fontsize=10)


def text(name, pages, **save):
    rng, doc = random.Random(1), pymupdf.open()
    for n in range(pages):
        text_page(doc, rng, n)
    doc.save(os.path.join(OUT, name), deflate=True, **save)


def scan(name, pages, w, h):
    rng, doc = random.Random(2), pymupdf.open()
    for _ in range(pages):
        # Upscaled noise: compresses like a photographed page, unique per page.
        small = pymupdf.Pixmap(pymupdf.csRGB, w // 4, h // 4, rng.randbytes((w // 4) * (h // 4) * 3), False)
        jpg = pymupdf.Pixmap(small, w, h).tobytes("jpeg", jpg_quality=80)
        page = doc.new_page()
        page.insert_image(page.rect, stream=jpg)
    doc.save(os.path.join(OUT, name))


def vector(name, shapes):
    rng, doc = random.Random(3), pymupdf.open()
    page = doc.new_page()
    s = page.new_shape()
    for _ in range(shapes):
        x, y = rng.uniform(0, 595), rng.uniform(0, 842)
        s.draw_bezier((x, y), (x + rng.uniform(-40, 40), y + 20), (x + 30, y - 20), (x + rng.uniform(-60, 60), y + 9))
        s.finish(color=(rng.random(), rng.random(), rng.random()), width=0.4)
    s.commit()
    doc.save(os.path.join(OUT, name), deflate=True)


def broken(name):
    with open(os.path.join(OUT, name), "wb") as f:
        f.write(b"%PDF-1.7\n" + random.Random(4).randbytes(4096))


JOBS = [
    (text, ("small.pdf", 10), {}),
    (text, ("long.pdf", 2000), {}),
    (text, ("password.pdf", 5), dict(encryption=pymupdf.PDF_ENCRYPT_AES_256, user_pw="test", owner_pw="owner")),
    (scan, ("scan.pdf", 60, 2480, 3508), {}),
    (vector, ("vector.pdf", 30000), {}),
    (broken, ("broken.pdf",), {}),
]

if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    with ProcessPoolExecutor(4) as pool:
        todo = [j for j in JOBS if not os.path.exists(os.path.join(OUT, j[1][0]))]
        for job in [pool.submit(f, *a, **k) for f, a, k in todo]:
            job.result()
    for f in sorted(os.listdir(OUT)):
        print(f"{f:14} {os.path.getsize(os.path.join(OUT, f)) / 1e6:8.2f} MB")
