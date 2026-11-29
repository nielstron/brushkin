# Brushkin image import corpus

Each case pairs input bytes with what an editor should show after opening them. The manifest checks orientation, transparency, animation timing and disposal, page order, and whether bad metadata can be discarded while keeping the image. It also includes a non-image shared under a JPEG filename. [Machine-readable cases](cases.json)

The [upstream compatibility suite](upstream/README.md) runs the broader Wuffs and Pillow collections against the installed app and compares the results with independent decoders.

## Run on Android

Use an ARM Android device or emulator with USB debugging. Build and install the preview and its instrumentation APK from the repository root. The preview has its own app ID. [Build prerequisites](../../BUILD.md)

```sh
./gradlew -PopenClPrototype=true :app:installDebug :app:installDebugAndroidTest
python3 tools/image-corpus/run.py
```

The default run reads checked-in fixtures offline. Supply case IDs to run a subset. Use `--external` to download additional fixtures on the host and verify their SHA-256 digests. Set `ANDROID_SERIAL` to select a device when more than one is connected.

```sh
python3 tools/image-corpus/run.py webp-exif-jpeg-preamble webp-invalid-ifd
python3 tools/image-corpus/run.py --external
```

The runner prints one result per case and exits unsuccessfully on a mismatch. On an Android 15 ARM64 emulator, 20 of the 25 cases passed on the original preview. Correcting WebP and TIFF orientation brought the total to 22. The same 25 cases passed after fixes for translucent AVIF, 12-bit JPEG, and 16-bit grayscale PNG shadows. The encoded fixtures and their pixel expectations stayed the same across all three runs.

## Use with another image editor

```sh
python3 tools/image-corpus/run.py --pack brushkin-image-corpus.zip
```

Unzip the archive, open an image from its case folder in your editor, and check its expected result in `cases.json`. For example, `webp-exif-jpeg-preamble/shared.jpg` presents WebP bytes under a JPEG filename. For automated comparisons, use the manifest's `file` field for the archive path and `filename` for the display name. The ZIP includes a short guide and [Brushkin's license](../../LICENSE) for the original charts. Add `--external` to include the upstream examples and their notices.

| Field | Expected result |
| --- | --- |
| `reject` | The decoder reports an ordinary open error. |
| `warning`, `resolution` | Whether metadata recovery emits a warning, and the resulting pixels per inch. |
| `loops`, `durations` | Total animation plays (zero means forever) and each frame's display time in milliseconds. |
| `names`, `visible` | Imported layer names and visibility, bottom to top. A multipage image puts the first page on top. |
| `samples` | Each row is `[layer, x, y, "AARRGGBB", tolerance]`. Coordinates start at the top left. Compare straight 8-bit sRGB channels after orientation and frame composition. The tolerance is per channel. When expected alpha is zero, compare only alpha. |

To add a case, use a small original image or a commit-pinned source with documented provenance. Include a SHA-256 digest and an independent reference such as the generating chart, a known-good decoder's output, or a reference image from the author. Record the intended output even when a particular device fails to reproduce it.

## Related tests in this repository

| Input | Android test | What it checks |
| --- | --- | --- |
| [GIF/WebP and EXIF fixtures](../../app/src/androidTest/assets/decoder) | `ImageImportTest` | Compares every pixel of the composited disposal frames against reference PNGs. Also checks arithmetic JPEG fallback, EXIF rotation, metadata recovery and oversized animation rejection. |
| [TIFFs](../../app/src/androidTest/assets/tiff), generated PDF, SVG and SVGZ | `PageImportTest` | Page selection, order and visibility, resolution, transparency and rasterization limits. |
| [GIMP 3.2 XCFs and flattened references](../../app/src/androidTest/assets) | `FileFormatTest`, `XcfEffectsTest` | Groups, blend modes and masks, 8-, 16- and 64-bit inputs, XCF/OpenRaster round trips, guides, channels and editable effects. |
| Files delivered through Android sharing | `SharedImageIssueTest` | A damaged EXIF block preserves the drawing. A file containing no image produces an open error. Both paths preserve the source for the report. |

The installed preview and test APK can run these four groups together.

```sh
pkg=io.github.nielstron.brushkin
adb shell am instrument -w -e class \
  "$pkg.ImageImportTest,$pkg.PageImportTest,$pkg.FileFormatTest,$pkg.XcfEffectsTest,$pkg.SharedImageIssueTest" \
  de.nielstron.brushkin.opencl.test/androidx.test.runner.AndroidJUnitRunner
```

For broader decoder coverage, Wuffs publishes mixed-format inputs with per-file provenance, and PngSuite exercises PNG color types, bit depths, interlacing and invalid files. The 2017-07-19 PngSuite archive has SHA-256 `0294b244c95a8342c01b00010cf34abdcabc7c6a34fd0fe1bd963917537bfdc8`. [Wuffs test data](https://github.com/google/wuffs/tree/main/test/data) · [PngSuite archive](http://www.schaik.com/pngsuite/PngSuite-2017jul19.tgz)
