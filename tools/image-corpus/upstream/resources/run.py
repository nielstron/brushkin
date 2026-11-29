"""Import the resource fixtures in an isolated Brushkin ResourceStore and verify the content."""

import argparse
import csv
import hashlib
import itertools
import json
import math
import os
import struct
import subprocess
import tempfile
import uuid
from pathlib import Path


def signed_argb(channels):
    r, g, b, a = (min(255, max(0, math.floor(255 * float(x) + 0.5))) for x in channels)
    unsigned = (a << 24) | (r << 16) | (g << 8) | b
    return unsigned if unsigned < 2**31 else unsigned - 2**32


def references(path):
    data = path.read_bytes()
    name = path.stem
    if path.suffix == ".gbr":
        header, version, w, h, depth = struct.unpack_from(">5I", data)
        assert version == 2 and data[20:24] == b"GIMP"
        (spacing,) = struct.unpack_from(">I", data, 24)
        name = data[28:header].rstrip(b"\0").decode()
        pixels = data[header:]
        assert len(pixels) == w * h * depth
        mask = pixels if depth == 1 else pixels[3::4]
        return (
            {
                "kind": "brush",
                "name": name,
                "frames": [
                    {"width": w, "height": h, "alphaSha256": hashlib.sha256(mask).hexdigest()}
                ],
                "spacing": spacing / 100,
            },
            f"{w}×{h} alpha values, spacing {spacing}%",
            False,
        )
    lines = data.decode().splitlines()
    name = next(
        (line.removeprefix("Name:").strip() for line in lines if line.startswith("Name:")), name
    )
    if path.suffix == ".gpl":
        assert lines[0] == "GIMP Palette"
        colors = []
        skipped = 0
        for line in lines[1:]:
            if not line.strip() or line.startswith(("#", "Name:", "Columns:")):
                continue
            fields = line.split()
            if len(fields) < 3:
                skipped += 1
                continue
            r, g, b = map(int, fields[:3])
            assert all(0 <= c <= 255 for c in (r, g, b))
            colors.append((r << 16 | g << 8 | b) - 0x1000000)
        return (
            {"kind": "palette", "name": name, "colors": colors},
            f"{len(colors)} ordered swatches, {skipped} malformed lines skipped",
            skipped > 0,
        )
    assert path.suffix == ".ggr" and lines[0] == "GIMP Gradient"
    fields = [line.split() for line in lines[1:] if not line.startswith("Name:")]
    assert len(fields) == int(fields[0][0]) + 1
    segments = []
    for row in fields[1:]:
        segments.append(
            [
                *map(float, row[:3]),
                signed_argb(row[3:7]),
                signed_argb(row[7:11]),
                int(row[11]),
                0,
                0,
            ]
        )
    continuous = (
        segments[0][0] == 0
        and segments[-1][2] == 1
        and all(previous[2] == following[0] for previous, following in itertools.pairwise(segments))
    )
    measure = f"{len(segments)} segments, source positions and 8-bit endpoints checked"
    if not continuous:
        measure += "; discontinuous upstream segment ranges"
    return {"kind": "gradient", "name": name, "segments": segments}, measure, not continuous


def agrees(actual, expected):
    if not isinstance(expected, dict):
        if isinstance(expected, float):
            return math.isclose(actual, expected, abs_tol=1e-6)
        if isinstance(expected, list):
            return len(actual) == len(expected) and all(
                agrees(a, b) for a, b in zip(actual, expected)
            )
        return actual == expected
    return actual.keys() == expected.keys() and all(
        agrees(actual[k], v) for k, v in expected.items()
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--root", required=True, type=Path, help="work directory created by fetch.py"
    )
    parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"))
    parser.add_argument("--package", default="de.nielstron.brushkin.opencl")
    parser.add_argument("--jar", type=Path)
    args = parser.parse_args()
    folder = args.root / "resources"
    folder.mkdir(exist_ok=True)
    jar = args.jar or folder / "build/resources.jar"
    adb = ["adb"] + (["-s", args.serial] if args.serial else [])

    def run(*cmd):
        return subprocess.check_output([*adb, *cmd], text=True)

    with (args.root / "fetched.tsv").open() as source:
        fixtures = [
            r for r in csv.DictReader(source, delimiter="\t") if r["disposition"] == "resource"
        ]
    remote = "/data/local/tmp/brushkin-resource-" + uuid.uuid4().hex
    with tempfile.TemporaryDirectory() as temp:
        inputs = Path(temp) / "inputs"
        inputs.mkdir()
        for r in fixtures:
            data = Path(r["local"]).read_bytes()
            assert hashlib.sha256(data).hexdigest() == r["sha256"]
            (inputs / Path(r["path"]).name).write_bytes(data)
        apk = run("shell", "pm", "path", args.package).strip().removeprefix("package:")
        assert apk.endswith("/base.apk") and "\n" not in apk
        run("shell", "mkdir", remote)
        try:
            run("push", str(jar), remote + "/probe.jar")
            run("push", str(inputs), remote + "/inputs")
            raw = run(
                "shell",
                "env",
                f"CLASSPATH={remote}/probe.jar:{apk}",
                "app_process",
                "/system/bin",
                "ResourceProbe",
                remote + "/inputs",
                remote + "/store",
            )
        finally:
            run("shell", "rm", "-rf", remote)
        results = [json.loads(line) for line in raw.splitlines() if line.startswith("{")]
        assert len(results) == len(fixtures)
        (folder / "detail.jsonl").write_text("".join(json.dumps(r) + "\n" for r in results))
        rows = []
        for r in fixtures:
            path = inputs / Path(r["path"]).name
            actual = next(x for x in results if x["file"] == path.name)
            expected, measured, malformed = references(path)
            if "rejected" in actual:
                outcome = "clean-rejection"
                ok = malformed and not actual["saved"]
                measured = "Rejected in import: " + actual["rejected"]
            else:
                outcome = "recovered" if malformed else "opened"
                ok = (
                    actual["preserved"]
                    and agrees(actual["loaded"], expected)
                    and agrees(actual["reloaded"], expected)
                )
                if expected["kind"] == "gradient":
                    samples = actual["rendered"]
                    ok = ok and len(set(samples)) > 1 and samples == actual["renderedAfterReload"]
                    measured += "; gradient renders identically after reload"
            rows.append(
                {
                    "id": r["id"],
                    "format": r["format"],
                    "status": "pass" if ok else "fail",
                    "outcome": outcome,
                    "name": expected["name"],
                    "measured": measured,
                    "sha256": r["sha256"],
                }
            )
        with (folder / "results.tsv").open("w") as out:
            writer = csv.DictWriter(
                out,
                fieldnames=["id", "format", "status", "outcome", "name", "measured", "sha256"],
                delimiter="\t",
                lineterminator="\n",
            )
            writer.writeheader()
            writer.writerows(rows)
        print(
            f"{sum(r['status'] == 'pass' for r in rows)}/{len(rows)} resource outcomes matched",
            flush=True,
        )
        if any(r["status"] != "pass" for r in rows):
            raise SystemExit(1)


if __name__ == "__main__":
    main()
