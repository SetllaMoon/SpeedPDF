# SpeedPDF

An Android PDF reader built around two things: find-in-document that answers while you're
still typing, and a single continuous scroll from page one to the end.

## Getting an APK

**No local setup (fastest).** Push this folder to a GitHub repo. The included workflow at
`.github/workflows/build-apk.yml` runs on push, and the APKs appear under the run's
**Artifacts** section a few minutes later. Grab `app-debug.apk` and sideload it.

**Locally, with Android Studio.** File → Open → this folder. Studio provisions the SDK and
Gradle wrapper itself, then Build → Build Bundle(s)/APK(s) → Build APK(s).

**Locally, command line.** Requires JDK 17 and the Android SDK with `ANDROID_HOME` set:

```bash
gradle wrapper --gradle-version 8.7     # only needed once; the wrapper jar isn't committed
./gradlew assembleDebug
# app/build/outputs/apk/debug/app-debug.apk
```

Install with `adb install -r app/build/outputs/apk/debug/app-debug.apk`.

## How the search is made fast

Search cost is dominated by three things, so each gets its own countermeasure.

**Extraction happens once, not per query.** Opening a document runs PDFBox over every page
and produces one flat `CharArray` for the whole document, with a page-offset table. Every
query after that is a scan over contiguous memory, not a PDF parse. The result is cached to
disk keyed by a hash of the file, so the second open is search-ready immediately.

**Normalisation happens at index time.** Case folding, diacritic stripping, ligature
expansion, quote and dash unification, and whitespace collapsing are applied to the document
text and, identically, to the query. The comparison loop is therefore a raw `char ==  char`
with no per-character `toLowerCase` call — which is where naive implementations lose most of
their time.

**Three tiers, cheapest first** (`SearchEngine.kt`):

1. *Incremental narrowing.* Typing extends the query, and the new hit set is provably a
   subset of the previous one, so a keystroke re-verifies a few hundred known offsets instead
   of rescanning. This is O(previous hits), independent of document size — it's why the
   counter keeps up with fast typing on a 900-page document.
2. *Trigram prefilter.* The index maps every 3-character shingle to the pages containing it.
   A cold query intersects the rarest few shingle lists to get candidate pages, typically a
   handful out of hundreds. If any shingle is absent from the document, the answer is zero
   hits with no text touched at all. Shingles present on more than 60% of pages are dropped
   at build time, since they cost memory and filter nothing.
3. *Boyer–Moore–Horspool* over the surviving ranges, skipping up to the query length per
   step. It advances by one after a match so overlapping occurrences are all found, which is
   what keeps tier 1 correct.

Input is debounced 40 ms and collected with `collectLatest`, so a superseded search is
cancelled mid-scan rather than completing and being discarded. The scan loop checks for
cancellation every 8192 iterations.

Timings land in Logcat under the tag `SpeedPDF`: hit count, microseconds, and how many
characters were actually scanned versus the document total. That last ratio is the honest
measure of whether the prefilter is doing its job.

## How the scrolling works

A `RecyclerView` in a single vertical column, no snapping and no pagination — one continuous
feed. Page dimensions are measured up front, so every item knows its exact height before
anything is rasterised and the scroll position never jumps under your thumb.

Each page renders in two passes: a quarter-scale bitmap lands almost immediately, then the
full-resolution one replaces it. A scroll listener warms pages ahead of the viewport in the
direction of travel. Rendered bitmaps sit in an LRU cache sized to a quarter of the heap.

`PdfRenderer` is not thread safe and permits one open page at a time, so all access is
serialised behind a mutex — and bitmaps are explicitly filled white first, because
`PdfRenderer` doesn't paint a background and would otherwise render transparent.

## Highlights

Glyph rectangles cost roughly 16 bytes per character, which is tens of megabytes on a long
document, so they aren't kept in memory. Only the visible pages get re-stripped on demand;
the folding is deterministic, so the coordinates line up with the index exactly. Per-glyph
boxes for a match are merged into one rectangle per line.

## Known limitations

- **Scanned PDFs have no text layer**, so there's nothing to search. The app detects this and
  says so in the search field rather than silently returning nothing. OCR is not included.
- No pinch-to-zoom yet. `PageView.onMeasure` is where that would hook in.
- Highlight rectangles can drift slightly on pages with an unusual CropBox origin or nested
  rotation.
- Release builds run without R8 on purpose; PDFBox resolves fonts and CMaps reflectively and
  is a known source of shrink-only crashes. Keep rules are in `proguard-rules.pro` if you
  want to re-enable it, but verify text extraction afterwards.
- The release build is signed with the debug key so CI produces something installable. Swap
  in a real keystore before distributing.
