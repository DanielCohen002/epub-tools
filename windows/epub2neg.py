#!/usr/bin/env python3
"""
epub2neg: turn e-books (EPUB, MOBI, AZW3, FB2, DOCX, RTF, TXT, HTML, PDF, ...) into negative (white-on-black) PDFs named "Title - Author.pdf".

For each book it
  1. reads the title and author stored in the book,
  2. checks them against an online lookup (Calibre's fetch-ebook-metadata when installed, else Open Library) and fixes
     them when the book's own data is missing or wrong,
  3. converts the book to PDF with Calibre,
  4. inverts every page into a negative, keeping the text selectable (a "Difference" blend of white over the page),
  5. saves it as "Title - Author.pdf" and writes the proper title/author into the PDF's own properties.

Needs: Python 3.9+, `pip install pypdf`, and Calibre (ebook-convert, fetch-ebook-metadata).
"""
import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

import updater
from epubmeta import BOOK_EXTENSIONS, author_string, calibre_tool, clean, decide, safe_name, unique_path


# --- PDF ---------------------------------------------------------------------------------------

class Progress:
    """One-line progress bar for a single book: [#######-------]  52%  Converting. Overall position is shown by [n/N].
    On a terminal a spinner and elapsed time keep ticking, so a slow Calibre step doesn't look frozen."""

    def __init__(self, width=30):
        self.width = width
        self.pct, self.label = 0, ""
        self.last = (-1, "")
        self.tty = sys.stdout.isatty()
        self.t0 = time.time()
        self.lock = threading.Lock()
        self.stop_evt = threading.Event()
        self.ticker = None
        if self.tty:
            self.ticker = threading.Thread(target=self._tick, daemon=True)
            self.ticker.start()

    def _draw(self):
        filled = self.width * self.pct // 100
        spin = "|/-\\"[int((time.time() - self.t0) * 4) % 4]
        secs = int(time.time() - self.t0)
        line = f"  [{'#' * filled}{'-' * (self.width - filled)}] {self.pct:3d}%  {spin} {self.label}  ({secs // 60}:{secs % 60:02d})"
        print("\r" + line.ljust(79)[:79], end="", flush=True)

    def _tick(self):
        while not self.stop_evt.wait(0.25):
            with self.lock:
                self._draw()

    def update(self, pct, label=""):
        pct = max(0, min(100, int(pct)))
        with self.lock:
            self.pct, self.label = pct, label
            if self.tty:
                self._draw()
                return
            if (pct, label) == self.last:
                return
            self.last = (pct, label)
            stage = re.sub(r"\d+/\d+", "", label)      # "Inverting page 5/166" -> one stage
            if pct == 100 or stage != getattr(self, "_shown", None):
                filled = self.width * pct // 100
                print(f"  [{'#' * filled}{'-' * (self.width - filled)}] {pct:3d}%  {label}", flush=True)   # piped/logged: one line per stage
                self._shown = stage

    def done(self):
        self.stop_evt.set()
        if self.ticker:
            self.ticker.join()
        if self.tty:
            print()


def convert_to_pdf(epub, out_pdf, title, authors, paper, margin, font_size, on_progress=None):
    cmd = [calibre_tool("ebook-convert"), str(epub), str(out_pdf),
           "--title", title, "--authors", " & ".join(authors) if authors else "Unknown",
           "--paper-size", paper,
           "--pdf-page-margin-left", str(margin), "--pdf-page-margin-right", str(margin),
           "--pdf-page-margin-top", str(margin), "--pdf-page-margin-bottom", str(margin),
           "--pdf-default-font-size", str(font_size), "--pdf-mono-font-size", str(max(font_size - 2, 8)),
           "--pdf-add-toc"]
    # Calibre prints lines like "34% Converting input to HTML..." as it goes; stream them to drive the bar.
    p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL, text=True,
                         encoding="utf-8", errors="replace")
    tail = []
    for line in p.stdout:
        tail = (tail + [line])[-40:]
        m = re.match(r"^\s*(\d{1,3})%\s*(.*)$", line)
        if m and on_progress:
            on_progress(int(m.group(1)), clean(m.group(2))[:40])
    p.wait()
    if p.returncode != 0 or not Path(out_pdf).exists():
        raise RuntimeError("Calibre could not convert this book:\n" + "".join(tail)[-1500:])


