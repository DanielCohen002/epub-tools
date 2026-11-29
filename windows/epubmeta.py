"""
epubmeta: work out the proper title and author of an e-book. Shared by epub-to-txt and epub2neg.

  1. reads the title, author and ISBN stored in the book (EPUBs directly, other formats through Calibre's ebook-meta),
  2. falls back to the file name ("Author - Title.epub", "Title by Author.epub") when the book's own data is junk,
  3. checks the result against an online lookup and fixes it, e.g. "Lois Bujold" -> "Lois McMaster Bujold".
     The lookup uses Calibre's fetch-ebook-metadata when Calibre is installed, otherwise Open Library.
"""
import difflib
import json
import re
import shutil
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

CALIBRE_DIRS = [r"C:\Program Files\Calibre2", r"C:\Program Files (x86)\Calibre2", "/Applications/calibre.app/Contents/MacOS", "/usr/bin"]
NS = {
    "c": "urn:oasis:names:tc:opendocument:xmlns:container",
    "opf": "http://www.idpf.org/2007/opf",
    "dc": "http://purl.org/dc/elements/1.1/",
}
BOOK_EXTENSIONS = {".epub", ".mobi", ".azw", ".azw3", ".azw4", ".fb2", ".fbz", ".docx", ".rtf", ".odt", ".txt", ".md",
                   ".markdown", ".htm", ".html", ".xhtml", ".lit", ".lrf", ".pdb", ".prc", ".cbz", ".pdf"}


def calibre_tool(name, required=True):
    """Path to one of Calibre's command-line tools. If Calibre is missing: exit with a hint, or return None when not required."""
    found = shutil.which(name)
    if found:
        return found
    for d in CALIBRE_DIRS:
        for ext in ("", ".exe"):
            p = Path(d) / (name + ext)
            if p.exists():
                return str(p)
    if required:
        sys.exit(f"Can't find {name}. Install Calibre (https://calibre-ebook.com) or add it to PATH.")
    return None


# --- reading the book --------------------------------------------------------------------------

def clean(s):
    return re.sub(r"\s+", " ", (s or "")).strip()


def read_metadata(path):
    """(title, [authors], isbn) stored in the book; any of them may be empty. EPUBs are read directly, the rest by Calibre."""
    if path.suffix.lower() == ".epub":
        return read_epub_metadata(path)
    tool = calibre_tool("ebook-meta", required=False)
    if not tool:
        return "", [], ""
    try:
        out = subprocess.run([tool, str(path)], capture_output=True, stdin=subprocess.DEVNULL, text=True, timeout=60,
                             encoding="utf-8", errors="replace").stdout
    except Exception:
        return "", [], ""
    fields = {}
    for line in out.splitlines():
        m = re.match(r"^([A-Za-z()]+(?: [A-Za-z()]+)*)\s+:\s?(.*)$", line)
        if m:
            fields[m.group(1).lower()] = m.group(2).strip()
    title = clean(fields.get("title", ""))
    raw_authors = re.sub(r"\s*\[[^\]]*\]\s*$", "", fields.get("author(s)", ""))   # drop the trailing "[Last, First]" sort name
    authors = [clean(a) for a in raw_authors.split(" & ") if clean(a)]
    m = re.search(r"isbn:(\d{9}[\dXx]|\d{13})", fields.get("identifiers", ""), re.I)
    return title, authors, (m.group(1) if m else "")


def read_epub_metadata(path):
    """(title, [authors], isbn) as stored in the EPUB; any of them may be empty."""
    try:
        with zipfile.ZipFile(path) as z:
            container = ET.fromstring(z.read("META-INF/container.xml"))
            opf_path = container.find(".//c:rootfile", NS).get("full-path")
            opf = ET.fromstring(z.read(opf_path))
    except Exception:
        return "", [], ""
    title = clean(next((e.text for e in opf.iterfind(".//dc:title", NS) if clean(e.text)), ""))
    authors = [clean(e.text) for e in opf.iterfind(".//dc:creator", NS) if clean(e.text)]
    isbn = ""
    for e in opf.iterfind(".//dc:identifier", NS):
        digits = re.sub(r"[^0-9Xx]", "", e.text or "")
        if len(digits) in (10, 13) and ("isbn" in (e.text or "").lower() or len(digits) == 13):
            isbn = digits
            break
    return title, authors, isbn


