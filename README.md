<img src="assets/icon.svg" width="72" height="72" alt="">

# Zack PDF

A small, very fast PDF viewer for Android 12 and newer. It opens PDFs from any app and can be set as the default PDF app.

<p>
  <img src="assets/screenshots/recent.png" width="200" alt="Recent files on the start screen">
  <img src="assets/screenshots/contents.png" width="200" alt="Table of contents">
  <img src="assets/screenshots/dark-pages.png" width="200" alt="Dark pages">
  <img src="assets/screenshots/pages.png" width="200" alt="Share or save only certain pages">
  <img src="assets/screenshots/settings.png" width="200" alt="Settings">
</p>

## Features

- Continuous scrolling, zoom, text search, text selection and links
- Remembers the last page of every file
- Recent files on the start screen
- Go to page: tap the file name or page number
- Fullscreen: tap the page
- Table of contents, if the PDF has one
- Dark pages
- Share or save only certain pages, such as `1-3, 5`
- Share, print, save a copy, open with another app
- Password-protected files
- Settings for language (English or German), light or dark theme, dark pages, keeping the screen on and recent files

No ads, no tracking, and no internet permission.

## Speed

Cold start on a Fairphone 4, until the page is visible (median of 4 runs):

| File | First open | Opened again |
|---|---|---|
| 10 pages of text | 0.19 s | 0.18 s |
| 2,000 pages of text | 0.18 s | 0.18 s |
| 60-page scan, 253 MB | 0.54 s | 0.17 s |
| One very complex drawing | 1.21 s | 0.18 s |

## Install

[<img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" height="54" alt="Get it on Obtainium">](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/MLJay1/zack-pdf)

[Obtainium](https://obtainium.imranr.dev) installs the app from this page and keeps it up to date. Tap the badge on your phone, or add `https://github.com/MLJay1/zack-pdf` in Obtainium.

You can also download the APK from the [latest release](https://github.com/MLJay1/zack-pdf/releases/latest) and install it yourself.

To make it the default, open a PDF from any app and choose Zack PDF and "Always".

Every release is signed with the same key. Its SHA-256 fingerprint is:

```
45981e5aee30dcf43f31244007fabbb75b7aa90f624d6c71e3d328b527d1c615
```

## Build

You need JDK 21 and the Android SDK (platform 37). Point `JAVA_HOME` and `ANDROID_HOME` at them, then run:

```
./gradlew :app:assembleRelease
```

The app ends up in `app/build/outputs/apk/release/`. It is signed with your local debug key, so it does not install over a published version; uninstall that one first.

On Windows, `dev.ps1` builds, installs and opens the app in one go. It expects the JDK and SDK in `%LOCALAPPDATA%\Android\jdk-21` and `%LOCALAPPDATA%\Android\Sdk`, and only installs on a Fairphone 4 or an emulator; change the device check in the script for other phones.

```
.\dev.ps1                          # phone, over USB or wireless debugging
.\dev.ps1 -Pdf small.pdf           # and open a file from test-pdfs
.\dev.ps1 -Emulator
.\dev.ps1 -Pair 192.168.1.5:37123  # pair a phone once for wireless debugging
```

### Publish a version

Raise `versionCode` and `versionName` in `app/build.gradle.kts`, commit and push, then run:

```
.\release.ps1 -Notes "What is new"
```

It runs the tests, builds the app, checks the signing key and creates the GitHub release that Obtainium picks up. `-Check` does everything except publishing. This needs the release key in `~/.android` and the [GitHub command line tool](https://cli.github.com).

## Test

The test files are generated, which needs Python with [PyMuPDF](https://pypi.org/project/PyMuPDF/), and [qpdf](https://qpdf.org).

```
python tools/make_parser_pdfs.py
./gradlew :app:testDebugUnitTest
python tools/check_extracted.py    # checks the pages the tests have taken out

python tools/make_test_pdfs.py     # files for the speed test, about 260 MB
python tools/bench.py <device>     # opening and scrolling
python tools/bench.py <device> jumps
python tools/bench.py <device> cost
```

## How it works

Page layout, zoom, search and selection come from Google's [Jetpack PDF viewer](https://developer.android.com/jetpack/androidx/releases/pdf). These parts are our own:

| File | What it does |
|---|---|
| `FirstPage.kt` | Shows the first page while the full viewer is still starting |
| `PageRenders.kt` | Decides which page is drawn next, skips pages scrolled past, and keeps finished ones |
| `FastPdfLoader.kt` | Connects the two to the Jetpack viewer |
| `PdfFile.kt` | Reads page sizes and the table of contents, and copies single pages into a new PDF |
| `RecentFiles.kt` | The start screen |

What the app stores stays in its private cache, where Android may clear it at any time: drawn pages of slow files (up to 100 MB) and copies of recent files that other apps only lend for a moment (up to 25 MB each, 100 MB in total). Drawn pages of password-protected files are never stored.

## License

[MIT](LICENSE)