def make_negative(src_pdf, dst_pdf, title, author, on_progress=None):
    """Invert every page. A white rectangle in 'Difference' blend mode over the page gives |page - white| = the negative,
    and unlike rendering to pictures it keeps the text selectable, searchable and sharp."""
    from pypdf import PdfReader, PdfWriter
    from pypdf.generic import DecodedStreamObject, DictionaryObject, NameObject

    reader = PdfReader(str(src_pdf))
    writer = PdfWriter(clone_from=reader)
    total = len(writer.pages)
    for i, page in enumerate(writer.pages):
        if on_progress:
            on_progress(i, total)
        box = page.mediabox
        x0, y0, x1, y1 = (float(box.left), float(box.bottom), float(box.right), float(box.top))
        rect = f"{x0} {y0} {x1 - x0} {y1 - y0} re f"
        original = page.get_contents()
        data = original.get_data() if original is not None else b""
        # white paper first (so unpainted areas invert too), the page itself, then the inverting layer on top
        new = (f"q 1 1 1 rg {rect} Q\nq\n".encode() + data + f"\nQ\nq /LFNeg gs 1 1 1 rg {rect} Q\n".encode())
        stream = DecodedStreamObject()
        stream.set_data(new)
        page[NameObject("/Contents")] = writer._add_object(stream)
        page.compress_content_streams()          # the rewritten stream is uncompressed otherwise, which bloats the file
        resources = page.get("/Resources")
        resources = resources.get_object() if resources is not None else DictionaryObject()
        gs = resources.get("/ExtGState")
        gs = gs.get_object() if gs is not None else DictionaryObject()
        gs[NameObject("/LFNeg")] = DictionaryObject({NameObject("/Type"): NameObject("/ExtGState"), NameObject("/BM"): NameObject("/Difference")})
        resources[NameObject("/ExtGState")] = gs
        page[NameObject("/Resources")] = resources
    if on_progress:
        on_progress(total, total)
    writer.add_metadata({"/Title": title, "/Author": author})
    try:
        writer.compress_identical_objects(remove_duplicates=True, remove_unreferenced=True)
    except TypeError:                           # older pypdf
        writer.compress_identical_objects(remove_identicals=True, remove_orphans=True)
    with open(dst_pdf, "wb") as f:
        writer.write(f)


# --- driver ------------------------------------------------------------------------------------

