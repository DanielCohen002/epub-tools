#!/usr/bin/env python3
"""
epub-to-txt: turn EPUBs into plain .txt files named "Title - Author.txt", with a form feed (page break) inserted at each real chapter heading.

Drag .epub files or folders onto the exe, or double-click it to pick files. The .txt is saved next to each .epub.
The title and author come from the book, checked against an online lookup (Calibre if installed, otherwise Open Library);
pass --offline to skip the lookup and use only the book and its file name.
"""
import argparse
import posixpath
import sys
import zipfile
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import unquote
import re
import xml.etree.ElementTree as ET

from epubmeta import NS, book_file_stem, decide
import updater

HEADING_TAGS = {"h1", "h2", "h3"}
SKIP_TAGS = {"script", "style", "head"}
BLOCK_TAGS = {"p", "div", "li", "tr", "blockquote", "br"}


class TextExtractor(HTMLParser):
    """Plain text of one XHTML file, plus the offsets in that text where h1-h3 headings start."""

    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.chunks, self.heading_offsets = [], []
        self.length, self.at_line_start, self.skip_depth = 0, True, 0

    def emit(self, text):
        if text:
            self.chunks.append(text)
            self.length += len(text)
            self.at_line_start = text.endswith("\n")

    def break_paragraph(self):
        if not self.at_line_start:
            self.emit("\n\n")

    def handle_starttag(self, tag, attrs):
        if tag in SKIP_TAGS:
            self.skip_depth += 1
        elif not self.skip_depth:
            if tag in HEADING_TAGS:
                self.break_paragraph()
                self.heading_offsets.append(self.length)
            elif tag in BLOCK_TAGS:
                self.break_paragraph()
        if tag == "br":
            self.break_paragraph()

    def handle_startendtag(self, tag, attrs):      # <br/>, <p/>
        if tag not in SKIP_TAGS:
            self.handle_starttag(tag, attrs)

    def handle_endtag(self, tag):
        if tag in SKIP_TAGS:
            self.skip_depth = max(0, self.skip_depth - 1)
        elif not self.skip_depth and (tag in HEADING_TAGS or tag in BLOCK_TAGS):
            self.break_paragraph()

    def handle_data(self, data):
        if self.skip_depth:
            return
        text = re.sub(r"[ \t\r\f\v]+", " ", data)
        if not text.strip():
            return
        if self.at_line_start:
            text = text.lstrip(" ")
        self.emit(text)

    def result(self):
        text = "".join(self.chunks)
        lead = len(text) - len(text.lstrip())
        return text.strip(), [max(0, o - lead) for o in self.heading_offsets]


def extract_chapter_aware_text(html):
    p = TextExtractor()
    p.feed(html)
    p.close()
    return p.result()


def epub_to_txt(path):
    with zipfile.ZipFile(path) as z:
        container = ET.fromstring(z.read("META-INF/container.xml"))
        root = container.find(".//c:rootfile", NS)
        if root is None:
            raise ValueError("Could not find the EPUB's content file (missing container.xml rootfile).")
        opf_path = root.get("full-path")
        opf_dir = posixpath.dirname(opf_path)
        opf = ET.fromstring(z.read(opf_path))
        manifest = {i.get("id"): unquote(i.get("href")) for i in opf.iterfind(".//opf:item", NS)}
        spine = []
        for ref in opf.iterfind(".//opf:itemref", NS):
            href = manifest.get(ref.get("idref"))
            if href:
                spine.append(posixpath.normpath(posixpath.join(opf_dir, href)))
        if not spine:
            raise ValueError("Could not find any readable content in this EPUB.")
        file_texts, file_offsets = [], []
        for name in spine:
            try:
                data = z.read(name)
            except KeyError:
                continue
            text, offsets = extract_chapter_aware_text(data.decode("utf-8", errors="replace"))
            if text:
                file_texts.append(text)
                file_offsets.append(offsets)
    if not file_texts:
        raise ValueError("Could not extract any text from this EPUB.")

    pieces = []
    if sum(len(o) for o in file_offsets) >= 2:
        # chapter break before every heading except the very first one
        first = True
        for text, offsets in zip(file_texts, file_offsets):
            cursor = 0
            for off in offsets:
                if first:
                    first = False
                    continue
                pieces += [text[cursor:off], "\f"]
                cursor = off
            pieces += [text[cursor:], "\n\n"]
    else:
        for i, text in enumerate(file_texts):
            if i:
                pieces.append("\f")
            pieces += [text, "\n\n"]
    return "".join(pieces).strip() + "\n"


def collect(items):
    books = []
    for item in items:
        p = Path(item)
        if p.is_dir():
            books += sorted(p.rglob("*.epub"))
        elif p.suffix.lower() == ".epub" and p.exists():
            books.append(p)
        else:
            print(f"skipping {item} (not an .epub)")
    return books


def pause_if_needed():
    """When run by dropping files on the .exe the window would vanish at once; wait so the result can be read."""
    if getattr(sys, "frozen", False):
        try:
            input("\nPress Enter to close...")
        except EOFError:
            pass


def main():
    ap = argparse.ArgumentParser(description="EPUB -> 'Title - Author.txt', chapter-marked")
    ap.add_argument("inputs", nargs="*", help=".epub files or folders containing them (none: pick files in a window)")
    ap.add_argument("--offline", action="store_true", help="don't look titles up online; use the book and its file name only")
    ap.add_argument("--update", action="store_true", help="check GitHub for a newer version and install it")
    ap.add_argument("--version", action="version", version=f"epub-to-txt {updater.VERSION}")
    args = ap.parse_args()
    updater.cleanup_old()
    print(f"epub-to-txt {updater.VERSION}")
    if args.update:
        updater.update_now("epub-to-txt.exe")
        pause_if_needed()
        sys.exit(0)
    items = args.inputs
    if not items:
        try:
            items = updater.start_window("EPUB to TXT", "epub-to-txt.exe", "Select EPUB files", [("EPUB", "*.epub")])
        except Exception:
            items = []
    books = collect(items)
    if not books:
        print("No EPUB files given. Drag .epub files or folders onto this program, or double-click it to pick files.")
        pause_if_needed()
        sys.exit(1)
    failed = 0
    for n, book in enumerate(books, 1):
        print(f"\n[{n}/{len(books)}] {book.name}")
        try:
            title, authors = decide(book, not args.offline, print)
            out = book.with_name(book_file_stem(title, authors) + ".txt")
            out.write_text(epub_to_txt(book), encoding="utf-8", newline="\n")
            print(f"  saved {out.name}")
        except Exception as e:
            failed += 1
            print(f"  FAILED: {e}")
    print(f"\nDone: {len(books) - failed}/{len(books)} converted (.txt saved next to each .epub).")
    pause_if_needed()
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
