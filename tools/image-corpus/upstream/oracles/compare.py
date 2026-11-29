"""Compare Brushkin's Android RGBA, frames and page results to independently decoded fixtures."""

import argparse
import base64
import csv
import json
import re
import struct
import sys
import time
import zipfile
import zlib
from collections import Counter
from pathlib import Path

import numpy as np


CHUNK_BYTES = 4 * 65536
CPU_FRACTION = 1.0
CPU_START = time.process_time()
WALL_START = time.monotonic()


def pace():
    if CPU_FRACTION < 1:
        sleep = (time.process_time() - CPU_START) / CPU_FRACTION - (time.monotonic() - WALL_START)
        if sleep > 0:
            time.sleep(sleep)


COLUMNS = """repo path oid disposition format expected result coverage reference device ref_geometry app_geometry
frames_compared pixels_compared pixels_changed max_rgb mean_rgb p95_rgb max_alpha rgb_over_1 rgb_over_32
alpha_changed note policy_basis""".split()
COMPLETE = {
    "exact",
    "within-tolerance",
    "rasterizer-equivalent",
    "recovered-exact",
    "recovered-within-tolerance",
    "expected-reject",
    "policy-reject",
    "outside-scope",
    "metadata-only",
    "resource-route",
}


def load_results(folder):
    result = {}
    path = folder / "results.jsonl"
    if path.exists():
        with path.open() as source:
            for line in source:
                if not line.strip():
                    continue
                record = json.loads(line)
                key = record["id"]
                if key in result and record != result[key]:
                    raise ValueError(f"Conflicting duplicate output for {key} in {path}")
                result[key] = record
    return result


def index_device_bytes(folder):
    result = {}
    for path in sorted(folder.glob("batches/*/rgba.zip")):
        with zipfile.ZipFile(path) as archive:
            for info in archive.infolist():
                if not info.is_dir() and info.filename.endswith(".rgba"):
                    result[info.filename] = path
    return result


def geometry(record):
    if not record or record.get("status") != "open":
        return ""
    return f"{record['width']}x{record['height']}x{len(record['frames'])}"


def known_invalid(entry):
    # These labels come from the upstream fixture's documented role, independent of decoder outcomes.
    text = entry["note"].lower()
    return (
        "format-conformance case with invalid" in text
        or "deliberately shortened to exercise partial-read semantics" in text
        or entry.get("expected") == "reject"
    )


def reader_error(record):
    return str(
        record.get("error") or record.get("message") or record.get("exception") or record["status"]
    ).replace("\n", " ")


def zlib_rgba(path):
    """Bound temporary allocations during verification of large-but-valid images."""
    decoder = zlib.decompressobj()
    carry = b""
    with path.open("rb") as data:
        while not decoder.eof:
            compressed = decoder.unconsumed_tail or data.read(65536)
            if not compressed:
                raise ValueError(f"Incomplete compressed reference {path}")
            expanded = carry + decoder.decompress(compressed, CHUNK_BYTES)
            usable = len(expanded) - len(expanded) % 4
            if usable:
                yield expanded[:usable]
            carry = expanded[usable:]
        if carry or decoder.unused_data or data.read(1):
            raise ValueError(f"Unexpected data outside RGBA pixels in {path}")


def webp_lossy(path):
    def has_vp8(source, end):
        while source.tell() + 8 <= end:
            chunk, size = struct.unpack("<4sI", source.read(8))
            start = source.tell()
            next_chunk = start + size + (size % 2)
            if chunk == b"VP8 ":
                return True
            if chunk == b"ANMF" and size >= 16:
                source.seek(start + 16)
                if has_vp8(source, start + size):
                    return True
            source.seek(next_chunk)
        return False

    with path.open("rb") as source:
        if source.read(4) != b"RIFF":
            return False
        size = struct.unpack("<I", source.read(4))[0]
        if source.read(4) != b"WEBP":
            return False
        return has_vp8(source, min(path.stat().st_size, size + 8))