def process(epub, outdir, args):
    log = print
    print(f"\n{epub.name}")
    title, authors = decide(epub, not args.offline, log)
    author = author_string(authors)
    name = safe_name(f"{title} - {author}") + ("" if args.positive else "-neg") + ".pdf"
    print(f"  -> {name}")
    if args.dry_run:
        return
    outdir.mkdir(parents=True, exist_ok=True)
    final = unique_path(outdir / name)
    bar = Progress()
    is_pdf = epub.suffix.lower() == ".pdf"
    # share of the bar: converting 0-80% (or nothing for a PDF), inverting the rest
    conv_end = 0 if is_pdf else (100 if args.positive else 80)
    bar.update(0, "Starting")
    try:
        with tempfile.TemporaryDirectory() as tmp:
            raw = Path(tmp) / "raw.pdf"
            if is_pdf:
                shutil.copyfile(epub, raw)          # already a PDF: no conversion, just the inversion
            else:
                convert_to_pdf(epub, raw, title, authors, args.paper, args.margin, args.font_size,
                               on_progress=lambda pct, label: bar.update(pct * conv_end // 100, label or "Converting"))
            if args.positive:
                shutil.copyfile(raw, final)
            else:
                start = conv_end
                make_negative(raw, final, title, author,
                              on_progress=lambda i, n: bar.update(start + (100 - start) * i // max(n, 1), f"Inverting page {min(i + 1, n)}/{n}" if i < n else "Saving"))
        bar.update(100, "Done")
    finally:
        bar.done()
    print(f"  saved {final}")
    if args.move_original:
        target = unique_path(epub.with_name(safe_name(f"{title} - {author}") + epub.suffix))
        epub.rename(target)
        print(f"  renamed the original to {target.name}")


def is_book(f):
    """A book file we can convert; our own earlier output (…-neg.pdf) is skipped so reruns don't convert it again."""
    return f.is_file() and f.suffix.lower() in BOOK_EXTENSIONS and not re.search(r"-neg( \(\d+\))?$", f.stem, re.I)


def main():
    ap = argparse.ArgumentParser(description="e-book -> negative PDF named 'Title - Author-neg.pdf'")
    ap.add_argument("inputs", nargs="*", help="book files or folders containing books")
    ap.add_argument("-o", "--out", help="output folder (default: an 'outputs' folder next to each book)")
    ap.add_argument("--offline", action="store_true", help="don't look titles up online; use the book and its file name only")
    ap.add_argument("--dry-run", action="store_true", help="only show the title, author and file name that would be used")
    ap.add_argument("--positive", action="store_true", help="skip the inversion (normal black-on-white PDF)")
    ap.add_argument("--rename-original", "--rename-epub", dest="move_original", action="store_true", help="also rename the original book file to 'Title - Author.ext'")
    ap.add_argument("--paper", default="a5", help="paper size: a5 (default, handy on phones), a4, letter, ...")
    ap.add_argument("--margin", type=int, default=36, help="page margin in points (default 36)")
    ap.add_argument("--font-size", type=int, default=13, help="body font size in points (default 13)")
    ap.add_argument("--update", action="store_true", help="check GitHub for a newer version and install it")
    ap.add_argument("--version", action="version", version=f"epub2neg {updater.VERSION}")
    args = ap.parse_args()
    updater.cleanup_old()
    print(f"epub2neg {updater.VERSION}")
    if args.update:
        updater.update_now("epub2neg.exe")
        pause_if_needed()
        sys.exit(0)
    if not args.inputs:
        try:
            args.inputs = list(updater.start_window("EPUB to negative PDF", "epub2neg.exe", "Select books",
                                                    [("Books", " ".join("*" + e for e in sorted(BOOK_EXTENSIONS))), ("All files", "*.*")]))
        except Exception:
            args.inputs = []
    if not args.inputs:
        print("epub2neg turns e-books into negative PDFs named 'Title - Author-neg.pdf'.")
        target = "epub2neg.exe" if getattr(sys, "frozen", False) else "epub2neg.py"
        print(f"\nDrag book files (EPUB, MOBI, AZW3, FB2, DOCX, RTF, TXT, HTML, PDF...) and/or folders onto {target} (or its icon) to convert them.")
        print("The PDFs are saved in an 'outputs' folder next to each book.")
        pause_if_needed()
        sys.exit(0)

    books = []
    for item in args.inputs:
        p = Path(item)
        if p.is_dir():
            books += sorted(f for f in p.rglob("*") if is_book(f))
        elif p.exists() and p.suffix.lower() in BOOK_EXTENSIONS:
            books.append(p)
        else:
            print(f"skipping {item} (not a supported book format)")
    if not books:
        print("No books found.")
        pause_if_needed()
        sys.exit(1)
    failed = 0
    for n, b in enumerate(books, 1):
        print(f"\n[{n}/{len(books)}]", end="")
        try:
            process(b, Path(args.out) if args.out else b.parent / "outputs", args)
        except Exception as e:
            failed += 1
            print(f"  FAILED: {e}")
    print(f"\nDone: {len(books) - failed} converted" + (f", {failed} failed" if failed else "") + ".")
    pause_if_needed()
    sys.exit(1 if failed else 0)


def owns_console():
    """True on Windows when this process got its own console window (double-click or drag-and-drop onto the .py),
    False when it runs inside an existing terminal."""
    if os.name != "nt":
        return False
    try:
        import ctypes
        buf = (ctypes.c_uint * 4)()
        return ctypes.windll.kernel32.GetConsoleProcessList(buf, 4) <= 2
    except Exception:
        return False


def pause_if_needed():
    """When run by dropping files on the .exe the window would vanish at once; wait so the result can be read."""
    if getattr(sys, "frozen", False) or owns_console():
        try:
            input("\nPress Enter to close...")
        except EOFError:
            pass


if __name__ == "__main__":
    main()
