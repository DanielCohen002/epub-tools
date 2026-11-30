# Code signing policy

The Windows programs in this repository (`epub-to-txt.exe`, `epub2neg.exe`) are built from the source in this repository by GitHub Actions, and are intended to be signed through SignPath.io.

Free code signing provided by [SignPath.io](https://signpath.io), certificate by [SignPath Foundation](https://signpath.org).

## Roles

| Role | Who |
| --- | --- |
| Author, reviewer and approver of signing requests | [DanielCohen002](https://github.com/DanielCohen002) |

Only builds made by the GitHub Actions workflow in `.github/workflows/` from a `v*` tag of this repository are submitted for signing. Nothing is built or signed from a developer's PC.

## Privacy

These programs do not collect or send any personal data. Your books are never uploaded. The only network request is an optional lookup of a book's title and author (or ISBN) on [Open Library](https://openlibrary.org) to fix the file name; it can be turned off (the web page has a checkbox, the exes take `--offline`).

## The Android app

The Android app is not signed through SignPath. It is signed with the project's own Android key and attached to each release.
