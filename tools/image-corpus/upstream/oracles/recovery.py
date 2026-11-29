"""Independent pixel evidence for ordinary conformance inputs with damaged headers.

A recovery reference is useful when a decoder opens the input. Upstream examples
of partial JPEG recovery do not require another decoder to synthesize identical
missing pixels.
"""

from __future__ import annotations

import hashlib
import io
from pathlib import Path

from PIL import Image


# The complete original and recovered reference files already occur in the two
# pinned fixture trees. Git blob IDs keep same-name files in other suites apart.
WUFFS_JPEG = (
    "https://github.com/google/wuffs/tree/a87f0bb85b9406d29f48a1c03b6f42c4585145f6/test/data"
)
PILLOW_PNG = "https://github.com/python-pillow/Pillow/blob/a4617f512464699eb7d8e0747e67ae697977393e/Tests/test_file_png.py"
RECOVERIES = {
    "a77d5b5a1e665ebfdfbf3c61939fb8f46e764313": (
        "Published djpeg and Wuffs recoveries from the truncated sequential JPEG",
        WUFFS_JPEG,
        ("e216dd374449ef4fdfc944e4613e54f833bf96e1", "3cc49b6f4aa76101ac67c6a84fe48ee991cd7f63"),
    ),
    "aa835718da53dfa1790e8f75ae0ebf5c3289aee0": (
        "Published djpeg and Wuffs recoveries from the truncated progressive JPEG",
        WUFFS_JPEG,
        ("21e8a6f4caa77da7b22641b6f91a7fb2112472d7", "c548e6247bc8e793e8de8be6d3ebb2b43255b2ca"),
    ),
    "e8ae5ac3b26818edc3313e319932e6b913b97085": (
        "Wuffs identifies the original photo and inserted only a malformed optional comment",
        WUFFS_JPEG + "/artificial-jpeg/make-hippopotamus-bad-comment-length.go",
        ("ddad6838aa0e1c7c9174acef5edd8b6ebf1ac13e",),
    ),
    "5e88c5e4fa2a6ac010219a2469b83efa21102f0e": (
        "Pillow explicitly compares the recovered image to hopper.png",
        PILLOW_PNG + "#L1010-L1016",
        ("60ac671a26f801acf00e29f9f42561bd4a2a55e2",),
    ),
    "e1614a731a5ff0126513cd21d448e42cb084d5b1": (
        "The declared unknown compression method occurs only in an optional iCCP; complete IDAT remains",
        PILLOW_PNG + "#L748-L750",
        (),
    ),
}


def read_blob(directory, oid):
    blob = (directory / oid).read_bytes()
    digest = hashlib.sha1(b"blob " + str(len(blob)).encode() + b"\0" + blob).hexdigest()
    if digest != oid:
        raise ValueError(f"Fixture bytes do not match upstream Git blob {oid}")
    return blob


def displays(oid, files):
    """Return recovery illustrations for this exact upstream blob, or an empty list."""
    if oid not in RECOVERIES:
        return []
    files = Path(files)
    original = read_blob(files, oid)
    description, provenance, goldens = RECOVERIES[oid]
    sources = [read_blob(files, key) for key in goldens]
    if oid == "e8ae5ac3b26818edc3313e319932e6b913b97085":
        if original[:89] + original[93:] != sources[0]:
            raise ValueError("The JPEG image stream differs from the documented original")
    if oid == "e1614a731a5ff0126513cd21d448e42cb084d5b1":
        # Ignore just the unsupported optional profile; the original image
        # header and every image-data byte remain identical.
        offset = 8
        restored = bytearray(original[:8])
        while offset < len(original):
            length = int.from_bytes(original[offset : offset + 4], "big")
            end = offset + length + 12
            if original[offset + 4 : offset + 8] != b"iCCP":
                restored.extend(original[offset:end])
            offset = end
        sources = [bytes(restored)]
    images = []
    for data in sources:
        with Image.open(io.BytesIO(data)) as image:
            images.append(image.convert("RGBA"))
    return images
