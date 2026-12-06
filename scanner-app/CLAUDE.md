# Scanner — a CamScanner replacement

Photograph a document, straighten it, clean it up so it reads like a scan, put several pages
into one PDF. Entirely on the device.

Package `com.avilevi.scanner`. Lives in the `misc` repo (unlike `parking-reminder` and
`wrist-terminal`, which are their own repositories) — but **as of 2026-11-08 the directory
is untracked**: `git status` shows `?? scanner-app/`, and nothing under it has ever been
committed. Do not assume git history exists; ask before the first commit.

## What it is, mechanically

```
android/app/src/main/kotlin/com/avilevi/scanner/
├── MainActivity.kt          hand-rolled back stack, no navigation-compose
├── Prefs.kt                 DataStore: theme, auto-capture, default filter
├── scan/                    ← THE ENGINE. No `android.*` imports at all.
│   ├── Quad.kt              four corners, ordering, validity, rotation
│   ├── DocumentDetector.kt  finds the page — region segmentation, not edges
│   ├── Homography.kt        DLT solve + inverse-mapped warp
│   ├── Filters.kt           illumination normalisation, B&W, the box mean
│   ├── Raster.kt            IntArray pixels + dimensions; the engine's image type
│   └── ScanPipeline.kt      crop → rotate → filter, and detect-on-downscale
├── data/                    the Android side of the line
│   ├── Models.kt            ScanDocument / ScanPage
│   ├── ScanLibrary.kt       filesDir/scans/<id>/ — raw/, thumb/, doc.json
│   ├── PageProcessor.kt     photograph → page, shared by camera and gallery
│   ├── PdfExport.kt         hand-written PDF writer
│   └── Bitmaps.kt           the one Bitmap ↔ Raster seam
└── ui/
    ├── Nav.kt               the back-stack rules, as pure testable functions
    ├── Navigation.kt        Screen destinations + AppNavigation
    └── ...                  one package per screen
```

**The invariant to keep: nothing under `scan/` imports `android.*`.** That is what makes
the whole engine testable under plain JUnit, with no Robolectric and no device — the suite
runs in about ten seconds, which is the only reason it gets run. If a change needs a
`Bitmap` inside `scan/`, it belongs in `data/Bitmaps.kt` instead.

## Building and verifying

```bash
./build.sh                     # debug APK
./build.sh --install           # and install it
./probe.sh install | log | shot | ls | pull <remote> <local> | clear
./test.sh                      # not written yet — run the gradle task for now:
./android/gradlew --no-daemon -p android testDebugUnitTest
```

If the phone is not reachable over adb (its wireless-debugging port rotates, and it stops
when Wi-Fi does), the APK can go over Termux SSH instead: `scp -P 8022 app-debug.apk
u0_a412@<phone>:storage/downloads/`, then tap it in Files. Termux itself cannot run
`pm install` on its own phone; a file manager's package-installer prompt can.

Debug builds only, by design — the same arrangement as `parking-reminder`. There is no
keystore for this app and no `~/.android-keys/scanner-release.jks`; `./build.sh release`
builds an unsigned APK and says so rather than producing something the phone will refuse.

## State of it

**Built:** the engine (with tests), the library and its storage, gallery import, the crop
editor (with the corner loupe and two rotate buttons at the bottom that turn the editor
itself), the
filters, CameraX capture, multi-page documents, PDF export and the share sheet.

**Verified on the phone** (S23 Ultra, `dm3q`): the camera captures and the preview renders
(real scans have been taken with it). The corner loupe was confirmed working by the user on
v1.7.

**Detection (v1.9):** multi-hypothesis. Measured against the photographs pulled from the
phone's own library, it lands on the page in every case, several within 1–3% of the crop
the user had dragged by hand — including a form on a desk whose lit side is brighter than
part of the paper, which defeated every threshold-based candidate. A later receipt whose
top edge blends into the lit desk is reproduced (overlay removed from the screenshot) as a
page-like profile quad within ~3–6%; the raw photo has not been checked because wireless
adb was down. v1.9 is built; adb could not install it, so the APK was copied to the
phone's `Download/` folder for a tap install.

**Not built:** the live detection overlay and auto-capture. `CaptureScreen` enables
`IMAGE_CAPTURE` only; there is no `ImageAnalysis.Analyzer` anywhere.

**Known rough edge:** an interrupted scan leaves an empty document (`pages: []`) in the
library, shown as a blank card. It is deletable from the card's ⋮ menu. Seen twice on
2026-10-31; not fixed.

## Decisions that are load-bearing

