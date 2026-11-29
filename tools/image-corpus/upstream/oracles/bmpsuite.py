"""Pixel references supplied by the author of BMP Suite.

Identification requires both Pillow's pinned git blob ID and the author's
checksum. Reference files are checked against their independently pinned
SHA-256 on load. A byte-identical fixture from any source is interchangeable.
"""

import hashlib
import io
import json
from functools import lru_cache
from pathlib import Path

from PIL import Image


@lru_cache(maxsize=1)
def index():
    return json.loads(Path(__file__).with_name("bmp-goldens.json").read_text())


def entry(path):
    data = Path(path).read_bytes()
    match = index()["entries"].get(hashlib.md5(data).hexdigest())
    if match is None:
        return None
    oid = hashlib.sha1(b"blob " + str(len(data)).encode() + b"\0" + data).hexdigest()
    if match["expected_input_git_sha1"] == oid:
        return match
    return None


def _load(name, reference_dir):
    meta = index()["goldens"][name]
    data = (reference_dir / name).read_bytes()
    assert hashlib.sha256(data).hexdigest() == meta["sha256"]
    with Image.open(io.BytesIO(data)) as golden:
        assert list(golden.size) == meta["size"]
        return golden.convert("RGBA")


def reference(path, reference_dir):
    """Return the unambiguous correct display for an exactly identified input."""
    record = entry(path)
    if record is None or record["policy"] == "alternatives":
        return None
    return _load(record["goldens"][0], reference_dir)


def alternatives(path, reference_dir):
    """Return all allowable displays if the author explicitly lists alternatives."""
    record = entry(path)
    if record is None or record["policy"] != "alternatives":
        return []
    return [_load(name, reference_dir) for name in record["goldens"]]