BAD_AUTHORS = ("unknown", "author", "calibre", "anonymous")
JUNK_TITLE = re.compile(r"^(unknown|untitled|title|book|document|\d+|[a-f0-9-]{20,})$", re.I)


def looks_wrong(title, authors):
    return (not title or JUNK_TITLE.match(title) or title.lower().endswith(tuple(BOOK_EXTENSIONS))
            or not authors or authors[0].lower() in BAD_AUTHORS)


def title_from_filename(path):
    """Best guess from names like 'Author - Title (2011) [retail].epub' or 'The_Title_by_Author.epub'."""
    stem = re.sub(r"-neg$", "", path.stem).replace("_", " ")
    stem = re.sub(r"[\[\(][^\])]*[\]\)]", " ", stem)
    stem = clean(stem)
    m = re.match(r"^(.+?)\s+-\s+(.+)$", stem)
    if m:
        a, b = m.group(1), m.group(2)
        return b, [a]          # "Author - Title" is by far the most common layout
    m = re.match(r"^(.+?)\s+by\s+(.+)$", stem, re.I)
    if m:
        return m.group(1), [m.group(2)]
    return stem, []


def fix_author(name):
    """'Tolkien, J. R. R.' -> 'J. R. R. Tolkien'."""
    name = clean(name)
    if "," in name and name.count(",") == 1:
        last, first = [p.strip() for p in name.split(",")]
        if first and " and " not in name:
            return f"{first} {last}"
    return name


# --- online lookup -----------------------------------------------------------------------------

def calibre_lookup(title, authors, isbn, timeout=60):
    """Ask Calibre's metadata sources (Google Books, Open Library, ...). Returns (title, [authors]) or None."""
    tool = calibre_tool("fetch-ebook-metadata", required=False)
    if not tool:
        return None
    cmd = [tool, "--opf"]
    if isbn:
        cmd += ["-i", isbn]
    if title:
        cmd += ["-t", title]
    if authors:
        cmd += ["-a", " & ".join(authors)]
    if len(cmd) <= 2:
        return None
    try:
        out = subprocess.run(cmd, capture_output=True, stdin=subprocess.DEVNULL, text=True, timeout=timeout, encoding="utf-8", errors="replace").stdout
        opf = ET.fromstring(out[out.index("<"):])
    except Exception:
        return None
    found_title = clean(next((e.text for e in opf.iterfind(".//dc:title", NS) if clean(e.text)), ""))
    found_authors = [clean(e.text) for e in opf.iterfind(".//dc:creator", NS) if clean(e.text)]
    if not found_title or not found_authors:
        return None
    return found_title, found_authors


