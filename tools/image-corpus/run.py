"""Stage the portable image corpus and check it with the installed Brushkin debug build."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import tempfile
from urllib.request import urlopen
from uuid import uuid4
import zipfile


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
TEST = "io.github.nielstron.brushkin.ExternalImageCorpusTest"
PACK_README = """Brushkin image import corpus

Unzip this collection and open the file inside each named case folder in your
image editor. Keep the supplied filename; two cases deliberately present WebP
or plain text as shared.jpg. Compare what appears with the case in cases.json.

The file field gives the archive path. A successful import has the listed
width, height and layer count. Layers run bottom to top. Animation durations
are in milliseconds, and loops counts total plays (0 means forever). Each
sample is [layer, x, y, AARRGGBB, tolerance] in straight 8-bit sRGB with a
top-left origin. Compare alpha alone when the expected alpha is zero. A reject
case should produce a readable open error; a warning case still has pixels.

Original fixtures use the Brushkin license in LICENSE. Optional third-party
fixtures have source, license and attribution in cases.json, plus any license
files named there. Their terms apply to those files.
"""


def pack(destination, external, ids, portable=False):
    cases = json.loads((HERE / "cases.json").read_text())["cases"]
    selected = [case for case in cases if (external or "url" not in case)
                and (not ids or case["id"] in ids)]
    missing = set(ids) - {case["id"] for case in selected}
    if missing:
        raise SystemExit(f"Cases unavailable (use --external for downloads): {', '.join(sorted(missing))}")
    with zipfile.ZipFile(destination, "w") as archive:
        for case in selected:
            if "url" in case:
                with urlopen(case["url"], timeout=30) as response:
                    data = response.read()
                expected_hash = case["sha256"]
                name = case["url"].rsplit("/", 1)[-1]
            else:
                path = ROOT / case["path"]
                data = path.read_bytes()
                expected_hash = case.get("sha256")
                name = path.name
            if expected_hash and hashlib.sha256(data).hexdigest() != expected_hash:
                raise SystemExit(f"SHA-256 mismatch for {case['id']}")
            case.setdefault("filename", name)
            entry = case["id"]
            if portable:
                entry += "/" + case["filename"]
                case["file"] = entry
            archive.writestr(entry, data)
        if portable:
            archive.writestr("README.txt", PACK_README)
            archive.write(ROOT / "LICENSE", "LICENSE", compress_type=zipfile.ZIP_DEFLATED)
            for license_file in sorted({c["licenseFile"] for c in selected if "licenseFile" in c}):
                archive.write(HERE / license_file, license_file, compress_type=zipfile.ZIP_DEFLATED)
        archive.writestr("cases.json", json.dumps({"cases": selected}, indent=2) + "\n", zipfile.ZIP_DEFLATED)
    print(f"Packed {len(selected)} cases", flush=True)


def run_on_device(archive, package):
    if not re.fullmatch(r"[A-Za-z0-9_.]+", package):
        raise SystemExit("Invalid Android package name")
    adb = os.environ.get("ADB", "adb")
    name = f"image-corpus-{uuid4().hex}.zip"
    command = shlex.join(["run-as", package, "sh", "-c", f"cat > cache/{name}"])
    try:
        with archive.open("rb") as source:
            subprocess.run([adb, "shell", "-T", command], stdin=source, check=True)
        result = subprocess.run([
            adb, "shell", "am", "instrument", "-w", "-e", "class", TEST,
            "-e", "corpusFile", name, f"{package}.test/androidx.test.runner.AndroidJUnitRunner",
        ], stdout=subprocess.PIPE, text=True, check=True)
        print(result.stdout, end="")
        if "OK (1 test)" not in result.stdout or "PASS " not in result.stdout:
            raise SystemExit(1)
    finally:
        subprocess.run([adb, "shell", "run-as", package, "rm", "-f", f"cache/{name}"], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--external", action="store_true", help="include pinned upstream files via HTTPS")
    parser.add_argument("--pack", type=Path, help="write a portable ZIP without using adb")
    parser.add_argument("--package", default="de.nielstron.brushkin.opencl", help="installed debug app ID")
    parser.add_argument("ids", nargs="*", help="run only these case IDs")
    args = parser.parse_args()
    if args.pack:
        with tempfile.TemporaryDirectory(dir=args.pack.parent) as directory:
            archive = Path(directory) / "corpus.zip"
            pack(archive, args.external, args.ids, portable=True)
            archive.replace(args.pack)
        return
    with tempfile.TemporaryDirectory() as directory:
        archive = Path(directory) / "corpus.zip"
        pack(archive, args.external, args.ids)
        run_on_device(archive, args.package)


if __name__ == "__main__":
    main()