- **Detection is multi-hypothesis, and that is not a detail.** The obvious pipeline —
  Sobel, threshold, largest connected component of the *edge map* — still does not work:
  an edge map is a one-pixel open curve, and it fails on a shadowed side and on a page
  that fills the frame. The page is found as a **region**, both polarities, but one
  global threshold is not enough either, because a receipt on a lit table is a minority of
  the histogram and the page merges with its surroundings. `DocumentDetector` therefore
  generates quads from four sources and scores them all:

  1. **regions at several thresholds** either side of Otsu;
  2. **edge-map loops** — the paper outline can close even when its brightness does not
     separate it;
  3. **enclosed space** — the region a closed edge loop surrounds;
  4. **straight step profiles** — the strongest axis-aligned lines of sustained
     brightness step, and the rectangles they form. This is the one that finds a page
     whose background is *brighter* than part of it, where no threshold can work at all.

  The scorer is mostly the mean per-side brightness step (patch means at two distances,
  clamped per side so one dramatic side cannot pay for three weak ones), plus edge-map
  alignment, plus an area prior that fades out near the full frame. A tabletop region is
  large and has real edges, but at least one side runs off the frame, where there is no
  step — which is what stops it winning. `a page is still found when most of one edge is
  missing` pins the region source; `a page is found when its brightness merges with the
  desk` pins the step-profile source.
- **Profile lines are sorted before rectangles are formed.** `profileLines` selects lines
  by strength, and the rectangle loop enumerates pairs `(i, j)` with `i < j`. Returning the
  lines in strength order silently skips every pair whose stronger line comes first — the
  bottom of a page before its top, for instance — and the profile source produced almost
  nothing. The list is sorted before returning; if profile detection ever collapses again,
  check that first.
- **A page that fills the frame is detected as *nothing*.** `fillsFrame` returns null when
  one Otsu-bright component covers ≥65% of the frame and touches ≥3 borders. Every side is
  then the frame, and a detector asked to find a page-shaped boundary inside it will pick
  some interior rule or band instead — a worse crop than the full-frame fallback. Bright
  only: a dark tabletop covers most of the frame in half of these photographs.
- **A corner close to the frame costs score.** A merged region's extreme point lands on or
  near the frame edge; a page sitting in the frame does not. The penalty is graduated and
  soft, not a rejection, because a genuinely cropped page can do this too.
- **The edge map is capped at a small share of the frame.** On a textured photograph the
  NMS histogram piles up in its lowest bins, so a plain 92nd percentile collapses to zero
  and the "edge map" covered three quarters of the frame — which made `edgeSupport` say
  nothing. The threshold is raised until at most `MAX_EDGE_FRACTION` (2%) can be edge, and
  never lowered below `MIN_EDGE_MAG`. If edge candidates ever start looking like whole
  frames again, check that first.
- **No summed-area table.** The illumination normalisation and the Bradley window both need
  a large-radius local mean, and a prefix-sum image is the standard way to get one. It is
  unsafe here: an `IntArray` prefix sum over 8-bit values overflows at 8.4 megapixels, and a
  12-megapixel photo would silently wrap. `Filters.boxMean` slides a window instead — no
  extra image, no overflow, and the divisor is the *clipped* count so borders are right.
- **`PdfExport` is hand-written, not `android.graphics.pdf.PdfDocument`.** `PdfDocument`
  re-encodes every page through a Canvas, so a 12MP page becomes a Flate raster. This
  embeds each page's JPEG bytes verbatim as a `/DCTDecode` stream — smaller output, no
  re-encode, and pure Kotlin, so `PdfExportTest` can parse the cross-reference table back
  and check the offsets actually address the objects they claim to.
- **Rotation is a transform on the destination, not a pass over the pixels.** `ScanPipeline`
  composes it into the warp, so a rotated page is resampled exactly once, the same as an
  unrotated one.
- **The crop is stored normalised (0..1) and the page is never baked.** `doc.json` holds the
  crop, the quarter turns and the filter; the photograph in `raw/` is never rewritten. An
  edit is a few hundred bytes of JSON, re-editing is lossless, and an exported page has been
  through one resample however many times it was adjusted.
- **The crop editor rotates with the page, and `Quad.displayed` is why.** Two circular
  rotate buttons sit at the bottom centre of the crop view — counter-clockwise on the left,
  clockwise on the right — drawn rather than taken from material-icons-extended. They turn
  the editor's bitmap *and* its quad, so the corners are dragged on the picture the user
  will get. Bottom centre, not the corners, because the corner loupe occupies the corners
  during a drag. `rotatedQuarters` re-orders the
  corners for the warp, which is right there and wrong for indexed drag handles; `displayed`
  keeps display corner `i` tied to source corner `(i - quarters) mod 4`, and
  `sourcePoint`/`sourceIndex` map the drag back. If a drag ever jumps to another corner,
  the editor was switched to `rotatedQuarters`.
- **The corner loupe is the same `ImageBitmap` drawn twice, not a second decode.** While a
  corner is dragged, `CropEditor` draws the full image again at `fit.scale × 2.5`, offset so
  the dragged corner lands at the loupe centre, and clips it to a circle. Its position is
  the *diagonally opposite* view corner, fixed by which handle is being dragged — never by
  where the finger is — so it cannot appear under the hand. If the loupe is ever slow,
  suspect the draw, not the decode: there is none.