def _get_json(url, timeout=20):
    req = urllib.request.Request(url, headers={"User-Agent": "epub-tools"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def openlibrary_lookup(title, authors, isbn):
    """Same idea without Calibre: ask Open Library. Returns (title, [authors]) or None."""
    try:
        if isbn:
            data = _get_json("https://openlibrary.org/api/books?" + urllib.parse.urlencode(
                {"bibkeys": "ISBN:" + isbn, "format": "json", "jscmd": "data"}))
            book = data.get("ISBN:" + isbn)
            if book and book.get("title") and book.get("authors"):
                return clean(book["title"]), [clean(a["name"]) for a in book["authors"] if clean(a.get("name"))]
        if not title:
            return None
        query = {"title": title, "limit": "5", "fields": "title,author_name"}
        if authors:
            query["author"] = " ".join(authors)
        for doc in _get_json("https://openlibrary.org/search.json?" + urllib.parse.urlencode(query)).get("docs", []):
            if doc.get("title") and doc.get("author_name"):
                return clean(doc["title"]), [clean(a) for a in doc["author_name"] if clean(a)]
    except Exception:
        pass
    return None


def online_lookup(title, authors, isbn):
    """Look the book up; if the full title finds nothing, retry with just the part before any "+", ":", " - " or bracket
    (so "Neuromancer + some Xtras" still finds "Neuromancer")."""
    short = re.split(r"\s*(?:\+|:|\s-\s|\(|\[)\s*", title or "")[0].strip()
    for t in dict.fromkeys([title, short] if short else [title]):
        found = calibre_lookup(t, authors, isbn) or openlibrary_lookup(t, authors, isbn)
        if found:
            return found
    return None


def similar(a, b):
    norm = lambda s: re.sub(r"[^a-z0-9 ]", "", s.lower())
    return difflib.SequenceMatcher(None, norm(a), norm(b)).ratio()


class busy:
    """Context manager: shows a spinner with elapsed time on a terminal while a slow step runs, then wipes the line."""

    def __init__(self, text):
        self.text = text
        self.tty = sys.stdout.isatty()

    def __enter__(self):
        self.t0 = time.time()
        self.stop = threading.Event()
        if self.tty:
            self.th = threading.Thread(target=self._run, daemon=True)
            self.th.start()
        return self

    def _run(self):
        while True:
            secs = int(time.time() - self.t0)
            spin = "|/-\\"[int((time.time() - self.t0) * 4) % 4]
            print("\r" + f"  {spin} {self.text}  ({secs // 60}:{secs % 60:02d})".ljust(79), end="", flush=True)
            if self.stop.wait(0.25):
                return

    def __exit__(self, *exc):
        if self.tty:
            self.stop.set()
            self.th.join()
            print("\r" + " " * 79 + "\r", end="", flush=True)


# --- putting it together -----------------------------------------------------------------------

def decide(path, use_online, log):
    """Work out the proper (title, [authors]) for the book."""
    with busy("Reading the book's info..."):
        title, authors, isbn = read_metadata(path)
    f_title, f_authors = title_from_filename(path)
    log(f"  in the book : {title or '(no title)'} / {', '.join(authors) or '(no author)'}")
    if not authors and f_authors:
        # TXT, HTML, RTF... usually carry no real metadata (the "title" is just the first line); a file name like
        # "Author - Title.txt" tells more.
        q_title, q_authors = f_title, f_authors
    elif looks_wrong(title, authors):
        # The book's own data is unusable: search with what the file name says, or the half that is fine.
        q_title = title if title and not looks_wrong(title, ["x"]) else f_title
        q_authors = authors if authors and authors[0].lower() not in BAD_AUTHORS else f_authors
    else:
        q_title, q_authors = title, authors
    result = None
    if use_online:
        with busy("Looking the book up online..."):
            result = online_lookup(q_title, q_authors, isbn)
        if result:
            log(f"  online      : {result[0]} / {', '.join(result[1])}")
            # Only believe the lookup when it is clearly the same book (a matching ISBN settles it).
            main = lambda t: t.split(":")[0]
            same = max(similar(main(result[0]), main(q_title)), similar(main(result[0]), main(f_title))) >= 0.6
            if not same and not isbn:
                log("  (online answer doesn't match the book; keeping the book's own data)")
                result = None
    if result:
        final_title, final_authors = result
        base = re.sub(r"\s*[\(\[][^\)\]]*[\)\]]\s*$", "", q_title)     # the book's own title minus a trailing "(2009)"
        if base.lower() == final_title.lower():
            final_title = base                                          # lookups often change the capitals; keep the book's
        if authors and not looks_wrong("x", authors) and len(final_authors) > len(authors)                 and similar(final_authors[0], authors[0]) >= 0.6:
            final_authors = final_authors[:len(authors)]      # a lookup that tacks on co-authors (an anthology edition...)
    else:
        final_title, final_authors = q_title or f_title, q_authors or f_authors
    final_authors = [fix_author(a) for a in final_authors]
    final_title = re.sub(r"\s*[:\-]\s*(a|an|the)\s+(novel|memoir|thriller|mystery|story|stories)$", "", clean(final_title), flags=re.I)
    return clean(final_title), final_authors


def author_string(authors, limit=2):
    if not authors:
        return "Unknown Author"
    if len(authors) > limit:
        return f"{authors[0]} et al."
    return " & ".join(authors)


def safe_name(s, max_len=120):
    s = re.sub(r"\s*:\s+", " - ", s)          # "Title: Subtitle" -> "Title - Subtitle" (a colon isn't allowed in file names)
    s = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "", s)
    s = re.sub(r"\s+", " ", s).strip(" .")
    return s[:max_len].rstrip(" .") or "Book"


def book_file_stem(title, authors):
    """'Author - Title', safe to use as a file name."""
    return safe_name(f"{author_string(authors)} - {title}")


def unique_path(p):
    if not p.exists():
        return p
    n = 2
    while True:
        q = p.with_name(f"{p.stem} ({n}){p.suffix}")
        if not q.exists():
            return q
        n += 1