def lossy_image(reference, inventory):
    if "lossy" in reference:
        return reference["lossy"]
    fmt = reference["format"].lower()
    if fmt in {"jpeg", "jpg", "mpo", "avif", "heif", "heic"}:
        return True
    if fmt == "webp":
        return webp_lossy(Path(inventory["local"]))
    if fmt in {"tiff", "tif"}:
        from PIL import Image

        try:
            with Image.open(inventory["local"]) as image:
                return image.tag_v2.get(259) in {6, 7, 34712}
        except OSError:
            return False
    return False


class PixelDiff:
    def __init__(self):
        self.n = self.changed = self.alpha_changed = self.max_alpha = 0
        self.rgb_hist = np.zeros(256, dtype=np.int64)

    def exact(self, n):
        self.n += n
        self.rgb_hist[0] += 3 * n

    def update(self, reference, actual):
        if len(reference) != len(actual) or len(reference) % 4:
            raise ValueError("Reference and device emitted different RGBA byte counts")
        r = np.frombuffer(reference, dtype=np.uint8).reshape(-1, 4).astype(np.int32)
        a = np.frombuffer(actual, dtype=np.uint8).reshape(-1, 4).astype(np.int32)
        # A stored RGB value under fully transparent alpha has no display meaning.
        r_rgb = (r[:, :3] * r[:, 3:] + 127) // 255
        a_rgb = (a[:, :3] * a[:, 3:] + 127) // 255
        color = np.abs(r_rgb - a_rgb)
        alpha = np.abs(r[:, 3] - a[:, 3])
        self.n += len(alpha)
        self.changed += int(np.count_nonzero(np.any(color != 0, axis=1) | (alpha != 0)))
        self.alpha_changed += int(np.count_nonzero(alpha))
        self.max_alpha = max(self.max_alpha, int(alpha.max(initial=0)))
        self.rgb_hist += np.bincount(color.ravel(), minlength=256)

    def merge(self, other):
        self.n += other.n
        self.changed += other.changed
        self.alpha_changed += other.alpha_changed
        self.max_alpha = max(self.max_alpha, other.max_alpha)
        self.rgb_hist += other.rgb_hist

    def stats(self):
        if self.n == 0:
            return {}
        hist = self.rgb_hist
        n = 3 * self.n
        return dict(
            pixels_compared=self.n,
            pixels_changed=self.changed,
            max_rgb=int(hist.nonzero()[0][-1]),
            mean_rgb=float(hist @ np.arange(256)) / n,
            p95_rgb=int(np.searchsorted(np.cumsum(hist), (n * 95 + 99) // 100)),
            max_alpha=self.max_alpha,
            rgb_over_1=int(hist[2:].sum()),
            rgb_over_32=int(hist[33:].sum()),
            alpha_changed=self.alpha_changed,
        )


def compare_frame(oid, index, reference, actual, refs_dir, actual_files, raw_key=None):
    total = reference["width"] * reference["height"]
    stats = PixelDiff()
    if reference.get("sha256RGBA") and reference["sha256RGBA"] == actual.get("sha256RGBA"):
        stats.exact(total)
        return stats, "hash"
    raw = refs_dir / "raw" / f"{oid}-{raw_key if raw_key is not None else index}.rgba.z"
    member = f"{oid}/{index}.rgba"
    if raw.is_file() and member in actual_files:
        with zipfile.ZipFile(actual_files[member]) as archive, archive.open(member) as android:
            for chunk in zlib_rgba(raw):
                stats.update(chunk, android.read(len(chunk)))
                pace()
            if android.read(1) or stats.n != total:
                raise ValueError(f"Raw output does not cover {total} pixels")
        return stats, "raw"
    if "samples" not in reference or "samples" not in actual:
        raise ValueError("Full hashes differ and no comparable RGBA values are available")
    stats.update(
        base64.b64decode(reference["samples"], validate=True),
        base64.b64decode(actual["samples"], validate=True),
    )
    expected_samples = total if total <= 4096 else 289
    if stats.n != expected_samples:
        raise ValueError(f"Expected {expected_samples} sample positions, got {stats.n}")
    return stats, "raw" if total <= 4096 else "samples"


def near_reference_edges(reference, actual, width, height):
    # A one-pixel band around color discontinuities allows different antialias coverage.
    # Reject a filled mask: some meaningful interiors must still have the ordinary lossless bound.
    src = np.frombuffer(reference, dtype=np.uint8).reshape(height, width, 4)
    dst = np.frombuffer(actual, dtype=np.uint8).reshape(height, width, 4)
    if not np.array_equal(src[:, :, 3], dst[:, :, 3]):
        return False

    def premult(values):
        a = values.astype(np.int32)
        return ((a[:, :, :3] * a[:, :, 3:] + 127) // 255).astype(np.int16)

    ref = premult(src)
    got = premult(dst)
    x = np.any(ref[:, :-1] != ref[:, 1:], axis=2)
    y = np.any(ref[:-1] != ref[1:], axis=2)
    edges = np.zeros((height, width), dtype=bool)
    edges[:, :-1] |= x
    edges[:, 1:] |= x
    edges[:-1] |= y
    edges[1:] |= y
    pad = np.pad(edges, 1, constant_values=False)
    boundary = np.logical_or.reduce(
        [pad[dy : dy + height, dx : dx + width] for dy in range(3) for dx in range(3)]
    )
    interior = ~boundary
    return bool(
        interior.mean() >= 0.5 and np.max(np.abs(got[interior] - ref[interior]), initial=0) <= 1
    )


def svg_antialias_only(ref, app, row, refs_dir, actual_files, comparison):
    if (
        ref["format"].upper() not in {"SVG", "SVGZ"}
        or len(ref["frames"]) != 1
        or len(app["frames"]) != 1
    ):
        return False
    if comparison.get("coverage") != "all-pixels" or comparison.get("max_alpha") != 0:
        return False
    width, height = ref["width"], ref["height"]
    if (
        (width, height) != (app["width"], app["height"])
        or width * height > 2_000_000
        or comparison["mean_rgb"] > 0.5
        or comparison["max_rgb"] > 40
    ):
        return False
    oid = row["oid"]
    raw = refs_dir / "raw" / f"{oid}-0.rgba.z"
    member = f"{oid}/0.rgba"
    if not raw.is_file() or member not in actual_files:
        return False
    expected = b"".join(zlib_rgba(raw))
    with zipfile.ZipFile(actual_files[member]) as archive:
        return near_reference_edges(expected, archive.read(member), width, height)


def open_pair(oid, ref, app, row, refs_dir, actual_files, raw_key=None):
    fmt = ref["format"].upper()
    issues, modes = [], set()
    if [ref["width"], ref["height"]] != [app["width"], app["height"]]:
        issues.append("document dimensions")
    rframes, aframes = ref["frames"], app["frames"]
    if len(rframes) != len(aframes):
        issues.append(f"{len(rframes)} reference frames, {len(aframes)} device frames")
    animation = fmt in {"GIF", "WEBP"} and len(rframes) > 1
    pages = fmt in {"TIFF", "TIF", "PDF"} and len(rframes) > 1
    loop_note = ""
    if animation:
        if ref.get("allowedLoops"):
            allowed = ref["allowedLoops"]
            if app.get("loops") not in allowed:
                issues.append(f"plays {app.get('loops')} expected one of {allowed}")
            else:
                loop_note = (
                    f"Conflicting encoded play counts {allowed}; importer retained {app['loops']}."
                )
        elif ref.get("loops") is not None and ref["loops"] != app.get("loops"):
            issues.append(f"plays {app.get('loops')} expected {ref['loops']}")
    lossy = lossy_image(ref, row)
    total = PixelDiff()
    diff_frames = []
    outliers = []
    measured = 0
    for i, (r, a) in enumerate(zip(rframes, aframes)):
        if (r["width"], r["height"]) != (a["width"], a["height"]):
            issues.append(
                f"frame {i} dimensions {a['width']}x{a['height']} expected {r['width']}x{r['height']}"
            )
            continue
        if animation and r.get("ms") is not None:
            if f"({r['ms']}ms)" not in a["name"]:
                issues.append(f"frame {i} timing {a['name']} expected {r['ms']}ms")
        if pages:
            if a["name"] != f"Page {i + 1}" or a["visible"] != (i == 0):
                issues.append(f"page {i + 1} label or visibility")
            if a.get("nontransparentPadding", 0) not in {False, 0, None}:
                issues.append(f"page {i + 1} opaque outside its bounds")
        frame_diff, coverage = compare_frame(oid, i, r, a, refs_dir, actual_files, raw_key)
        stats = frame_diff.stats()
        total.merge(frame_diff)
        modes.add(coverage)
        measured += 1
        if (
            stats["max_alpha"]
            or (lossy and (stats["p95_rgb"] > 7 or stats["mean_rgb"] > 3))
            or (not lossy and stats["max_rgb"] > 1)
        ):
            diff_frames.append(i)
        elif lossy and stats["max_rgb"] > 32:
            outliers.append(i)
    if diff_frames:
        issues.append(f"pixel differences in frame(s) {','.join(map(str, diff_frames[:12]))}")
    if outliers:
        issues.append(
            f"localized RGB outliers (>32) in frame(s) {','.join(map(str, outliers[:12]))}"
        )
    stats = total.stats()
    if "mean_rgb" in stats:
        stats["mean_rgb"] = round(stats["mean_rgb"], 5)
    coverage = (
        "incomplete"
        if measured != len(rframes)
        else "sampled"
        if "samples" in modes
        else "all-pixels"
        if measured
        else "none"
    )
    if issues:
        outcome = (
            "difference"
            if diff_frames or any("outliers" not in s for s in issues)
            else "review-outliers"
        )
    elif coverage == "sampled":
        outcome = "sampled-only"
    elif measured == 0:
        outcome = "no-pixel-reference"
    else:
        outcome = "exact" if stats["pixels_changed"] == 0 else "within-tolerance"
    return dict(
        result=outcome,
        coverage=coverage,
        frames_compared=measured,
        note=" | ".join([*issues[:16], *([loop_note] if loop_note else [])]),
        **stats,
    )


def compare_one(row, ref, app, refs_dir, actual_files):
    if row["disposition"] != "test":
        classification = {
            "outside": "outside-scope",
            "metadata-only": "metadata-only",
            "resource": "resource-route",
        }
        return dict(result=classification[row["disposition"]], note=row["note"])
    data = dict(
        reference=ref.get("status", "") if ref else "",
        device=app.get("status", "") if app else "",
        ref_geometry=geometry(ref),
        app_geometry=geometry(app),
    )
    if not app or not ref:
        return {
            **data,
            "result": "pending",
            "note": "missing "
            + " and ".join(x for x, v in (("reference", ref), ("device", app)) if not v),
        }
    letters = ref["status"], app["status"]
    if letters == ("open", "open"):
        winner = open_pair(row["oid"], ref, app, row, refs_dir, actual_files)
        if winner["result"] not in {"exact", "within-tolerance"}:
            for index, frame in enumerate(ref.get("alternatives", [])):
                alternate = open_pair(
                    row["oid"],
                    {**ref, "frames": [frame]},
                    app,
                    row,
                    refs_dir,
                    actual_files,
                    raw_key=f"alt{index}",
                )
                if alternate["result"] in {"exact", "within-tolerance"}:
                    reference_method = ref.get(
                        "alternativeMethod", f"upstream-permitted rendering {index + 2}"
                    )
                    alternate["note"] = f"Matched {reference_method}"
                    winner = alternate
                    break
        if winner["result"] == "difference" and svg_antialias_only(
            ref, app, row, refs_dir, actual_files, winner
        ):
            winner.update(
                result="rasterizer-equivalent",
                note="Exact alpha; all interior RGB differences ≤1 after excluding one pixel around reference color edges.",
            )
        if ref.get("recoveryReference") and winner["result"] in {"exact", "within-tolerance"}:
            winner.update(
                result="recovered-" + winner["result"],
                note=" ".join(filter(None, [str(ref["recoveryReference"]), winner.get("note")])),
            )
        return {**data, **winner}
    if app["status"] in {"reject", "resource-limit"}:
        if row.get("expected") == "implementation-dependent":
            outcome = "policy-reject"
        elif known_invalid(row) or ref["status"] == "format-limit":
            outcome = "expected-reject"
        elif ref["status"] == "open":
            outcome = "unexpected-reject"
        elif ref["status"] == "decoder-reject":
            outcome = "both-reject-unverified"
        else:
            outcome = "no-oracle"
    elif app["status"] == "open" and ref["status"] == "decoder-reject":
        if known_invalid(row) or row.get("expected") == "implementation-dependent":
            outcome = "recoverable-open-unverified"
        else:
            outcome = "device-opened-no-reference"
    else:
        outcome = "no-oracle"
    note = " | ".join(
        f"{kind}: {reader_error(record)}"
        for kind, record in (("reference", ref), ("device", app))
        if record["status"] != "open"
    )
    return {**data, "result": outcome, "note": note}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("inventory", "refs", "device", "out"):
        parser.add_argument("--" + arg, required=True, type=Path)
    parser.add_argument(
        "--wuffs-expectations",
        type=Path,
        help="optional upstream-documented validity and recovery policy table",
    )
    parser.add_argument(
        "--pillow-expectations", type=Path, help="optional Pillow fixture role table"
    )
    parser.add_argument(
        "--cpu-fraction", type=float, default=1.0, help="fraction of one CPU core, default 1.0"
    )
    args = parser.parse_args()
    if not 0 < args.cpu_fraction <= 1:
        parser.error("--cpu-fraction must be above 0 and at most 1")
    global CPU_FRACTION, WALL_START, CPU_START
    CPU_FRACTION = args.cpu_fraction
    WALL_START, CPU_START = time.monotonic(), time.process_time()
    with args.inventory.open() as source:
        rows = list(csv.DictReader(source, delimiter="\t"))
    for repo, policy_file in (
        ("wuffs", args.wuffs_expectations),
        ("pillow", args.pillow_expectations),
    ):
        expectation_path = policy_file or (args.inventory.parent / f"{repo}-expectations.tsv")
        if expectation_path.is_file():
            with expectation_path.open() as source:
                policies = {r["path"]: r for r in csv.DictReader(source, delimiter="\t")}
            for row in rows:
                if row["repo"] == repo and row["path"] in policies:
                    row["expected"] = policies[row["path"]]["expected"]
                    row["policy_basis"] = policies[row["path"]]["basis"]
    refs, devices, raw_files = (
        load_results(args.refs),
        load_results(args.device),
        index_device_bytes(args.device),
    )
    aliases = {}
    alias_path = args.device / "aliases.jsonl"
    if alias_path.exists():
        with alias_path.open() as source:
            for line in source:
                entry = json.loads(line)
                aliases[entry["id"]] = entry["result"]
    counts, cache = Counter(), {}
    print(
        f"Comparing {len(rows)} inventory paths; {len(refs)} reference observations, {len(devices)} Android observations.",
        flush=True,
    )
    with args.out.open("w") as target:
        writer = csv.DictWriter(target, COLUMNS, delimiter="\t", lineterminator="\n")
        writer.writeheader()
        for idx, row in enumerate(rows):
            oid = row["oid"]
            device_id = aliases.get(row["id"], oid)
            key = (
                device_id,
                row["disposition"],
                known_invalid(row),
                row.get("expected"),
                row["format"],
            )
            if key not in cache:
                try:
                    result = compare_one(
                        row, refs.get(oid), devices.get(device_id), args.refs, raw_files
                    )
                except (
                    ValueError,
                    KeyError,
                    OSError,
                    struct.error,
                    zlib.error,
                    zipfile.BadZipFile,
                ) as exc:
                    result = dict(result="comparison-error", note=f"{type(exc).__name__}: {exc}")
                cache[key] = result
            result = cache[key]
            counts[result["result"]] += 1
            pace()
            writer.writerow(
                {
                    **{k: row[k] for k in ("repo", "path", "oid", "disposition", "format")},
                    "expected": row.get("expected", ""),
                    "policy_basis": row.get("policy_basis", ""),
                    **result,
                }
            )
            if (idx + 1) % 100 == 0:
                print(f"step {idx + 1}/{len(rows)}", flush=True)
        print(f"step {len(rows)}/{len(rows)}", flush=True)
    print("Results by path:", dict(sorted(counts.items())), flush=True)
    print(f"Result TSV: {args.out}", flush=True)
    return int(any(status not in COMPLETE for status in counts))


if __name__ == "__main__":
    sys.exit(main())