- **CameraX is 1.6.2, and that needs Kotlin 2.x.** From 1.5.0-beta01 the release notes say
  "Projects released with Kotlin 2.0 require KGP 2.0.0 or newer to be consumed". On the
  1.9.23 pin that NovaLife and Warden still carry, CameraX is capped at 1.4.2. This app is
  on Kotlin 2.4.20 for that reason, following `parking-reminder`.
- **`CAMERA` is declared, and `parking-reminder`'s manifest says the opposite.** Both are
  right. There, the camera is reached through `MediaStore.ACTION_IMAGE_CAPTURE`, and
  declaring the permission makes that intent throw. Here CameraX drives the sensor directly,
  so the permission is genuinely ours. Deleting it stops the camera opening.
- **Gallery import uses `PickVisualMedia`, so there is no storage permission at all** — no
  `READ_MEDIA_IMAGES`, no runtime prompt.

## Gotchas that have already bitten

- **A saved page was made to look lost, four separate ways.** This is the one to read before
  touching navigation or the save path. The record was written correctly every time; the app
  never showed it. (1) "Done" popped to the *camera*, because the camera had been pushed on
  its own with nothing underneath — hence `Nav.afterCapture` replaces rather than pushes, and
  `Nav.newScan` pushes the document *under* the camera. (2) The library was read once in the
  view model's `init` and never again, so returning to it showed the list as it was at
  launch. (3) A thumbnail rewritten at the same path never redrew. (4) `save()` could return
  without writing and navigate away anyway. `NavTest` now walks the flow and asserts where
  "Done" lands.
- **`LaunchedEffect(Unit) { vm.reload() }` is how a screen re-reads on return.** Not a
  `LifecycleEventObserver` on `ON_RESUME`: moving between screens inside one Activity raises
  no lifecycle event at all, so the observer is added to a lifecycle that has already resumed
  and never fires. `LaunchedEffect(Unit)` works because `AnimatedContent` disposes the screen
  it leaves. And not `LaunchedEffect(someState)` when the effect writes that state — it never
  settles.
- **`remember(path) { file.lastModified() }` defeats the thing it looks like it helps.**
  Freezing the timestamp means a file rewritten in place keeps the stamp it had before, so
  the `LaunchedEffect(path, stamp)` keyed on it never re-runs. This is why `LocalImage` reads
  `lastModified()` directly on every recomposition.
- **`ImageDecoder`, never `BitmapFactory`.** A camera writes the JPEG the right way up in
  EXIF rather than rotating the pixels, and `BitmapFactory` ignores that. All decoding goes
  through `Bitmaps`, which is also where `ALLOCATOR_SOFTWARE` is set — `Bitmap.getPixels`
  throws on a hardware bitmap, and the default allocator produces one whenever it can.
- **`LifecycleCameraController` needs `bindToLifecycle` as well as `setController`.**
  `PreviewView.setController()` only says *where* to draw. Without the bind the preview is
  black with no error logged anywhere, which reads as a layout bug rather than a camera that
  was never started.
- **aapt2 needs apostrophes escaped in `strings.xml`.** `Android's` fails the build with
  "Invalid unicode escape sequence", which points at the wrong thing entirely.
- **APK size.** A debug build is ~37 MB, which is all ABIs plus AppCompat (which
  `camera-view` pulls in for `PreviewView`) with `isMinifyEnabled = false`. A release build
  with ABI splits would be far smaller. Worth knowing before someone measures it and
  concludes the engine is heavy — all of CameraX's native code is under 40 KB per ABI.

## Privacy, stated precisely

There is no `INTERNET` permission, so the app cannot open a socket. `ACCESS_NETWORK_STATE`
*is* present, contributed transitively by a library; it allows observing connectivity, not
using it. Nothing is uploaded, and that is enforced by the manifest rather than by
intention.

## Testing

`./test.sh`, or `android/gradlew --no-daemon -p android testDebugUnitTest`. Plain JUnit, no
Robolectric, no device — about ten seconds, which is the only reason it gets run.

- `test/.../scan/` — the engine. `TestImages.kt` draws the fixtures in code: a page at known
  coordinates, a shadow ramp, seeded ink blots.
- `test/.../scan/RealPhotoProbeTest.kt` — the real-photo probe. Skipped unless
  `SCANNER_PROBE_DIR` points at a directory of `scans/<id>/raw/` JPEGs, converted to PPM
  (neither `javax.imageio` nor `java.awt` is on the Android unit-test classpath). It prints
  every candidate with its score terms and the corner error against the crop stored in
  `doc.json`, which for a page the user adjusted by hand is the closest thing to ground
  truth there is. **This is how detection is tuned**: the synthetic tests say a page was
  found, this says whether it was the page the user meant.
- `test/.../data/PdfExportTest.kt` — parses the writer's own cross-reference table back.
- `test/.../ui/NavTest.kt` — walks the capture → edit → done flow and asserts where it lands.

The Android-shaped half — CameraX, storage, every screen — is not covered by anything and is
verified by using the app, with `probe.sh` to drive it.

The assertions are properties, never golden images. A checked-in PNG fails on a JDK change,
encodes whatever kernel was in the code the day it was recorded, and when it fails it says
"these bytes differ" rather than which behaviour broke.
