"""Generate display-space reference frames for verified standard image-conformance inputs."""

from __future__ import annotations
import argparse
import base64
from collections import Counter
import csv
import hashlib
import json
import math
import os
from pathlib import Path
import subprocess
import sys
import zlib

for name in (
    "VECLIB_MAXIMUM_THREADS",
    "OPENBLAS_NUM_THREADS",
    "OMP_NUM_THREADS",
    "NUMEXPR_NUM_THREADS",
):
    os.environ[name] = "1"
import numpy as np
from PIL import Image
import animation, bitmap, color, documents


def frame_record(image, duration, destination):
    rgba = np.array(image.convert("RGBA"), dtype=np.uint8)
    h, w = rgba.shape[:2]
    # Android's display bitmap discards unassociated RGB of fully transparent pixels.
    rgba[rgba[:, :, 3] == 0, :3] = 0
    raw = memoryview(rgba).cast("B")
    sha = hashlib.sha256(raw).hexdigest()
    if w * h <= 4096:
        samples = raw
    else:
        x = (2 * np.arange(17) + 1) * w // 34
        y = (2 * np.arange(17) + 1) * h // 34
        samples = rgba[y[:, None], x[None, :]].tobytes()
    destination.write_bytes(zlib.compress(raw, 1))
    return {
        "width": w,
        "height": h,
        "ms": duration,
        "sha256RGBA": sha,
        "samples": base64.b64encode(samples).decode("ascii"),
    }


