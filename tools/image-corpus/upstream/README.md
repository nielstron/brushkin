# Import checks against Wuffs and Pillow

This suite opens the supported image fixtures from two pinned upstream test directories in the installed Brushkin app. It compares the decoded dimensions, displayed pixels, frames and pages with independent decoders. The smaller [editor corpus](../README.md) also tests Brushkin-specific behavior such as reporting a recoverable metadata error.

| Snapshot | Fixture directory |
| --- | --- |
| Wuffs `a87f0bb` | [test/data](https://github.com/google/wuffs/tree/a87f0bb85b9406d29f48a1c03b6f42c4585145f6/test/data) |
| Pillow `a4617f5` | [Tests/images](https://github.com/python-pillow/Pillow/tree/a4617f512464699eb7d8e0747e67ae697977393e/Tests/images) |

The inventories cover 1,456 tracked paths. They identify 898 image-open cases, eight editor resources, 416 files outside the supported image-open scope, and 134 files inventoried by metadata only. The eight resources include brush or palette data handled by a separate editor action. Ordinary malformed format cases are included so that a clean rejection can be checked.

## Stage the inputs

Run from the Brushkin repository root. Choose a work directory for the inputs, independent reference decodes, and Android results.

```sh
suite=tools/image-corpus/upstream
work="$PWD/build/image-corpus"
python3 "$suite/fetch.py" "$work"
```

The [fixture manifest](fixtures.tsv) identifies each selected path, its role, its original Git object ID, and its SHA-256 checksum. The fetcher verifies both digests and stores identical source bytes once. It also stages the BMP Suite author's reference images for files with specified alternative renderings. Re-run with `--offline` to check an existing cache. Each named fixture retains its own row and original filename. The files retain their upstream licenses.

## Decode on Android

Install the [Brushkin Preview debug build](../../../BUILD.md) on an ARM Android device. For multiple connected devices, set `ANDROID_SERIAL` to one of the serials listed by `adb devices`. The probe loads the installed APK and invokes its image-opening code. It records the app digest and Android API level with its results.

```sh
sh "$suite/device/build.sh" "$work/device"
python3 "$suite/device/run.py" final --root "$work"
```

The host runner uses Python 3.11 or later. The probe build requires a JDK and the Android SDK, including Android 35 and Build Tools 35.0.0. Set `ANDROID_HOME` to the SDK location. The probe uses the same Android debug keystore as the installed Preview. The probe processes small batches and saves completed results, so the same command can resume an interrupted run. Use a different phase name when installing a different APK.

## Compare with independent decoders

On macOS, the host-side comparison uses FFmpeg, libjpeg-turbo (`djpeg`), Little CMS 2, libavif (`avifdec`), libheif (`heif-convert`), Poppler (`pdfinfo` and `pdftoppm`), librsvg (`rsvg-convert`), and ImageIO through `sips` for HEIF. Install the pinned Python dependencies in their own environment.

```sh
uv venv --python 3.13 "$work/venv"
uv pip install --python "$work/venv/bin/python" -r "$suite/requirements.txt"
"$work/venv/bin/python" "$suite/oracles/reference.py" --inventory "$work/fetched.tsv" --out "$work/reference"
"$work/venv/bin/python" "$suite/oracles/compare.py" --inventory "$work/fetched.tsv" \
  --refs "$work/reference" --device "$work/device/final" --out "$work/results.tsv" \
  --wuffs-expectations "$suite/wuffs-expectations.tsv" --pillow-expectations "$suite/pillow-expectations.tsv"
```

Read the `result`, `coverage` and `note` columns together for each fixture. The report distinguishes full pixel comparisons, sampled values, geometry and frame differences, expected file rejections and cases that still lack an independent reference. Brushkin may open several upstream paths through the same decoder with identical input bytes. Each path appears in the report.

## Check the brush, gradient and palette resources

Brushkin opens these eight fixtures from **File → Import brushes, gradients, palettes…**. Run their separate check with the same device and downloaded files. It imports into a temporary resource library and reads the saved resources back.

```sh
sh "$suite/resources/build.sh" "$work/resources/build"
python3 "$suite/resources/run.py" --root "$work"
```

The per-file results are in `$work/resources/results.tsv`. They cover the brush mask, gradient segments, and palette entries. The probe compares the saved file bytes and decoded values before and after reload. Full measurements are in `$work/resources/detail.jsonl`.
