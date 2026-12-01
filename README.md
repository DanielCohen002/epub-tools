<h1 align="center">EPUB Tools</h1>

Small tools for e-books. Each one names the result `Title - Author`, using the proper title and author even when the EPUB's own data is wrong
(`Lois Bujold` becomes `Lois McMaster Bujold`, `Neuromancer + some Xtras` becomes `Neuromancer`).

| Tool | What it does | Where |
| --- | --- | --- |
| **EPUB to TXT** (web) | Converts EPUBs to plain text with a chapter break (form feed) at each real heading. Works on phones, with a *Download all* button that zips everything. | https://danielcohen002.github.io/epub-tools/ |
| **epub-to-txt.exe** | The same conversion for Windows: drop `.epub` files or folders on it, or double-click to pick files. | [Releases](https://github.com/DanielCohen002/epub-tools/releases/latest) |
| **epub2neg.exe** | Turns e-books (EPUB, MOBI, AZW3, FB2, DOCX, RTF, TXT, HTML, PDF...) into **negative PDFs** (white text on black, easy on the eyes at night), with selectable text. Needs [Calibre](https://calibre-ebook.com). | [Releases](https://github.com/DanielCohen002/epub-tools/releases/latest) |

| **EPUB Tools** (Android) | Both converters on your phone, no Calibre needed: EPUB to TXT, and EPUB, TXT or PDF to negative PDF (cover and images included, text stays selectable). Share a book to it or pick files; results go to `Downloads/EPUB Tools`. | [Releases](https://github.com/DanielCohen002/epub-tools/releases/latest) (APK), source in `android/` |

### [Download the latest Windows exes](https://github.com/DanielCohen002/epub-tools/releases/latest)

Open an exe without dragging files onto it and a small window offers **Select files...** and **Update** (or run it with `--update`); the Android app has an **Update** button too. All of them check GitHub for a newer release.

No installer and no Python needed. Windows may show a SmartScreen warning because the apps are unsigned (More info, then Run anyway).

## How the name is found

1. Read the title, author and ISBN stored in the book.
2. If they are missing or junk (`Unknown`, a file name, a hash), use the file name instead (`Author - Title.epub`, `Title by Author.epub`).
3. Look the book up online and fix the title and author. The desktop tools use Calibre's `fetch-ebook-metadata` when Calibre is installed and Open Library otherwise; the web page uses Open Library. A lookup answer is only trusted when it clearly matches the book.

Your books are never uploaded. Only the title and author (or ISBN) go to the lookup service. The web page has a checkbox to turn the lookup off, and the exes take `--offline`.

## Desktop use

```
epub-to-txt.exe book.epub "D:\Books"      # -> "Title - Author.txt" next to each book
epub-to-txt.exe --offline book.epub       # no online lookup

epub2neg.exe book.epub                    # -> outputs\Title - Author-neg.pdf next to the book
epub2neg.exe D:\Books -o D:\PDFs          # every book in a folder
epub2neg.exe book.epub --dry-run          # just show the name it would use
```

epub2neg also takes `--offline`, `--positive` (normal black-on-white), `--rename-original`, `--paper a4|letter|...` (default `a5`, handy on phones), `--margin 36` and `--font-size 13`.
Drop any number of files and folders on either exe, or double-click for instructions (epub-to-txt opens a file picker).

## Layout

```
docs/index.html           the web converter (GitHub Pages serves docs/)
windows/epubmeta.py       shared "proper title and author" logic
windows/epub_to_txt.py    epub-to-txt
windows/epub2neg.py       epub2neg
android/                  the Android app (Kotlin, Jetpack Compose)
.github/workflows/        builds the exes and attaches them to a release when a v* tag is pushed
```

## Build

```
pip install -r windows/requirements.txt
pyinstaller --onefile --name epub-to-txt windows/epub_to_txt.py
pyinstaller --onefile --name epub2neg windows/epub2neg.py
```

Or run the scripts directly with Python 3.9+ (`pip install pypdf` is only needed for epub2neg).

## Code signing

See [CODE_SIGNING_POLICY.md](CODE_SIGNING_POLICY.md).

## License

GNU General Public License v3.0 (see [LICENSE](LICENSE)).