def display(entry, out, bmp_reference_dir):
    oid = entry["oid"]
    fmt = entry["format"].upper()
    result = {"id": oid, "format": fmt, "status": "open", "frames": [], "loops": None}
    named = out / "named" / oid / Path(entry["path"]).name
    named.parent.mkdir(exist_ok=True, parents=True)
    if not named.exists():
        named.symlink_to(Path(entry["local"]).resolve())
    if fmt in ("WEBP", "GIF"):
        output = animation.frames(named, fmt)
    elif fmt in ("PNG", "APNG", "JPEG", "MPO", "JFIF"):
        output = color.frames(named, fmt)
    elif fmt in ("TIFF", "TIF", "BIGTIFF", "PDF", "SVG", "SVGZ", "AVIF", "HEIC", "HEIF"):
        output = documents.frames(named, fmt)
    elif fmt in ("BMP", "DIB", "ICO", "CUR", "WBMP"):
        output = bitmap.frames(named, fmt, bmp_reference_dir)
    else:
        return dict(
            result,
            status="no-oracle",
            error="No independent pixel reference implemented for this format",
        )
    try:
        # All candidates are admitted by the upstream inventory before this point. Huge
        # static images require a sampled oracle that never allocates the full pixel array.
        try:
            with Image.open(named) as probe:
                if probe.width * probe.height > 80_000_000:
                    return dict(
                        result,
                        status="no-oracle",
                        error="Reference full-resolution allocation exceeds 80M pixels",
                    )
        except (OSError, ValueError, Image.DecompressionBombError):
            pass
        from recovery import RECOVERIES, displays

        source_dir = Path(entry["local"]).parent
        if oid in RECOVERIES and all((source_dir / key).is_file() for key in RECOVERIES[oid][2]):
            recovered = displays(oid, source_dir)
            output = [(recovered[0], None)]
            result["recoveryReference"] = RECOVERIES[oid][0]
            result["recoverySource"] = RECOVERIES[oid][1]
            result["alternatives"] = [
                frame_record(image, None, out / "raw" / f"{oid}-alt{index}.rgba.z")
                for index, image in enumerate(recovered[1:])
            ]
        if fmt == "BMP":
            import bmpsuite

            alternatives = bmpsuite.alternatives(named, bmp_reference_dir)
            if alternatives:
                output = [(alternatives[0], None)]
                result["alternatives"] = [
                    frame_record(im, None, out / "raw" / f"{oid}-alt{index}.rgba.z")
                    for index, im in enumerate(alternatives[1:])
                ]
        if fmt in ("AVIF", "HEIF", "HEIC"):
            # 4:2:0 chroma interpolation is not prescribed. Compare only independently
            # decoded implementations with their normal sample weighting (nearest/filtered).
            from mobile_color import nearest

            try:
                opposite = nearest(named, fmt)
            except (OSError, RuntimeError, ValueError, subprocess.SubprocessError):
                opposite = None
            if opposite is not None:
                result["alternatives"] = [
                    frame_record(opposite, None, out / "raw" / f"{oid}-alt0.rgba.z")
                ]
                result["alternativeMethod"] = (
                    "nearest-neighbor chroma reconstruction with libavif/libheif"
                )
        frames = result["frames"]
        for i, (image, ms) in enumerate(output):
            if i >= 500:
                return dict(result, status="format-limit", error="More than 500 animation frames")
            if image.width * image.height > 80_000_000:
                return dict(
                    result,
                    status="no-oracle",
                    error="Reference full-resolution allocation exceeds 80M pixels",
                )
            if fmt not in ("TIFF", "TIF", "PDF", "SVG", "SVGZ"):
                factor = max(
                    1,
                    image.width / 8192,
                    image.height / 8192,
                    math.sqrt(image.width * image.height / 40_000_000),
                )
                if factor > 1 and fmt not in ("GIF", "WEBP"):
                    width, height = (
                        max(1, int(image.width / factor)),
                        max(1, int(image.height / factor)),
                    )
                    image = image.resize((width, height), Image.Resampling.LANCZOS)
                    result["resized"] = True
            frames.append(frame_record(image, ms, out / "raw" / f"{oid}-{i}.rgba.z"))
        if not frames:
            raise ValueError("The independent decoder returned zero frames")
        result["width"] = max(f["width"] for f in frames)
        result["height"] = max(f["height"] for f in frames)
        if len(frames) > 1 and fmt in ("GIF", "WEBP"):
            result["loops"] = animation.loops(named, fmt)
            if fmt == "GIF":
                allowed = animation.allowed_loops(named)
                if allowed is not None:
                    result["allowedLoops"] = allowed
    except (ImportError, FileNotFoundError, NotImplementedError) as e:
        result.update(status="no-oracle", error=f"{type(e).__name__}: {str(e)[:350]}")
    except Exception as e:
        category = (
            "format-limit" if "animation exceeds the editor" in str(e).lower() else "decoder-reject"
        )
        result.update(status=category, error=f"{type(e).__name__}: {str(e)[:350]}")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inventory", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--formats", nargs="*", default=[])
    parser.add_argument("--force", action="store_true")
    parser.add_argument("--ids", nargs="*", default=[])
    args = parser.parse_args()
    out = args.out.resolve()
    out.mkdir(exist_ok=True, parents=True)
    (out / "raw").mkdir(exist_ok=True)
    (out / "cases").mkdir(exist_ok=True)
    with args.inventory.open() as src:
        entries = list(csv.DictReader(src, delimiter="\t"))
    uniq = {
        row["oid"]: row
        for row in reversed(entries)
        if row["disposition"] == "test"
        and (not args.ids or row["oid"] in args.ids)
        and row.get("local")
        and Path(row["local"]).is_file()
        and (not args.formats or row["format"].upper() in args.formats)
    }
    cases = list(reversed(uniq.values()))
    counts = Counter()
    print(
        f"Generating display references for {len(cases)} verified unique image inputs in {out}",
        flush=True,
    )
    for i, row in enumerate(cases, 1):
        record = out / "cases" / (row["oid"] + ".json")
        if args.force or not record.is_file():
            result = display(row, out, args.inventory.resolve().parent / "bmp-goldens")
            tmp = record.with_suffix(".tmp")
            tmp.write_text(json.dumps(result, separators=(",", ":")))
            tmp.replace(record)
        else:
            result = json.loads(record.read_text())
        counts[result["status"]] += 1
        if i % 10 == 0 or i == len(cases):
            print(
                f"step {i}/{len(cases)} ({row['repo']}/{row['path']}); {dict(counts)}", flush=True
            )
    tmp = out / "results.jsonl.tmp"
    with tmp.open("w") as dst:
        admitted = {row["oid"] for row in entries if row["disposition"] == "test"}
        for record in sorted((out / "cases").glob("*.json")):
            if record.stem in admitted:
                dst.write(record.read_text() + "\n")
    tmp.replace(out / "results.jsonl")
    print(f"Finished reference outputs: {dict(counts)}", flush=True)


if __name__ == "__main__":
    main()
