"""Stage the pinned Wuffs and Pillow image fixtures for a Brushkin import run."""

import argparse
import csv
import hashlib
import json
from pathlib import Path
import tempfile
from urllib.parse import quote
from urllib.request import urlopen


SOURCES = {
    "pillow": ("python-pillow/Pillow", "a4617f512464699eb7d8e0747e67ae697977393e"),
    "wuffs": ("google/wuffs", "a87f0bb85b9406d29f48a1c03b6f42c4585145f6"),
}
CATALOG = Path(__file__).with_name("fixtures.tsv")
BMP_REFERENCES = Path(__file__).with_name("oracles") / "bmp-goldens.json"
FIELDS = "id repo revision path oid size disposition format note local sha256".split()


def check(data, fixture):
    header = f"blob {len(data)}\0".encode("ascii")
    if (
        len(data) != int(fixture["size"])
        or hashlib.sha1(header + data).hexdigest() != fixture["oid"]
        or hashlib.sha256(data).hexdigest() != fixture["sha256"]
    ):
        raise ValueError(f"Content differs from the pinned fixture: {fixture['path']}")


def stage_file(dest, fixture, url, offline):
    if dest.exists():
        check(dest.read_bytes(), fixture)
        return
    if offline:
        raise FileNotFoundError(f"{fixture['path']} is missing from {dest.parent}")
    with urlopen(url, timeout=45) as response:
        data = response.read()
    check(data, fixture)
    with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
        pending = Path(tmp) / "blob"
        pending.write_bytes(data)
        pending.replace(dest)


def stage(output, offline):
    with CATALOG.open(encoding="utf-8", newline="") as file:
        fixtures = list(csv.DictReader(file, delimiter="\t"))
    files = output / "files"
    files.mkdir(parents=True, exist_ok=True)
    print(f"Staging {len(fixtures)} paths in {output}", flush=True)
    rows = []
    for index, fixture in enumerate(fixtures, start=1):
        repo = fixture["repo"]
        slug, revision = SOURCES[repo]
        dest = files / fixture["oid"]
        url = f"https://raw.githubusercontent.com/{slug}/{revision}/{quote(fixture['path'])}"
        stage_file(dest, fixture, url, offline)
        rows.append(
            dict(fixture, id=f"{repo}/{fixture['path']}", revision=revision, local=str(dest))
        )
        if index % 50 == 0:
            print(f"step {index}/{len(fixtures)}", flush=True)
    reference_dir = output / "bmp-goldens"
    reference_dir.mkdir(exist_ok=True)
    goldens = json.loads(BMP_REFERENCES.read_text(encoding="utf-8"))["goldens"]
    for name, reference in goldens.items():
        metadata = dict(
            path=name,
            size=reference["bytes"],
            oid=name.split("-", 1)[0],
            sha256=reference["sha256"],
        )
        stage_file(reference_dir / name, metadata, reference["url"], offline)
    with tempfile.TemporaryDirectory(dir=output) as tmp:
        pending = Path(tmp) / "fetched.tsv"
        with pending.open("w", encoding="utf-8", newline="") as file:
            writer = csv.DictWriter(file, fieldnames=FIELDS, delimiter="\t", lineterminator="\n")
            writer.writeheader()
            writer.writerows(rows)
        pending.replace(output / "fetched.tsv")
    print(
        f"Verified {len(rows)} fixture paths and {len(goldens)} BMP reference images.", flush=True
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("workdir", type=Path, help="directory for downloaded bytes and fetched.tsv")
    parser.add_argument(
        "--offline", action="store_true", help="only use bytes already in workdir/files"
    )
    args = parser.parse_args()
    stage(args.workdir.resolve(), args.offline)
